package darpan.admin.transfer

import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantScopedFinder
import groovy.transform.CompileDynamic

import java.sql.Timestamp

/**
 * DAR-ADMIN-006. What an admin config transfer moves, as data: one entry per kind, in creation order, so export, diff
 * and import walk the same table and every column of every entity travels without a field list to keep in step.
 *
 * <p>A kind's {@code refFields} are columns holding another record's id; they travel as refs ({@code KIND:sourceId}),
 * never as ids, and only the importer turns a ref back into a target id. {@code children} hang off their parent by
 * {@code parentFields} (same-named columns copied from the parent row); a child with its own minted {@code pkField} keeps
 * its target id by position on update, any other child is replaced. Secrets ({@code encrypt="true"}, and a kind's
 * {@code extraSecretFields}) never travel.</p>
 */
@CompileDynamic
class TransferSpecs {

    static final int BUNDLE_VERSION = 1

    static final String NETSUITE_AUTH = "NETSUITE_AUTH"
    static final String SHOPIFY_AUTH = "SHOPIFY_AUTH"
    static final String HOTWAX_OMS_REST = "HOTWAX_OMS_REST"
    static final String NETSUITE_SUITEQL = "NETSUITE_SUITEQL"
    static final String CONC = "CONC"
    static final String RUN = "RUN"
    static final String RULE = "RULE"
    static final String AUDIT = "AUDIT"
    static final String STATEMENT = "STATEMENT"
    static final String CHECK = "CHECK"
    /**
     * DAR-BE-160. Carried by a tenant config version, and (DAR-BE-188) by an admin transfer asked for its automations
     * (export#ConfigBundle includeAutomations).
     */
    static final String AUTOMATION = "AUTOMATION"
    /** DAR-BE-160. A lifecycle (darpan.reconciliation.Reconciliation) and its questions; version-only, like AUTOMATION. */
    static final String LIFECYCLE = "LIFECYCLE"
    static final String QUESTION = "QUESTION"
    /**
     * DAR-BE-188. A tenant's chat space (darpan.reconciliation.TenantChatSpace), carried when an automation posts to it.
     * Its webhooks are stored in clear but are bearer secrets, so they travel only sealed, like a connection's credentials.
     */
    static final String CHAT_SPACE = "CHAT_SPACE"
    /**
     * DAR-BE-188. A run's compare scope by its run and position ({@code SCOPE:<ruleSetId>#<index>}), as an automation
     * names it in a transfer: a scope has no ref of its own, and keeps its target id by position like a rule does.
     */
    static final String SCOPE = "SCOPE"
    /**
     * DAR-BE-161. A tenant's knowledge entries (darpan.knowledge.KnowledgeEntry), ACTIVE and RETIRED (statusId travels, so a
     * retire reaches the target). Imported only into the tenant they came from (ConfigTransferImporter.knowledgeGate).
     */
    static final String KNOWLEDGE = "KNOWLEDGE"
    /**
     * DAR-BE-236, DAR-BE-334. A tenant's queries (jexl.script.UserScript) with their schedules and deliveries, carried with
     * automations (a whole-tenant transfer, and every config version). A read's saved run and a delivery's chat space
     * travel as refs (JSON_KEYED_REF_FIELDS); who owns it and when it runs stay the target's (the importer owns what it
     * creates), and a schedule created by an import arrives switched off.
     */
    static final String SCRIPT = "SCRIPT"
    /** DAR-BE-237. A script's deployment, a child kind like RULE: its ref lets a version restore put it back under its own id. */
    static final String DEPLOYMENT = "DEPLOYMENT"
    /** Kinds that live only as children of another kind's record (refs to them resolve inside their parent). */
    static final List<String> CHILD_KINDS = [RULE, QUESTION, SCOPE, DEPLOYMENT].asImmutable()

    static final List<String> CONNECTION_KINDS = [NETSUITE_AUTH, SHOPIFY_AUTH, HOTWAX_OMS_REST].asImmutable()

    /** DAR-BE-188. The bundle lists whose records may carry sealedSecrets. */
    static final List<String> SEALED_LISTS = ["connections", "chatSpaces"].asImmutable()

    /** Never carried: the tenant, who and when. The importer stamps its own. */
    static final Set<String> STAMP_FIELDS = (["companyUserGroupId", "lastUpdatedStamp", "createdDate", "lastUpdatedDate",
                                              "createdByUserId"] as Set<String>).asImmutable()

