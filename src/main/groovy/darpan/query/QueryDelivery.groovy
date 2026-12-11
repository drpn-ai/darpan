package darpan.query

import darpan.audit.AuditDigestSupport
import darpan.common.SecretRedactor
import darpan.datasource.DataSourceDefinitionSupport
import darpan.datasource.GraphQlTransport
import darpan.facade.common.OutboundHttpClient
import darpan.facade.common.OutboundHttpPolicy
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.notification.TenantNotificationSupport
import groovy.json.JsonOutput
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets

/**
 * DAR-BE-334. Darpan's deliveries for scheduled queries. Each runs as the deployment's owner (moqui-jexl) and first
 * enters the query's tenant (QuerySourceScope: the owner must still be a member; the deployment must be that tenant's).
 * Chat posts the summary (and which files went by email), never files. Email sends through moqui-jexl's
 * deliver#ScriptEmail with Darpan's template, and writes one DataExportLog row per emailed file with its recipients.
 * DAR-BE-458: the webhook posts the result's data as JSON to a destination (an HTTP_POST definition) with one of the
 * tenant's connections' sign-in, and writes one DataExportLog row per post.
 */
class QueryDelivery {
    /** The name an email subject or chat card uses when the insight's script has none. */
    static final String FALLBACK_NAME = "Insight"
    private static final Logger logger = LoggerFactory.getLogger(QueryDelivery)
    static final String EMAIL_TEMPLATE = "DARPAN_QUERY_RESULT"
    static final String EMAIL_SERVICE = "query.QueryHostServices.deliver#QueryEmail"
    static final String CHAT_SERVICE = "query.QueryHostServices.deliver#QueryChat"
    static final String WEBHOOK_SERVICE = "query.QueryHostServices.deliver#QueryWebhook"
    /** DAR-BE-458. What a stamp may write into the posted document, each at the path the schedule names. */
    static final List<String> STAMP_VALUES = ["queryId", "queryRunId", "scheduleId", "sentAt"].asImmutable()
    static final int WEBHOOK_MAX_BYTES = 10 * 1024 * 1024
    static final int WEBHOOK_TIMEOUT_SECONDS = 60
    private static final String STAMP_PATH = /[A-Za-z][A-Za-z0-9_]{0,59}(\.[A-Za-z][A-Za-z0-9_]{0,59}){0,3}/
    private static final String DESTINATION_WHY = "DAR-BE-458: a webhook's destination, shared reference data that only super admins write"
    private static final String CONNECTION_WHY = "DAR-BE-458: a webhook's connection, named by id; the tenant's use of it is checked next"
    /** Tests: { String url, Map headers, String body -> [statusCode, body] }; null posts through OutboundHttpClient. */
    static Closure webhookSender = null

    static void resetForTests() { webhookSender = null }

    /** {outcome, message} or {error: message} */
    static Map<String, Object> chat(def ec, Map p) {
        Map deployment = (Map) p.scriptDeployment
        Map parameters = (Map) ((Map) p.delivery)?.parameters ?: [:]
        Map result = (Map) p.scriptResult ?: [:]
        List<Map> files = (List<Map>) (p.files ?: [])
        return inTenant(ec, deployment) { String tenantId ->
            String chatSpaceId = parameters.chatSpaceId as String
            if (!chatSpaceId) return [error: "The chat delivery needs a chatSpaceId."]
            String name = queryName(ec, deployment)
            List<String> lines = [result.summary ? "${name}: ${result.summary}".toString() : name]
            if (files) {
                int people = emailRecipients(ec, deployment.scriptDeploymentId as String).size()
                if (people) lines.add("${files.size()} file${files.size() == 1 ? '' : 's'} (${files*.name.join(', ')}) ${files.size() == 1 ? 'goes' : 'go'} to ${people} ${people == 1 ? 'person' : 'people'} by email.".toString())
            }
            Map posted = TenantNotificationSupport.postToChatSpace(ec, tenantId, chatSpaceId, [text: lines.join("\n")])
            if (posted == null) return [error: "The chat space ${chatSpaceId} was deleted, switched off, has no webhook, or is not this tenant's.".toString()]
            if (posted.ok != true) return [error: "The chat space refused the message (${posted.statusCode ?: '?'}).".toString()]
            return [outcome: "OK", message: "Posted to the chat space."]
        }
    }

