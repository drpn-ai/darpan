package darpan.contract

import groovy.json.JsonOutput
import groovy.xml.XmlParser

/**
 * Generates the Darpan facade API contract (OpenAPI 3.1) from the facade service XML —
 * the single source of truth for the remote surface (MACH roadmap P0, API management).
 *
 * <p>Every {@code allow-remote="true"} service under {@code service/facade/} of the darpan
 * component and its sibling integration components becomes one JSON-RPC operation. The
 * transport is modeled honestly: a single {@code POST /rpc/json} operation whose request body
 * is a discriminated union keyed by {@code method}; business/auth failures ride inside the
 * result envelope ({@code ok}/{@code errors}), while protocol-level failures use the JSON-RPC
 * error object with the standard -32xxx codes. HTTP status is 200 for both.</p>
 *
 * <p>Container parameters MUST declare an explicit {@code type="Map"} or {@code type="List"} —
 * the generator fails closed on ambiguity so the XML stays an unambiguous contract source.</p>
 *
 * <p>No Moqui imports on purpose: runnable standalone from Gradle
 * ({@code ./gradlew :runtime:component:darpan:generateApiContract}) and unit-testable.</p>
 */
class ApiContractGenerator {

    // Scanned service dirs and the method-name prefix each one mints. The prefix IS the
    // security namespace (facade.* is granted to every user; admin.* only to super admins)
    // — a wrong prefix here would misdocument the ACL, so it is explicit per dir.
    static final List<List<String>> SERVICE_DIRS = [
            ["service/facade", "facade"],
            ["../darpan-hotwax/service/facade", "facade"],
            ["../shopify-darpan/service/facade", "facade"],
            ["../netsuite-darpan/service/facade", "facade"],
            // DAR-BE-159/223: the embedded agent's turn and panel reads (send#AgentTurn, get#AgentStatus, get#AgentConversation).
            ["../darpan-agent/service/facade", "facade"],
            ["service/admin", "admin"],
            // DAR-BE-275: registering Darpan's own Shopify apps (list/save#ShopifyApp), super admin only.
            ["../shopify-darpan/service/admin", "admin"],
            // DAR-BE-307: the agent's prompts, models, prices, texts and tenant caps (super admin only).
            ["../darpan-agent/service/admin", "admin"],
    ]
    static final String SPEC_RELATIVE_PATH = "docs/api-contract/openapi.json"
    static final String METHODS_RELATIVE_PATH = "docs/api-contract/methods.txt"

    /**
     * Facade contract version (MACH P1, API management). Bump ONLY on a breaking change —
     * removed method, removed/renamed parameter or out-field, or a type change — together with
     * updating the compat baseline. Additive changes never bump it (additive-only policy).
     */
    // 3 (1.5.0): list#TenantChatSpaces dropped the out-field chatSpaces[].googleChatWebhookUrlMasked
    //            when chat webhooks moved to clear text; googleChatWebhookUrl replaces it.
    // 4 (3.0.0): list#/save#HotWaxOmsRestSourceConfig dropped ordersPath and returnsPageSize
    //            (OMS reads are GraphQL only, DAR-BE-052).
    // 5 (3.4.0): the eight facade.TenantScriptFacadeServices TenantScript / TenantScriptDeployment methods are gone,
    //            replaced by the TenantQuery / TenantQuerySchedule methods on moqui-jexl (DAR-BE-334); also
    //            save#Automation no longer takes sources[].excludeFilters (DAR-BE-318) and add#TenantMember's
    //            welcomeQueued became welcomeSent / welcomeWithPassword.
    // 7 (DAR-OPS-029 S31): a list whose element is declared type="Map" (or "List") is an array of objects (or arrays),
    //            no longer string[]: 43 request/response fields (audit findings, lifecycle details, settings, jobs, ...).
    //            The wire data were always maps; only the published types change. A Map with no declared children is
    //            an open object (additionalProperties: true), no longer an object with no properties.
    // 8 (3.9.0): facade.CliAuthFacadeServices.deny#CliLogin is gone (DAR-UI-185): the CLI approve page no longer offers
    //            Deny; an unapproved code simply expires. App 4.8.0 never calls it and ships with this backend.
    // 9 (3.10.0): admin.SystemAdminServices.get#ServerInfo drops serverInfo.sqlReadOnlyConfigured (DAR-ADMIN-017): the SQL
    //            runner reads on the app's own connection, so there is no read-only user to report. Admin app e0fe73a no
    //            longer reads it and deploys with this backend.
    static final int CONTRACT_VERSION = 9