    /**
     * DAR-BE-420: a connection's bin state is this instance's, so it stays behind (each connection kind drops it): an export
     * never carries it and an import never sets or clears it. Only connection kinds: an automation's own isArchived travels.
     */
    static final List<String> BIN_FIELDS = ["isArchived", "archivedDate"].asImmutable()

    /** Text columns holding a JSON list whose items name a connection by sourceConfigId (DAR-BE-118 lookups). */
    static final List<String> JSON_REF_FIELDS = ["conclusionLookupsJson"].asImmutable()

    /**
     * DAR-BE-160. Text columns holding a JSON map whose parameters name a config by id: an automation source keeps its
     * connection or query id in safeMetadataJson.parameters, under its connector's configParameterName.
     */
    static final List<String> JSON_PARAM_REF_FIELDS = ["safeMetadataJson"].asImmutable()

    /** DAR-BE-160. Text columns holding a JSON list whose items name a conclusion code by conclusionEnumId (a lifecycle's rules). */
    static final List<String> JSON_CONC_REF_FIELDS = ["conclusionRules"].asImmutable()
    /**
     * DAR-BE-334. JSON columns whose ids sit under known keys anywhere in the document: a query's read names its saved run
     * (savedRunId), a schedule's delivery its chat space (chatSpaceId). Dataset and audit ids in a read stay plain (they
     * are this instance's; a source refuses one that is not the tenant's). DAR-BE-458: a webhook delivery names its
     * connection by the config's own id key, so the connection travels (and is mapped) as a run's does; its destination
     * (a DataSourceDefinition) is shared data and stays plain.
     */
    static final Map<String, Map<String, String>> JSON_KEYED_REF_FIELDS = [
            readSpecJson  : [savedRunId: "RUN"],
            parametersJson: [chatSpaceId: "CHAT_SPACE", omsRestSourceConfigId: "HOTWAX_OMS_REST", shopifyAuthConfigId: "SHOPIFY_AUTH",
                             nsAuthConfigId: "NETSUITE_AUTH"],
    ].asImmutable() as Map<String, Map<String, String>>

    static final String CONCLUSION_ENUM_TYPE = "DarpanConclusion"

    private static final Map RULE_CHILD = [kind: RULE, entityName: "darpan.rule.Rule", pkField: "ruleId",
                                           parentFields: ["ruleSetId"], orderBy: ["sequenceNum", "ruleId"]]
    // positionKind: refs name a scope as SCOPE:<ruleSetId>#<index in this order> (DAR-BE-188); the scope record itself
    // carries no ref, so a run's records are what they were.
    private static final Map SCOPE_CHILD = [entityName: "darpan.rule.RuleSetCompareScope", pkField: "compareScopeId",
            mintPrefix: "CS_", parentFields: ["ruleSetId"], orderBy: ["objectType", "compareScopeId"], positionKind: SCOPE, children: [
            [entityName: "darpan.rule.RuleSetCompareSource", parentFields: ["compareScopeId"], orderBy: ["fileSide"],
             polymorphicRef: "sourceConfigId", children: [
                    [entityName: "darpan.rule.RuleSetCompareSourceKeyField", parentFields: ["compareScopeId", "fileSide"],
                     orderBy: ["sequenceNum"]],
                    [entityName: "darpan.rule.RuleSetCompareSourceFilter", parentFields: ["compareScopeId", "fileSide"],
                     orderBy: ["sequenceNum"]]]],
            [entityName: "darpan.rule.RuleSetConclusionRule", parentFields: ["compareScopeId"], orderBy: ["sequenceNum"],
             refFields: [conclusionEnumId: CONC], children: [
                    [entityName: "darpan.rule.RuleSetConclusionCondition", parentFields: ["compareScopeId", "sequenceNum"],
                     orderBy: ["conditionSeq"]]]]]]