    static Map<String, Object> email(def ec, Map p) {
        Map deployment = (Map) p.scriptDeployment
        Map delivery = (Map) p.delivery ?: [:]
        Map parameters = (Map) delivery.parameters ?: [:]
        List<Map> files = (List<Map>) (p.files ?: [])
        return inTenant(ec, deployment) { String tenantId ->
            // DRP-227 (DAR-BE-397): an address of a disabled account is never mailed. With only Cc left, the Cc becomes the To.
            List<String> to = AuditDigestSupport.withoutDisabled(ec, addresses(parameters.toAddresses))
            List<String> cc = AuditDigestSupport.withoutDisabled(ec, addresses(parameters.ccAddresses))
            if (!to) { to = cc; cc = [] }
            if (!to) return [outcome: "SKIPPED", message: "Not sent: every address belongs to a disabled account."]
            Map sendParameters = parameters + [toAddresses: to.join(", "), ccAddresses: cc ? cc.join(", ") : null, emailTemplateId: EMAIL_TEMPLATE]
            Map out = ec.service.sync().name("moqui.jexl.ScriptServices.deliver#ScriptEmail").parameters([scriptDeployment: deployment,
                    delivery: delivery + [parameters: sendParameters], scriptResult: p.scriptResult,
                    files: files, scriptRunId: p.scriptRunId]).call()
            if (ec.message.hasError()) {
                String errors = ec.message.errorsString
                ec.message.clearErrors()
                return [error: errors]
            }
            // Only an email that carried its files logs them (TOO_LARGE sent the summary alone). A log that cannot be written
            // never turns a sent email into a failure (which would send it again next run).
            if (out?.outcome == "OK") {
                String recipients = fitRecipients((to + cc).join(", "))
                files.each { Map f ->
                    try {
                        ec.entity.makeValue("darpan.admin.DataExportLog").setAll([dataExportLogId: ec.entity.sequencedIdPrimary("darpan.admin.DataExportLog", null, null),
                                userId: deployment.ownerUserId, companyUserGroupId: tenantId, resourceType: "SCRIPT_EMAIL", resourceRef: f.name,
                                format: "csv", byteCount: ((byte[]) f.contentBytes)?.length, serviceName: EMAIL_SERVICE,
                                recipients: recipients, eventTimestamp: ec.user.nowTimestamp]).create()
                    } catch (Exception e) {
                        logger.error("Query email sent but its export log for ${f.name} could not be written", e)
                        ec.message.clearErrors()
                    }
                }
            }
            return [outcome: out?.outcome ?: "OK", message: out?.message]
        }
    }

    // ---- DAR-BE-458: the webhook

    /**
     * Posts the result's data as JSON to the schedule's destination with its connection's sign-in, after writing each
     * stamp into it. {outcome, message} or {error}: a refusal (any answer outside 2xx) or a failed call is an error, so the
     * delivery reads FAILED; the next run posts its whole document again.
     */
    static Map<String, Object> webhook(def ec, Map p) {
        Map deployment = (Map) p.scriptDeployment
        Map parameters = (Map) ((Map) p.delivery)?.parameters ?: [:]
        Map result = (Map) p.scriptResult ?: [:]
        return inTenant(ec, deployment) { String tenantId ->
            Object data = result.data
            if (!(data instanceof Map) && !(data instanceof List)) return [error: "The insight returned no data: a webhook posts the result's data."]
            String stampError = stampProblem(parameters.stamp)
            if (stampError) return [error: stampError]
            if (parameters.stamp && !(data instanceof Map)) return [error: "A stamp writes into a document: the insight's data must be a map."]
            Map target = webhookTarget(ec, tenantId, parameters)
            if (target.error) return [error: target.error]
            Map<String, String> values = [queryId   : deployment.userScriptId as String, queryRunId: p.scriptRunId as String,
                                          scheduleId: deployment.scriptDeploymentId as String,
                                          sentAt    : ec.user.nowTimestamp.toInstant().toString()]
            String body = JsonOutput.toJson(data instanceof Map ? stamped((Map) data, (Map) parameters.stamp, values) : data)
            int bytes = body.getBytes(StandardCharsets.UTF_8).length
            if (bytes > WEBHOOK_MAX_BYTES) {
                return [outcome: "TOO_LARGE", message: "Not posted: ${bytes} bytes is over the ${WEBHOOK_MAX_BYTES}-byte limit.".toString()]
            }
            Map answer
            try {
                Closure send = webhookSender ?: { String url, Map headers, String json ->
                    OutboundHttpClient.send(OutboundHttpClient.shared(), "POST", url, headers, json, target.timeoutSeconds as int)
                }
                answer = (Map) send.call(target.url, target.headers, body)
            } catch (Exception e) {
                return [error: "The post to ${target.destinationName} failed: ${SecretRedactor.redact(e.message ?: e.class.simpleName)}".toString()]
            }
            int status = (answer?.statusCode ?: 0) as int
            if (status < 200 || status >= 300) {
                String said = (answer?.body ?: "").toString().replaceAll(/\s+/, " ").trim()
                // an endpoint may echo what it was sent: the sign-in's own values never reach the delivery's message
                ((Map<String, String>) target.headers).each { String h, String v -> if (!(h in ["Accept", "Content-Type"]) && v) said = said.replace(v, "***") }
                said = SecretRedactor.redact(said).take(300)
                return [error: "${target.destinationName} refused the post (HTTP ${status})${said ? ': ' + said : ''}.".toString()]
            }
            // A log that cannot be written never turns a post that went into a failure (the next run would post again).
            try {
                ec.entity.makeValue("darpan.admin.DataExportLog").setAll([dataExportLogId: ec.entity.sequencedIdPrimary("darpan.admin.DataExportLog", null, null),
                        userId: deployment.ownerUserId, companyUserGroupId: tenantId, resourceType: "SCRIPT_WEBHOOK",
                        resourceRef: parameters.destinationId, format: "json", byteCount: bytes, serviceName: WEBHOOK_SERVICE,
                        recipients: fitRecipients("${target.destinationName} (${target.connectionLabel})".toString()),
                        eventTimestamp: ec.user.nowTimestamp]).create()
            } catch (Exception e) {
                logger.error("Query webhook posted but its export log could not be written", e)
                ec.message.clearErrors()
            }
            return [outcome: "OK", message: "Posted to ${target.destinationName} (HTTP ${status}).".toString()]
        }
    }