    static final Map<String, Map<String, Object>> SCALAR_TYPES = [
            String    : [type: "string"],
            Boolean   : [type: "boolean"],
            Integer   : [type: "integer"],
            Long      : [type: "integer"],
            BigInteger: [type: "integer"],
            BigDecimal: [type: "number"],
            Double    : [type: "number"],
            Float     : [type: "number"],
            Timestamp : [oneOf: [[type: "string"], [type: "number"]],
                         description: "Timestamp — ISO-8601 string or epoch milliseconds"],
            Date      : [type: "string", format: "date"],
            Time      : [type: "string", format: "time"],
    ] as Map

    static void main(String[] args) {
        File componentRoot = new File(args.length > 0 ? args[0] : ".").canonicalFile
        boolean checkMode = args.contains("--check")

        Map spec = generate(componentRoot)
        String specJson = JsonOutput.prettyPrint(JsonOutput.toJson(spec)) + "\n"
        String methodsText = extractMethodNames(spec).join("\n") + "\n"

        File specFile = new File(componentRoot, SPEC_RELATIVE_PATH)
        File methodsFile = new File(componentRoot, METHODS_RELATIVE_PATH)

        if (checkMode) {
            List<String> drifted = []
            if (!specFile.exists() || specFile.text != specJson) drifted << specFile.path
            if (!methodsFile.exists() || methodsFile.text != methodsText) drifted << methodsFile.path
            if (drifted) {
                System.err.println("API contract drift detected in: ${drifted.join(', ')}. " +
                        "The facade XML changed without regenerating the contract. Run " +
                        "./gradlew :runtime:component:darpan:generateApiContract and commit the result.")
                System.exit(1)
            }
            println "API contract is up to date (${extractMethodNames(spec).size()} methods)."
            return
        }

        specFile.parentFile.mkdirs()
        specFile.text = specJson
        methodsFile.text = methodsText
        println "Wrote ${specFile.path} and ${methodsFile.path} (${extractMethodNames(spec).size()} methods)."
    }

    static List<String> extractMethodNames(Map spec) {
        return new ArrayList<String>(((Map) spec."x-darpan-methods").keySet()).sort()
    }