    /** DAR-BE-334. A schedule's deliveries, by position under it; their last outcome is the target's own. */
    private static final Map DELIVERY_CHILD = [entityName: "jexl.script.UserScriptDeploymentDelivery", parentFields: ["scriptDeploymentId"],
            orderBy: ["deliverySeqId"], dropFields: ["lastOutcome", "lastMessage"], versionPlainFields: ["parametersJson"]]
    /** DAR-BE-236. A deployment keeps its target id by position under its script, like a rule under its run. DAR-BE-449: the
     *  audit it runs after travels as a ref; the run that last fired it is the target's own. DAR-BE-452: the automation it
     *  runs after stays behind (a check's automation travels only when the bundle holds it, a heldRefs case wired for
     *  top-level kinds only), so a new one arrives switched off with no trigger and is given one here; an existing one keeps
     *  its own. */
    private static final Map DEPLOYMENT_CHILD = [kind: DEPLOYMENT, entityName: "jexl.script.UserScriptDeployment", pkField: "scriptDeploymentId",
            parentFields: ["userScriptId"], orderBy: ["scriptDeploymentId"], refFields: [afterAuditId: AUDIT],
            dropFields: ["isActive", "nextRunDate", "lastRunDate", "lastRunStatus", "lastRunMessage", "lastRunUnits", "ownerUserId",
                         "lastAuditRunStamp", "afterAutomationId"],
            children: [DELIVERY_CHILD]]