    /**
     * Where a webhook posts and with what sign-in, checked: [url, headers, timeoutSeconds, destinationName, connectionLabel]
     * or [error]. The destination is an HTTP_POST definition that is not retired; the connection is named by its config
     * type's own id key (omsRestSourceConfigId, nsAuthConfigId, ...), is one the tenant may use, and is not switched off.
     * Schedules are checked with it when saved, and every post again.
     */
    static Map webhookTarget(def ec, String tenantId, Map parameters) {
        String destinationId = parameters?.destinationId?.toString()?.trim()
        if (!destinationId) return [error: "The webhook needs a destinationId: an ${DataSourceDefinitionSupport.DESTINATION} definition.".toString()]
        def row = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.datasource.DataSourceDefinition", DESTINATION_WHY)
                .condition("dataSourceDefinitionId", destinationId).useCache(false).one()
        if (row == null || row.statusId == "RETIRED") return [error: "Destination ${destinationId} is missing or retired.".toString()]
        if (row.protocol != DataSourceDefinitionSupport.DESTINATION) return [error: "${destinationId} is a read, not a destination.".toString()]
        Map connection = connectionNamed(parameters)
        if (connection == null) {
            return [error: "The webhook names one connection by its id: one of ${SharedConfigAccessSupport.CONFIG_TYPE_REGISTRY.values()*.pkField.join(', ')}.".toString()]
        }
        String label = "${connection.label} ${connection.id}".toString()
        def config = TenantScopedFinder.findGlobalUnscoped(ec, connection.entityName as String, CONNECTION_WHY)
                .condition(connection.pkField as String, connection.id).useCache(false).one()
        if (config == null || !SharedConfigAccessSupport.canTenantUseConfig(ec, connection.typeId as String, config, tenantId)) {
            return [error: "${label} was not found.".toString()]
        }
        def configDefinition = ec.entity.getEntityDefinition(connection.entityName as String)
        if (configDefinition.isField("isActive") && "N".equalsIgnoreCase(config.get("isActive")?.toString())) {
            return [error: "${label} is switched off.".toString()]
        }
        Map record = [:]
        configDefinition.getAllFieldNames().each { String f -> record.put(f, config.get(f)) }
        try {
            Map conn = (Map) DataSourceDefinitionSupport.parse(DataSourceDefinitionSupport.DESTINATION, row.definitionJson as String,
                    configDefinition.getAllFieldNames()).connection
            String url = GraphQlTransport.buildUrl(conn.urlTemplate as String, record)
            // DAR-BE-480: https only and no unsafe host, like the GraphQL and REST reads: an http:// connection would send its
            // sign-in in clear text. Runs at save and on every post, since both build the target here.
            def check = OutboundHttpPolicy.validate(url)
            if (!check.ok) {
                // an unparseable URL's reason quotes the URL, which a template can fill with sign-in fields: say only that
                String why = (check.error ?: "").startsWith("URL is not a valid URI") ? "URL is not a valid URI." : SecretRedactor.redact(check.error)
                return [error: "Destination ${destinationId} with ${label} is blocked by the outbound policy: ${why}".toString()]
            }
            Map<String, String> headers = GraphQlTransport.buildHeaders(conn, record)
            headers.put("Content-Type", "application/json")
            return [url: url, headers: headers, destinationName: row.definitionName,
                    connectionLabel: label, timeoutSeconds: ((conn.timeoutSeconds ?: WEBHOOK_TIMEOUT_SECONDS) as Number).intValue()]
        } catch (IllegalArgumentException e) {
            return [error: "Destination ${destinationId} cannot post with ${label}: ${e.message}".toString()]
        }
    }