    static Map generate(File componentRoot) {
        List<Map> operations = []
        ServiceIndex index = new ServiceIndex(componentRoot)
        for (List<String> serviceDir in SERVICE_DIRS) {
            String dir = serviceDir[0]
            String prefix = serviceDir[1]
            File facadeDir = new File(componentRoot, dir)
            // DAR-OPS-015: a missing component would silently drop its methods from the contract, and the next commit of the
            // regenerated files would delete them. Fail instead, naming what to place.
            if (!facadeDir.isDirectory()) {
                throw new IllegalStateException("Cannot generate the API contract: ${facadeDir.canonicalPath} is missing. Place that " +
                        "component under runtime/component (the production image and CI carry every one of SERVICE_DIRS).")
            }
            facadeDir.listFiles({ File f -> f.name.endsWith(".xml") } as FileFilter).sort { it.name }.each { File xml ->
                operations.addAll(parseServiceFile(xml, prefix, index))
            }
        }
        operations = operations.sort { it.method as String }
        if (!operations) throw new IllegalStateException("No allow-remote facade services found under ${componentRoot}")

        Map<String, Map> schemas = new LinkedHashMap<>()
        schemas["JsonRpcError"] = jsonRpcErrorSchema()
        schemas["JsonRpcErrorResponse"] = [
                type      : "object",
                description: "Dispatcher-level failure: protocol errors (-32xxx), unhandled service errors (code 500), " +
                        "or authorization denial (code 403). Facade business validation does NOT use this shape — " +
                        "it returns a success envelope with result.ok=false and result.errors[].",
                properties: [
                        jsonrpc: [type: "string", const: "2.0"],
                        id     : [oneOf: [[type: "string"], [type: "number"], [type: "null"]]],
                        error  : [$ref: "#/components/schemas/JsonRpcError"],
                ],
                required  : ["jsonrpc", "error"],
        ]

        Map<String, String> methodIndex = new LinkedHashMap<>()
        List<Map> requestRefs = []
        List<Map> responseRefs = [[$ref: "#/components/schemas/JsonRpcErrorResponse"]]
        Map<String, String> discriminatorMapping = new LinkedHashMap<>()

        for (Map op in operations) {
            String pascal = op.pascal as String
            if (schemas.containsKey("${pascal}Request".toString())) {
                throw new IllegalStateException("Schema name collision for ${pascal} (method ${op.method}); " +
                        "rename the verb#noun or extend the generator with component prefixes.")
            }
            schemas["${pascal}Params".toString()] = op.paramsSchema as Map
            schemas["${pascal}Result".toString()] = op.resultSchema as Map
            schemas["${pascal}Request".toString()] = [
                    type              : "object",
                    description       : "JSON-RPC request envelope for ${op.method}".toString(),
                    "x-darpan-method" : op.method,
                    properties        : [
                            jsonrpc: [type: "string", const: "2.0"],
                            id     : [oneOf: [[type: "string"], [type: "number"]]],
                            method : [type: "string", const: op.method],
                            params : [$ref: "#/components/schemas/${pascal}Params".toString()],
                    ],
                    required          : ["jsonrpc", "id", "method"],
            ]
            schemas["${pascal}Response".toString()] = [
                    type       : "object",
                    description: "JSON-RPC success envelope for ${op.method}. Check result.ok / result.errors for business failures.".toString(),
                    properties : [
                            jsonrpc: [type: "string", const: "2.0"],
                            id     : [oneOf: [[type: "string"], [type: "number"]]],
                            result : [$ref: "#/components/schemas/${pascal}Result".toString()],
                    ],
                    required   : ["jsonrpc", "result"],
            ]
            requestRefs << [$ref: "#/components/schemas/${pascal}Request".toString()]
            responseRefs << [$ref: "#/components/schemas/${pascal}Response".toString()]
            discriminatorMapping[op.method as String] = "#/components/schemas/${pascal}Request".toString()
            methodIndex[op.method as String] = pascal
        }

        String version = readComponentVersion(componentRoot)
        return [
                openapi           : "3.1.0",
                info              : [
                        title      : "Darpan Facade API",
                        version    : version,
                        // Contract version is decoupled from the component release version: it bumps ONLY
                        // on a breaking facade change (removed method, removed/renamed param or out-field,
                        // type change). Additive changes (new methods, new optional in-params, new
                        // out-fields) do NOT bump it — that is the additive-only deprecation policy.
                        // scripts/check_contract_compat.py enforces this in CI.
                        "x-darpan-contract-version": CONTRACT_VERSION,
                        description: "GENERATED from the facade service XML — do not edit by hand. Regenerate with " +
                                "./gradlew :runtime:component:darpan:generateApiContract.\n\n" +
                                "Transport: JSON-RPC 2.0 over POST /rpc/json. Auth channels: browser SPA uses the " +
                                "HttpOnly darpan_login_key cookie + CSRF token (canonical); integration callers and " +
                                "no-credentialed-CORS fallbacks use the login_key header (in-memory only, never query " +
                                "params). HTTP status is 200 for every dispatched call; " +
                                "distinguish outcomes by shape. JSON-RPC error object: protocol failures (-32700 parse, " +
                                "-32600 invalid request, -32601 method not found, -32602 invalid params), unhandled " +
                                "service errors (code 500), authorization denial (code 403). Facade business validation " +
                                "instead returns a success envelope with result.ok=false and result.errors[].",
                ],
                servers           : [[url: "/", description: "Same-origin Moqui backend (api.drpn.ai in production)"]],
                paths             : [
                        "/rpc/json": [
                                post: [
                                        operationId: "jsonRpcCall",
                                        summary    : "Single JSON-RPC endpoint for all Darpan facade methods",
                                        requestBody: [
                                                required: true,
                                                content : ["application/json": [schema: [
                                                        oneOf        : requestRefs,
                                                        discriminator: [propertyName: "method", mapping: discriminatorMapping],
                                                ]]],
                                        ],
                                        responses  : [
                                                "200": [
                                                        description: "JSON-RPC response — success envelope, or protocol error object",
                                                        content    : ["application/json": [schema: [oneOf: responseRefs]]],
                                                ],
                                        ],
                                ],
                        ],
                ],
                components        : [schemas: schemas],
                "x-darpan-methods": methodIndex,
        ]
    }