    /** Creation order. naturalKey matches a record on the target; null means the operator maps it (connections). */
    static final List<Map> KINDS = [
            [kind: NETSUITE_AUTH, entityName: "darpan.reconciliation.NsAuthConfig", pkField: "nsAuthConfigId", naturalKey: null,
             grantType: SharedConfigAccessSupport.CONFIG_TYPE_NS_AUTH, dropFields: BIN_FIELDS],
            // DAR-BE-275: an app install's refresh token is single-use, so a copy on another instance would let the first
            // instance to refresh cut the other off. The install itself stays behind; the target installs the app again.
            [kind: SHOPIFY_AUTH, entityName: "darpan.shopify.ShopifyAuthConfig", pkField: "shopifyAuthConfigId", naturalKey: null,
             grantType: SharedConfigAccessSupport.CONFIG_TYPE_SHOPIFY_AUTH,
             dropFields: ["shopifyAppId", "refreshToken", "accessTokenExpiresDate", "refreshTokenExpiresDate", "grantedScopes", "installedDate"] + BIN_FIELDS],
            // DAR-OPS-029 S99-303: ordersPath and returnsPageSize left the model (no reader since the REST read retired); a bundle
            // made before still carries them, and the import drops them (retiredFields, DAR-BE-206) instead of refusing them as
            // UNKNOWN_FIELD. A column S35's ORPHAN_SCHEMA_DROPS removes joins its kind's retiredFields when it leaves the model.
            [kind: HOTWAX_OMS_REST, entityName: "darpan.hotwax.HotWaxOmsRestSourceConfig", pkField: "omsRestSourceConfigId",
             naturalKey: null, grantType: SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, extraSecretFields: ["headersJson"],
             retiredFields: ["ordersPath", "returnsPageSize"], dropFields: BIN_FIELDS],
            [kind: NETSUITE_SUITEQL, entityName: "darpan.reconciliation.NsSuiteQlSourceQuery", pkField: "nsSuiteQlSourceQueryId",
             naturalKey: "description", refFields: [nsAuthConfigId: NETSUITE_AUTH, omsStatusConfigId: HOTWAX_OMS_REST], children: [
                    [entityName: "darpan.reconciliation.NsSuiteQlSourceQueryField", parentFields: ["nsSuiteQlSourceQueryId"],
                     orderBy: ["sequenceNum", "recordFieldName"]]]],
            [kind: CONC, entityName: "moqui.basic.Enumeration", pkField: "enumId", naturalKey: "description"],
            // ownerReconciliationId names a lifecycle, which stays behind like automations do.
            [kind: RUN, entityName: "darpan.rule.RuleSet", pkField: "ruleSetId", mintPrefix: "RS_", naturalKey: "ruleSetName",
             dropFields: ["ownerReconciliationId"], children: [RULE_CHILD, SCOPE_CHILD]],
            // DAR-BE-199. The schedule is the instance's own, like the automations that carry it: it never travels.
            [kind: AUDIT, entityName: "darpan.audit.Audit", pkField: "auditId", naturalKey: "auditCode",
             dropFields: ["scheduleTime", "scheduleTimeZone", "scheduleActive"]],
            // DAR-BE-318 (ruling P2-10): the claim names a rules.* Must hold and outcome by id; judge config is not transferable
            // until plan 4, and an id minted here can name another row elsewhere, so the pair never travels.
            [kind: STATEMENT, entityName: "darpan.audit.AuditStatement", pkField: "statementId", naturalKey: "statementCode",
             refFields: [auditId: AUDIT], dropFields: ["claimRuleSetId", "claimOutcomeId"], children: [
                    // DAR-BE-348. A reason's own level, by position under its statement; the conclusion travels as a CONC ref.
                    [entityName: "darpan.audit.AuditReasonPriority", pkField: "reasonPriorityId", mintPrefix: "ARP_",
                     parentFields: ["statementId"], orderBy: ["conclusionEnumId"], refFields: [conclusionEnumId: CONC],
                     replaceOnUpdate: true]]],
            // DAR-BE-188. automationId is no value; it travels as a ref (heldRefs) only in a transfer that carries automations,
            // and only when the bundle holds the automation the check runs under. A version leaves it out, as before.
            // DAR-BE-206. graceDays is retired (a grace is an expected conclusion rule): a bundle or version made before
            // still carries it, and the import drops it (retiredFields) instead of refusing it as UNKNOWN_FIELD.
            [kind: CHECK, entityName: "darpan.audit.AuditCheck", pkField: "checkId", naturalKey: "checkCode",
             // DAR-BE-318 (ruling P2-10): pairFactTypeId names a rules.FactType minted on this instance (derived state).
             refFields: [savedRunId: RUN], dropFields: ["automationId", "pairFactTypeId"], heldRefs: [automationId: AUTOMATION],
             retiredFields: ["graceDays"],
             // A check's links to statements: only those of the audits in the bundle travel; links to other audits stay.
             // DAR-BE-196: conclusionCodes no longer travels (expected causes are the run's rules); S99-323 removed the column.
             // retiredListRefs: a bundle made before still carrying it is refused (FIELD_NOT_ALLOWED), not dropped like a
             // retiredFields column: its list meant something, which STATEMENT_LINK_EXPECTED moved onto the runs in the
             // database and not in the bundle, so importing it without the list would quietly lose that. Export it again.
             links: [entityName: "darpan.audit.AuditStatementCheck", parentFields: ["checkId"], refFields: [statementId: STATEMENT],
                     textListRefs: [ruleIds: RULE], retiredListRefs: ["conclusionCodes"]]],
            // DAR-BE-160. The morning audit runs an automation's own copy of its run's sources and exclusion filters, so a
            // version holds them. When it last and next fires and whether it is on are operational: they stay the
            // target's, and changing them is no config change. A source's config id travels as a ref inside
            // safeMetadataJson (JSON_PARAM_REF_FIELDS); its other id columns stay plain, as a version restores into the
            // tenant it came from.
            // DAR-BE-160. A lifecycle's questions: only those switched on (a rebuild switches the old ones off and keeps
            // them for history), parent before child. Its runs travel as RUN records marked ownedBy.
            [kind: LIFECYCLE, entityName: "darpan.reconciliation.Reconciliation", pkField: "reconciliationId",
             naturalKey: "reconciliationName", children: [
                    [kind: QUESTION, entityName: "darpan.reconciliation.ReconciliationRun", pkField: "reconciliationRunId",
                     parentFields: ["reconciliationId"], orderBy: ["runSequence", "reconciliationRunId"], activeOnly: "isActive",
                     selfRef: "parentReconciliationRunId", refFields: [ruleSetId: RUN, parentReconciliationRunId: QUESTION]]]],
            // DAR-BE-188. Matched by spaceName, unique per tenant whatever its case. The webhook is a sealed secret; the
            // Slack workspace install it posts through, and when it last sent a badge GIF, are this instance's. Transfer
            // only (notInVersion): a version's automations name their space by id, so a version holds no space. DAR-BE-479:
            // a bundle from an instance that still has googleChatWebhookUrl carries it (sealed); the import drops it.
            [kind: CHAT_SPACE, entityName: "darpan.reconciliation.TenantChatSpace", pkField: "chatSpaceId", naturalKey: "spaceName",
             notInVersion: true, retiredFields: ["googleChatWebhookUrl"],
             extraSecretFields: ["webhookUrl"], dropFields: ["slackInstallId", "lastBadgeGifDate"]],
            // savedRunId names a run, or a lifecycle when savedRunType is "reconciliation" (polymorphicKind). In a transfer
            // its run, compare scope and chat space travel as refs; the legacy question and mapping ids stay behind (a
            // mapping's automation is never carried). A version keeps all of these as the plain ids they are
            // (versionPlainFields): it restores into its own tenant, and its pack, so its hash, is what it was before.
            // OC81 (DAR-OPS-029 S29): an automation an audit's checks run through runs on that audit's schedule (DAR-BE-199),
            // so in a transfer its time and zone are the TARGET audit's (auditScheduleFields, dropped per row); a version keeps them.
            [kind: AUTOMATION, entityName: "darpan.reconciliation.ReconciliationAutomation", pkField: "automationId",
             naturalKey: "automationName", polymorphicRef: "savedRunId",
             refFields: [ruleSetId: RUN, chatSpaceId: CHAT_SPACE], positionRefs: [compareScopeId: SCOPE],
             dropFields: ["isActive", "nextScheduledFireTime", "lastScheduledFireTime", "reconciliationRunId", "reconciliationMappingId"],
             auditScheduleFields: ["scheduleExpr", "windowTimeZone"],
             versionPlainFields: ["ruleSetId", "chatSpaceId", "compareScopeId", "reconciliationRunId", "reconciliationMappingId"], children: [
                    [entityName: "darpan.reconciliation.ReconciliationAutomationSource", parentFields: ["automationId"],
                     orderBy: ["fileSide"], children: [
                            [entityName: "darpan.reconciliation.ReconciliationAutomationSourceFilter",
                             parentFields: ["automationId", "fileSide"], orderBy: ["sequenceNum"]]]]]],
            // DAR-BE-161. Matched by id in its own version restore, else by entryKey within the target tenant; the importer
            // stamps the tenant, creator and date.
            [kind: KNOWLEDGE, entityName: "darpan.knowledge.KnowledgeEntry", pkField: "knowledgeEntryId", mintPrefix: "KE_",
             naturalKey: "entryKey"],
            // DAR-BE-236. After the chat spaces and runs its deployments name. A script's own isActive is its content.
            [kind: SCRIPT, entityName: "jexl.script.UserScript", pkField: "userScriptId", naturalKey: "scriptName",
             // DAR-BE-466: a script travels as its text (scriptBody, read from its file); its file's location is this instance's own
             dropFields: ["ownerUserId", "scriptLocation"], versionPlainFields: ["readSpecJson"], children: [DEPLOYMENT_CHILD]],
    ].asImmutable()