    /** The connection a webhook names: exactly one config type's own id key in its parameters ([typeId, entityName, pkField, label, id]), else null. Pure. */
    static Map connectionNamed(Map parameters) {
        List<Map> named = SharedConfigAccessSupport.CONFIG_TYPE_REGISTRY.collect { String typeId, Map type ->
            [typeId: typeId, entityName: type.entityName, pkField: type.pkField, label: type.label, id: parameters?.get(type.pkField)?.toString()?.trim()]
        }.findAll { it.id }
        return named.size() == 1 ? named[0] : null
    }

    /** Why a stamp cannot be used, or null: a map of a dotted path (up to four field names) to one of STAMP_VALUES. Pure. */
    static String stampProblem(Object stamp) {
        if (stamp == null) return null
        if (!(stamp instanceof Map)) return "The webhook's stamp maps a path in the document to one of ${STAMP_VALUES.join(', ')}.".toString()
        for (Map.Entry e : ((Map) stamp).entrySet()) {
            if (!(e.key?.toString() ==~ STAMP_PATH)) return "The stamp path '${e.key}' is not a dotted path of up to four field names.".toString()
            if (!(e.value in STAMP_VALUES)) return "The stamp at ${e.key} is one of ${STAMP_VALUES.join(', ')}, not '${e.value}'.".toString()
        }
        return null
    }

    /** The document with each stamp's value written at its path; maps on the path are copied or made, the input is untouched. Pure. */
    static Map stamped(Map data, Map stamp, Map<String, String> values) {
        Map out = new LinkedHashMap(data)
        (stamp ?: [:]).each { Object path, Object what ->
            List<String> parts = path.toString().split(/\./) as List<String>
            Map at = out
            parts.init().each { String part ->
                Object next = at.get(part)
                Map copy = next instanceof Map ? new LinkedHashMap((Map) next) : new LinkedHashMap()
                at.put(part, copy)
                at = copy
            }
            at.put(parts.last(), values.get(what as String))
        }
        return out
    }

    /** The recipients column holds 255 characters: a longer list keeps what fits and says how many more. */
    static String fitRecipients(String recipients) {
        if (recipients == null || recipients.length() <= 255) return recipients
        List<String> all = recipients.split(/,\s*/) as List<String>
        List<String> kept = []
        for (String r : all) {
            String next = (kept + [r]).join(", ") + " (+${all.size() - kept.size() - 1} more)"
            if (next.length() > 255) break
            kept << r
        }
        return kept.join(", ") + " (+${all.size() - kept.size()} more)"
    }

    private static Map<String, Object> inTenant(def ec, Map deployment, Closure<Map> body) {
        Map<String, Object> out = QuerySourceScope.withTenant(ec, [userScriptId: deployment?.userScriptId]) { String tenantId ->
            if (deployment.companyUserGroupId != tenantId) return [error: "The schedule and its insight belong to different tenants."]
            return body.call(tenantId)
        }
        if (out.error instanceof Map) return [error: ((Map) out.error).message]
        return out
    }

    private static String queryName(def ec, Map deployment) {
        return ec.entity.find("jexl.script.UserScript").condition("userScriptId", deployment.userScriptId).useCache(false).one()?.scriptName ?: FALLBACK_NAME
    }

    /** Who a schedule's emails reach: its To and Cc addresses, less those of disabled accounts (DRP-227). */
    static List<String> emailRecipients(def ec, String scriptDeploymentId) {
        List<String> out = []
        ec.entity.find("jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", scriptDeploymentId)
                .condition("deliveryServiceName", EMAIL_SERVICE).condition("isActive", "Y").useCache(false).list().each { d ->
            Map params = d.parametersJson ? (Map) new groovy.json.JsonSlurper().parseText(d.parametersJson as String) : [:]
            out.addAll(addresses(params.toAddresses) + addresses(params.ccAddresses))
        }
        return AuditDigestSupport.withoutDisabled(ec, out.unique())
    }

    /** A comma-separated address list as its trimmed, non-blank entries. */
    static List<String> addresses(Object raw) {
        return (raw?.toString() ?: "").split(",")*.trim().findAll { it } as List<String>
    }
}