    static List<Map> parseServiceFile(File xmlFile, String prefix, ServiceIndex index) {
        def root = new XmlParser().parse(xmlFile)
        String fileBase = xmlFile.name.replace(".xml", "")
        List<Map> ops = []
        root.service.each { svc ->
            if (svc.@"allow-remote" != "true") return
            String verb = svc.@verb
            String noun = svc.@noun
            String method = "${prefix}.${fileBase}.${verb}#${noun}".toString()
            String pascal = "${pascalCase(verb)}${pascalCase(noun)}".toString()
            String description = svc.description ? svc.description[0].text().trim() : null

            Map paramsSchema = parametersToSchema(index.mergedParameters(svc, "in-parameters", method), method, true)
            if (description) paramsSchema.description = description
            Map resultSchema = parametersToSchema(index.mergedParameters(svc, "out-parameters", method), method, false)

            ops << [method: method, pascal: pascal, paramsSchema: paramsSchema, resultSchema: resultSchema]
        }
        return ops
    }

    static Map parametersToSchema(List parameters, String method, boolean trackRequired) {
        Map<String, Object> properties = new LinkedHashMap<>()
        List<String> required = []
        parameters.each { param ->
            properties[param.@name as String] = parameterToSchema(param, method)
            if (trackRequired && param.@required == "true") required << (param.@name as String)
        }
        Map schema = [type: "object", properties: properties]
        if (required) schema.required = required
        return schema
    }

    static Map parameterToSchema(def param, String method) {
        String name = param.@name
        String type = param.@type
        List children = param.parameter ?: []
        String description = param.description ? param.description[0].text().trim() : null

        Map schema
        if (children) {
            if (type == "List") {
                if (children.size() == 1 && !(children[0].parameter)) {
                    // DAR-OPS-029 S31: an element declared Map or List is a container, not a string (a list of maps was typed
                    // string[], so clients could not use the generated types).
                    String elementType = children[0].@type as String
                    schema = [type: "array", items: (elementType in ["Map", "List"] ? parameterToSchema(children[0], method) :
                            scalarSchema(elementType))]
                } else {
                    Map entryProps = new LinkedHashMap<>()
                    children.each { child -> entryProps[child.@name as String] = parameterToSchema(child, method) }
                    schema = [type: "array", items: [type: "object", properties: entryProps]]
                }
            } else if (type == "Map") {
                Map props = new LinkedHashMap<>()
                children.each { child -> props[child.@name as String] = parameterToSchema(child, method) }
                schema = [type: "object", properties: props]
            } else {
                // Fail closed: an untyped container is an ambiguous contract (Map vs List is
                // indistinguishable in Moqui XML) — annotate the service XML explicitly.
                throw new IllegalStateException("Parameter '${name}' of ${method} has child parameters but no " +
                        "explicit type=\"Map\" or type=\"List\" — annotate the facade XML so the contract is unambiguous.")
            }
        } else if (type == "List") {
            schema = [type: "array", items: [:]]
        } else if (type == "Map") {
            // DAR-OPS-029 S31: a Map with no declared children holds keys the XML does not name. A bare {type: object} reads as
            // an object with no properties (Record<string, never> in generated TypeScript); it is an open object.
            schema = [type: "object", additionalProperties: true]
        } else {
            schema = scalarSchema(type)
        }
        if (description) {
            schema = new LinkedHashMap(schema)
            schema.description = schema.description ? "${schema.description}. ${description}".toString() : description
        }
        return schema
    }

    static Map scalarSchema(String moquiType) {
        Map base = SCALAR_TYPES[moquiType ?: "String"]
        if (base == null) base = [type: "string", description: "Moqui type ${moquiType}".toString()]
        return new LinkedHashMap(base)
    }

    static Map jsonRpcErrorSchema() {
        // Codes verified against Moqui ServiceJsonRpcDispatcher.groovy: the -32xxx set is the
        // JSON-RPC 2.0 protocol level; 500/403 are emitted by the dispatcher's catch blocks
        // (service exception or ec.message errors -> 500, ArtifactAuthorizationException -> 403).
        return [
                type       : "object",
                description: "JSON-RPC error object as emitted by the Moqui dispatcher",
                properties : [
                        code   : [
                                type       : "integer",
                                enum       : [-32700, -32600, -32601, -32602, -32603, 500, 403],
                                description: "-32700 parse error; -32600 invalid request; -32601 method not found; " +
                                        "-32602 invalid params; -32603 internal error (defined, rarely emitted); " +
                                        "500 service error (exception or unhandled ec.message errors); " +
                                        "403 authorization denied (ArtifactAuthorizationException)",
                        ],
                        message: [type: "string", description: "Real error string from the backend"],
                        data   : [description: "Optional implementation-specific detail"],
                ],
                required   : ["code", "message"],
        ]
    }