    /** DAR-BE-466: the entity whose scriptBody is read from, and written to, its file (moqui-jexl ScriptBodyStore). */
    static final String SCRIPT_ENTITY = "jexl.script.UserScript"

    /** Every kind's name, for telling a ref inside JSON from a plain value. */
    static final Set<String> KIND_NAMES = ((KINDS*.kind as List<String>) + CHILD_KINDS as Set<String>).asImmutable()

    /** The bundle list each top-level kind travels in. */
    static final Map<String, String> BUNDLE_LISTS = [(NETSUITE_AUTH): "connections", (SHOPIFY_AUTH): "connections",
            (HOTWAX_OMS_REST): "connections", (NETSUITE_SUITEQL): "queries",
            (CONC): "conclusionCodes", (RUN): "runs", (AUDIT): "audits", (STATEMENT): "statements", (CHECK): "checks",
            (CHAT_SPACE): "chatSpaces", (AUTOMATION): "automations", (LIFECYCLE): "lifecycles", (KNOWLEDGE): "knowledge",
            (SCRIPT): "scripts"].asImmutable()

    static Map spec(String kind) {
        return KINDS.find { it.kind == kind }
    }

    static Map specForEntity(String entityName) {
        return KINDS.find { it.entityName == entityName }
    }

    /**
     * DAR-BE-188. A kind as a tenant config version carries it: its versionPlainFields travel as plain values, neither
     * refs nor dropped, exactly as before automations could leave their tenant.
     */
    static Map versionSpec(Map spec) {
        List<String> plain = (spec?.versionPlainFields ?: []) as List<String>
        List<Map> children = (spec?.children ?: []) as List<Map>
        // DAR-BE-236: a child's plain fields too (a deployment names its chat space by id in a version).
        List<Map> versionChildren = children.collect { versionSpec(it) }
        boolean childChanged = (0..<children.size()).any { !versionChildren[it].is(children[it]) }
        if (!plain && !childChanged) return spec
        Map out = new LinkedHashMap(spec)
        if (childChanged) out.children = versionChildren
        out.refFields = ((spec.refFields ?: [:]) as Map).findAll { k, v -> !(k in plain) }
        out.positionRefs = ((spec.positionRefs ?: [:]) as Map).findAll { k, v -> !(k in plain) }
        out.dropFields = ((spec.dropFields ?: []) as List<String>).findAll { !(it in plain) }
        // DAR-BE-334: a JSON column whose ids stay plain in a version (JSON_KEYED_REF_FIELDS are refs only in a transfer)
        out.plainJsonFields = plain.findAll { JSON_KEYED_REF_FIELDS.containsKey(it) }
        out.remove("versionPlainFields")
        out.remove("auditScheduleFields")   // OC81: a version restores its own tenant's automations as they were
        return out.asImmutable()
    }