    static String pascalCase(String value) {
        if (!value) return ""
        return value[0].toUpperCase() + value.substring(1)
    }

    /**
     * DAR-OPS-029 S31. Finds services by name across the component and its siblings (pkg.File.verb#noun lives in
     * service/pkg/File.xml of some component), and merges a service's parameters the way Moqui's ServiceDefinition does:
     * each {@code <implements>}'s parameters first (deep copies; {@code required} set from the implements when it has one;
     * an interface's own implements resolved first), then the service's own parameters merged over them by name
     * (attributes override, nested parameters merge, a description replaces). Without this a service built on an interface
     * would publish only its own parameters, so the shared envelopes (sessionInfo, ok/messages/errors) could not move into
     * one interface without shrinking the contract.
     */
    static class ServiceIndex {
        private final List<File> serviceRoots
        private final Map<String, Object> parsedFiles = [:]

        ServiceIndex(File componentRoot) {
            File componentsDir = componentRoot.canonicalFile.parentFile
            List<File> siblings = (componentsDir?.listFiles({ File f -> f.isDirectory() } as FileFilter) ?: []) as List<File>
            serviceRoots = ([componentRoot.canonicalFile] + siblings.sort { it.name })
                    .unique { it.canonicalPath }.collect { new File(it, "service") }.findAll { it.isDirectory() }
        }

        /** The service named pkg.File.verb#noun (or pkg.File.verb), or null when no component holds it. */
        Object find(String serviceName) {
            String name = serviceName?.trim()
            if (!name) return null
            int hash = name.indexOf('#')
            String path = hash >= 0 ? name.substring(0, hash) : name
            String noun = hash >= 0 ? name.substring(hash + 1) : null
            int lastDot = path.lastIndexOf('.')
            if (lastDot <= 0) return null
            String verb = path.substring(lastDot + 1)
            String fileRel = path.substring(0, lastDot).replace('.', '/') + ".xml"
            for (File serviceRoot in serviceRoots) {
                File xml = new File(serviceRoot, fileRel)
                if (!xml.isFile()) continue
                def root = parsedFiles.computeIfAbsent(xml.canonicalPath) { new XmlParser().parse(xml) }
                def svc = root.service.find { it.@verb == verb && ((it.@noun ?: null) == (noun ?: null)) }
                if (svc != null) return svc
            }
            return null
        }

        /** The service's parameter nodes of one kind ("in-parameters" / "out-parameters"), interfaces merged in. */
        List mergedParameters(def svc, String kind, String method, Set<String> seen = new HashSet<String>()) {
            List merged = []
            svc.implements.each { impl ->
                String implName = impl.@service as String
                if (!seen.add(implName)) throw new IllegalStateException("${method}: <implements> cycle through ${implName}")
                def iface = find(implName)
                if (iface == null) {
                    throw new IllegalStateException("${method} implements ${implName}, which no component under " +
                            "${serviceRoots*.parentFile*.parentFile.unique()} defines; the contract would lose its parameters.")
                }
                String implRequired = (impl.@required as String) ?: null
                mergedParameters(iface, kind, method, seen).each { param ->
                    def copy = param.clone()
                    if (implRequired != null) copy.attributes().put("required", implRequired)
                    merged << copy
                }
                seen.remove(implName)
            }
            (svc."${kind}"[0]?.parameter ?: []).each { own -> mergeParameter(merged, own) }
            return merged
        }

        /** ServiceDefinition.mergeParameter: an own parameter overrides the attributes of the same-named one, else joins. */
        private static void mergeParameter(List parameters, def own) {
            def base = parameters.find { it.@name == own.@name }
            if (base == null) {
                parameters << own.clone()
                return
            }
            base.attributes().putAll(own.attributes())
            own.children().each { child ->
                if (!(child instanceof groovy.util.Node)) return
                if (child.name() == "description") {
                    base.children().removeAll { it instanceof groovy.util.Node && it.name() == "description" }
                    base.append(child.clone())
                } else if (child.name() == "parameter") {
                    List nested = base.parameter
                    def nestedBase = nested.find { it.@name == child.@name }
                    if (nestedBase == null) base.append(child.clone())
                    else mergeParameter(nested, child)
                } else {
                    base.append(child.clone())
                }
            }
        }
    }

    static String readComponentVersion(File componentRoot) {
        File componentXml = new File(componentRoot, "component.xml")
        if (!componentXml.exists()) return "0.0.0"
        def root = new XmlParser().parse(componentXml)
        return (root.@version ?: "0.0.0") as String
    }
}