    /**
     * DAR-BE-188. A record's heldRefs: each column naming a record the bundle holds becomes a ref; one naming a record it
     * does not hold is left out, as a dropped column is.
     */
    static void addHeldRefs(Map spec, Map rec, def row, Set<String> held) {
        ((spec.heldRefs ?: [:]) as Map<String, String>).each { String f, String kind ->
            String value = text(row.get(f))
            String r = value ? ref(kind, value) : null
            if (r && r in held) ((Map) rec.refs).put(f, r)
        }
    }

    /** DAR-BE-188. The ref of the scope at index in its run (SCOPE_CHILD order). */
    static String scopeRef(String ruleSetId, int index) {
        return ref(SCOPE, "${ruleSetId}#${index}".toString())
    }

    /** [ruleSetId, index] of a scope ref's id; null when it is not one. */
    static List parseScopeId(String id) {
        int hash = id ? id.lastIndexOf('#') : -1
        if (hash <= 0 || !(id.substring(hash + 1) ==~ /\d+/)) return null
        return [id.substring(0, hash), id.substring(hash + 1) as int]
    }

    static String ref(String kind, String sourceId) {
        return "${kind}:${sourceId}".toString()
    }

    /** [kind, id] of a ref; null when the text is not one (a literal such as UNEXPLAINED in a code list). */
    static List<String> parseRef(Object value) {
        String text = value?.toString()
        int colon = text ? text.indexOf(':') : -1
        if (colon <= 0 || colon == text.length() - 1) return null
        String kind = text.substring(0, colon)
        return kind ==~ /[A-Z_]+/ ? [kind, text.substring(colon + 1)] : null
    }

    /** A connection kind whose entity is not defined on this instance is skipped in the catalog and blocks on import. */
    static boolean isEntityAvailable(def ec, String entityName) {
        return entityName && ec.entity.isEntityDefined(entityName)
    }

    static String shortName(String entityName) {
        return entityName.substring(entityName.lastIndexOf('.') + 1)
    }

    /** Columns that travel as plain values: every field less keys, stamps, dropped and secret columns and ref columns. */
    static List<String> valueFields(def ec, Map spec) {
        def ed = ec.entity.getEntityDefinition(spec.entityName as String)
        Set<String> skip = new HashSet<String>(STAMP_FIELDS)
        skip.addAll((spec.parentFields ?: []) as List<String>)
        skip.addAll((spec.dropFields ?: []) as List<String>)
        skip.addAll(((spec.refFields ?: [:]) as Map).keySet() as Set<String>)
        skip.addAll(((spec.positionRefs ?: [:]) as Map).keySet() as Set<String>)
        skip.addAll(((spec.textListRefs ?: [:]) as Map).keySet() as Set<String>)
        if (spec.polymorphicRef) skip.add(spec.polymorphicRef as String)
        if (spec.pkField) skip.add(spec.pkField as String)
        return (ed.getAllFieldNames() as List<String>).findAll { !(it in skip) && !isSecret(ed, it) }
    }

    /** Columns pointing at reference data that the entity declares no relationship for: field -> [entity, its key]. */
    static final Map<String, Map<String, List<String>>> UNDECLARED_REFERENCES = [
            "darpan.audit.AuditCheck": [amountCurrencyUomId: ["moqui.basic.Uom", "uomId"]]].asImmutable()

    /**
     * OC82 (DAR-OPS-029 S29, from S13). Value columns naming an Enumeration of one type: entity -> field -> enumTypeId. An
     * id of another type blocks as missing reference data, as add#AuditStatement refuses a category that is no AuditCategory.
     */
    static final Map<String, Map<String, String>> ENUM_TYPES = [
            "darpan.audit.Audit"                   : [periodEnumId: "AuditPeriod"],
            "darpan.audit.AuditStatement"          : [categoryEnumId: "AuditCategory", weightEnumId: "AuditStatementWeight",
                                                      priorityEnumId: "AuditPriority"],
            "darpan.audit.AuditReasonPriority"     : [priorityEnumId: "AuditPriority"],
            "darpan.audit.AuditCheck"              : [fixWhereEnumId: "DarpanSystemSource"],
            "darpan.reconciliation.TenantChatSpace": [chatProviderEnumId: "DarpanChatProvider"]].asImmutable() as Map<String, Map<String, String>>

    /** Reference data a source points at that the target must already have; an instance-local remote is gated apart. */
    static final Set<String> REFERENCE_SKIP_ENTITIES = (["moqui.service.message.SystemMessageRemote"] as Set<String>).asImmutable()

    /** Value columns that name a reference-data row (an Enumeration, a Uom): [field, entityName, relatedField]. */
    static List<List<String>> referenceColumns(def ec, Map spec) {
        String entityName = spec.entityName as String
        Set<String> values = valueFields(ec, spec) as Set<String>
        List<List<String>> out = []
        ec.entity.getEntityDefinition(entityName).getRelationshipsInfo(false).each { rel ->
            if (!rel.isTypeOne || rel.relatedEntityName in REFERENCE_SKIP_ENTITIES || rel.keyMap.size() != 1) return
            String field = rel.keyMap.keySet().first() as String
            if (field in values) out << [field, rel.relatedEntityName as String, rel.keyMap[field] as String]
        }
        (UNDECLARED_REFERENCES[entityName] ?: [:]).each { String field, List<String> target ->
            if (field in values) out << [field, target[0], target[1]]
        }
        return out
    }

    /** The ref columns a record of this spec may carry. */
    static Set<String> refColumns(Map spec) {
        Set<String> out = new HashSet<String>(((spec.refFields ?: [:]) as Map).keySet() as Set<String>)
        out.addAll(((spec.positionRefs ?: [:]) as Map).keySet() as Set<String>)
        out.addAll(((spec.heldRefs ?: [:]) as Map).keySet() as Set<String>)
        if (spec.polymorphicRef) out.add(spec.polymorphicRef as String)
        return out
    }

    /** Every column that is not encrypted: what a read may select. */
    static List<String> readableFields(def ec, String entityName) {
        def ed = ec.entity.getEntityDefinition(entityName)
        return (ed.getAllFieldNames() as List<String>).findAll { !isSecret(ed, it) }
    }

    /** Encrypted columns that travel sealed. A secret the kind drops (dropFields) stays behind like any dropped column. */
    static List<String> secretFields(def ec, String entityName) {
        def ed = ec.entity.getEntityDefinition(entityName)
        List<String> dropped = (specForEntity(entityName)?.dropFields ?: []) as List<String>
        return (ed.getAllFieldNames() as List<String>).findAll { isSecret(ed, it) && !(it in dropped) }.sort()
    }

    /**
     * An encrypted column, or one a kind names in extraSecretFields: headersJson is plain text but may carry an auth
     * header (OmsRestSourceSupport only ever shows safeHeaderNames), so it is never read, sent, diffed or written.
     */
    private static boolean isSecret(def ed, String fieldName) {
        if (ed.getFieldInfo(fieldName).encrypt) return true
        return fieldName in ((specForEntity(ed.getFullEntityName() as String)?.extraSecretFields ?: []) as List<String>)
    }

    /** A bundle carries every value as text, so the same value reads the same on any database. */
    static String text(Object value) {
        if (value == null) return null
        if (value instanceof BigDecimal) return ((BigDecimal) value).stripTrailingZeros().toPlainString()
        if (value instanceof Timestamp) return value.toString()
        return value.toString()
    }

    /** Admin reads span tenants by design; every caller adds its explicit companyUserGroupId (or parent) condition. */
    static def finder(def ec, String entityName) {
        return TenantScopedFinder.findGlobalUnscoped(ec, entityName,
                "DAR-ADMIN-006 config transfer: the caller names the tenant or a parent already proven the tenant's")
    }
}
