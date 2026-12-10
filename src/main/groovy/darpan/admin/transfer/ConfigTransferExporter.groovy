package darpan.admin.transfer

import darpan.admin.AdminAuditSupport
import darpan.audit.AuditSchedule
import darpan.facade.common.ConnectionBin
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import groovy.json.JsonException
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.CompileDynamic
import org.moqui.impl.entity.FieldInfo

import javax.crypto.SecretKey

import org.moqui.jexl.script.ScriptBodyStore

import static darpan.admin.transfer.TransferSpecs.*

/**
 * DAR-ADMIN-006. The source side of a config transfer: what a tenant can send (catalog) and the bundle itself.
 *
 * <p>Every read names the tenant explicitly; a child row is read only through a parent already proven the tenant's.
 * An encrypted column is never selected, so nothing is decrypted and no secret reaches the bundle. Every id that points
 * at another record is written as a ref through a namer; the bundle builder's namer also records what was reached, which
 * is how an audit pulls in its runs, a run its queries and connections, and so on. The importer runs {@link #record} on
 * the TARGET's rows too, with a namer that keeps target ids, so both sides of a diff come out of the same code.</p>
 */
@CompileDynamic
class ConfigTransferExporter {

    /** The tenant's audits, runs and connections, for the pick and map steps. Null (with an error) for an unknown tenant. */
    static Map<String, Object> catalog(def ec, String tenantId) {
        if (!requireTenant(ec, tenantId)) return null
        List audits = finder(ec, "darpan.audit.Audit").condition("companyUserGroupId", tenantId).orderBy("auditCode")
                .useCache(false).list()
        List statements = finder(ec, "darpan.audit.AuditStatement").condition("companyUserGroupId", tenantId).useCache(false).list()
        List links = finder(ec, "darpan.audit.AuditStatementCheck").condition("companyUserGroupId", tenantId).useCache(false).list()
        List checks = finder(ec, "darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId).useCache(false).list()
        Map<String, String> auditIdByStatement = statements.collectEntries { [(it.statementId as String): it.auditId as String] }
        Map<String, String> codeByAuditId = audits.collectEntries { [(it.auditId as String): it.auditCode as String] }
        Map<String, String> runByCheck = checks.collectEntries { [(it.checkId as String): it.savedRunId as String] }

        Map<String, Set<String>> auditCodesByRun = [:].withDefault { new TreeSet<String>() }
        links.each { link ->
            String runId = runByCheck[link.checkId as String]
            String auditCode = codeByAuditId[auditIdByStatement[link.statementId as String]]
            if (runId && auditCode) auditCodesByRun[runId].add(auditCode)
        }

        List<Map> auditList = audits.collect { audit ->
            Set<String> statementIds = statements.findAll { it.auditId == audit.auditId }*.statementId.collect { it as String } as Set
            [auditId       : audit.auditId, auditCode: audit.auditCode, auditName: audit.auditName,
             statementCount: statementIds.size(),
             checkCount    : links.findAll { (it.statementId as String) in statementIds }*.checkId.unique().size()] as Map
        }
        // A run a lifecycle owns stays with the lifecycle, so it is not offered.
        List<Map> runList = finder(ec, "darpan.rule.RuleSet").condition("companyUserGroupId", tenantId)
                .condition("ownerReconciliationId", null).orderBy("ruleSetName").useCache(false).list().collect { rs ->
            [savedRunId: rs.ruleSetId, ruleSetName: rs.ruleSetName, auditCodes: (auditCodesByRun.get(rs.ruleSetId as String) ?: []) as List] as Map
        }

        List<Map> connections = []
        CONNECTION_KINDS.each { String kind ->
            Map kindSpec = TransferSpecs.spec(kind)
            if (!isEntityAvailable(ec, kindSpec.entityName as String)) return
            // DAR-BE-420: a binned connection is not offered (it left every list); a picked run that reads one still carries it.
            finder(ec, kindSpec.entityName as String).condition("companyUserGroupId", tenantId)
                    .selectFields([kindSpec.pkField, "description", ConnectionBin.ARCHIVED_FIELD]).useCache(false).list()
                    .findAll { !ConnectionBin.isBinned(it) }.each { row ->
                connections << ConfigTransferExporter.connectionEntry(kind, row.get(kindSpec.pkField) as String, row.description as String, false)
            }
            SharedConfigAccessSupport.listSharedConfigIdsForTenant(ec, kindSpec.grantType as String, tenantId).each { String id ->
                def row = finder(ec, kindSpec.entityName as String).condition(kindSpec.pkField as String, id)
                        .selectFields([kindSpec.pkField, "description", ConnectionBin.ARCHIVED_FIELD]).useCache(false).one()
                if (row != null && !ConnectionBin.isBinned(row)) connections << ConfigTransferExporter.connectionEntry(kind, id, row.description as String, true)
            }
        }
        return [audits: auditList, runs: runList, connections: sortConnections(connections)] as Map<String, Object>
    }

    /**
     * The bundle: the picked audits with everything they reach, the picked runs, and the picked connections. Null (with
     * an error) when something picked is not the tenant's; another tenant's audit reads exactly like an unknown one.
     *
     * <p>DAR-ADMIN-007: with secretsPublicKey (the target's, from begin#SecretHandoff) every owned connection's non-empty
     * secret columns are sealed to that key in sealedSecrets, and one AdminAuditLog row records what was sealed and to
     * which key, never a value. Without it nothing secret is read, exactly as before.</p>
     *
     * <p>DAR-BE-188: includeAutomations (an admin transfer of a whole tenant) adds what a version holds beyond audits and
     * runs: every lifecycle, and the automations of the runs and lifecycles held. In a transfer an automation's run,
     * compare scope and chat space travel as refs, and the chat spaces it posts to travel too, their webhooks sealed
     * with the connections' credentials. A version (forVersion) carries automations as it always has.</p>
     */
    static Map<String, Object> bundle(def ec, String tenantId, List auditCodes, List savedRunIds, List connectionRefs,
                                      String sourceInstanceLabel, String secretsPublicKey = null, boolean forVersion = false,
                                      boolean includeAutomations = false) {
        if (!requireTenant(ec, tenantId)) return null
        boolean withAutomations = forVersion || includeAutomations
        Map<String, Object> bundleKey = null
        if (text(secretsPublicKey)) {
            try {
                bundleKey = SecretSeal.newBundleKey(text(secretsPublicKey))
            } catch (IllegalArgumentException e) {
                ec.message.addError(e.message)
                return null
            }
        }
        Map<String, Set<String>> reached = [:].withDefault { new LinkedHashSet<String>() }
        Closure<String> namer = { String kind, Object id ->
            String sourceId = text(id)
            reached[kind].add(sourceId)
            return TransferSpecs.ref(kind, sourceId)
        }

        List audits = ((auditCodes ?: []) as List).collect { Object code ->
            def audit = finder(ec, "darpan.audit.Audit").condition("companyUserGroupId", tenantId)
                    .condition("auditCode", text(code)).useCache(false).list().find()
            if (audit == null) ec.message.addError("Audit '${code}' was not found.")
            return audit
        }
        if (ec.message.hasError()) return null
        audits = audits.unique { it.auditId }.sort { it.auditCode }
        List<String> auditIds = audits*.auditId.collect { it as String }
        Map<String, Integer> auditOrder = auditIds.withIndex().collectEntries { String id, int i -> [(id): i] }

        List statements = auditIds ? finder(ec, "darpan.audit.AuditStatement").condition("companyUserGroupId", tenantId)
                .condition("auditId", "in", auditIds).useCache(false).list()
                .sort { a, b -> auditOrder[a.auditId as String] <=> auditOrder[b.auditId as String] ?:
                        (a.sequenceNum as Long) <=> (b.sequenceNum as Long) ?: a.statementCode <=> b.statementCode } : []
        List<String> statementIds = statements*.statementId.collect { it as String }
        List links = statementIds ? finder(ec, "darpan.audit.AuditStatementCheck").condition("companyUserGroupId", tenantId)
                .condition("statementId", "in", statementIds).useCache(false).list() : []
        List<String> checkIds = links*.checkId.collect { it as String }.unique()
        List checks = checkIds ? finder(ec, "darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId)
                .condition("checkId", "in", checkIds).orderBy("checkCode").useCache(false).list() : []

        Set<String> runIds = new LinkedHashSet<String>(checks*.savedRunId.findAll { it }.collect { it as String })
        Set<String> pickedRunIds = ((savedRunIds ?: []) as List).collect { text(it) }.findAll { it } as Set<String>
        runIds.addAll(pickedRunIds)
        // DAR-BE-160: a version holds every lifecycle, and the runs its switched-on questions ask.
        List lifecycles = withAutomations ? finder(ec, spec(LIFECYCLE).entityName as String).condition("companyUserGroupId", tenantId)
                .orderBy(["reconciliationName", "reconciliationId"]).useCache(false).list() : []
        if (lifecycles) {
            finder(ec, "darpan.reconciliation.ReconciliationRun").condition("companyUserGroupId", tenantId)
                    .condition("reconciliationId", "in", lifecycles*.reconciliationId).useCache(false).list()
                    .findAll { it.isActive != "N" && it.ruleSetId }.each { runIds.add(it.ruleSetId as String) }
        }
        // DAR-BE-236, DAR-BE-334: the tenant's queries travel with its automations, and the saved runs their reads name with them.
        List scripts = withAutomations ? finder(ec, spec(SCRIPT).entityName as String).condition("companyUserGroupId", tenantId)
                .orderBy(["scriptName", "userScriptId"]).useCache(false).list() : []
        // A read naming a run the tenant does not have (deleted since, or a typo) keeps that id plain: it fails closed when the
        // query runs, and never stops a version or transfer of the rest.
        Set<String> queryRunIds = scripts.collectMany { s -> keyedValues(s.readSpecJson, "savedRunId") } as Set<String>
        Set<String> heldQueryRuns = queryRunIds ? (finder(ec, "darpan.rule.RuleSet").condition("companyUserGroupId", tenantId)
                .condition("ruleSetId", "in", queryRunIds).useCache(false).list()*.ruleSetId.collect { it as String } as Set<String>) : ([] as Set<String>)
        runIds.addAll(heldQueryRuns)
        List runs = runIds ? finder(ec, "darpan.rule.RuleSet").condition("companyUserGroupId", tenantId)
                .condition("ruleSetId", "in", runIds).orderBy(["ruleSetName", "ruleSetId"]).useCache(false).list() : []
        (runIds - (runs*.ruleSetId.collect { it as String } as Set)).each { String id ->
            ec.message.addError("Run '${id}' was not found.")
        }
        if (ec.message.hasError()) return null

        List<Map> auditRecords = audits.collect { labelled(record(ec, spec(AUDIT), it, namer), it.auditCode) }
        List<Map> statementRecords = statements.collect {
            labelled(record(ec, spec(STATEMENT), it, namer), "${codeOf(audits, it.auditId)} ${it.statementCode}")
        }
        List<Map> checkRecords = checks.collect { check ->
            Map rec = labelled(record(ec, spec(CHECK), check, namer), check.label ?: check.checkCode)
            rec.links = linkRecords(ec, check.checkId as String, links.findAll { it.checkId == check.checkId }, statementIds, namer)
            return rec
        }
        List<Map> runRecords = runs.collect { run ->
            Map rec = labelled(record(ec, spec(RUN), run, namer), run.ruleSetName ?: run.ruleSetId)
            // A run a lifecycle owns says so: it lands as that lifecycle's again. Only a bundle that holds lifecycles
            // carries one (the catalog does not offer them).
            if (withAutomations && text(run.ownerReconciliationId)) rec.ownedBy = namer(LIFECYCLE, run.ownerReconciliationId)
            return rec
        }
        List<Map> lifecycleRecords = lifecycles.collect {
            labelled(record(ec, spec(LIFECYCLE), it, namer), it.reconciliationName ?: it.reconciliationId)
        }

        // DAR-BE-160: a version also holds the automations of the runs it holds (read before the queries: a source can
        // name a query no run uses). A lifecycle's or a mapping's automation has no saved run here and waits.
        List<Map> automationRecords = []
        if (withAutomations) {
            Set<String> heldRuns = runs*.ruleSetId.collect { it as String } as Set<String>
            Set<String> heldLifecycles = lifecycles*.reconciliationId.collect { it as String } as Set<String>
            Map automationSpec = forVersion ? versionSpec(spec(AUTOMATION)) : spec(AUTOMATION)
            automationRecords = finder(ec, spec(AUTOMATION).entityName as String).condition("companyUserGroupId", tenantId)
                    .orderBy(["automationName", "automationId"]).useCache(false).list()
                    .findAll { (it.savedRunId as String) in (polymorphicKind(ec, spec(AUTOMATION), it) == LIFECYCLE ? heldLifecycles : heldRuns) }
                    .collect { labelled(record(ec, automationSpec, it, namer), it.automationName ?: it.automationId) }
        }
        // DAR-BE-188: in a transfer a check names the automation it runs under, when that automation travels too (a
        // daily automation and the audit's own can share a run, so only the source can say which one it is).
        if (includeAutomations && !forVersion) {
            Set<String> heldAutomations = automationRecords*.ref.collect { it as String } as Set<String>
            checks.eachWithIndex { check, int i -> TransferSpecs.addHeldRefs(spec(CHECK), checkRecords[i], check, heldAutomations) }
        }

        Map scriptSpec = forVersion ? versionSpec(spec(SCRIPT)) : spec(SCRIPT)
        Closure<String> scriptNamer = { String kind, Object id -> kind == RUN && !((id as String) in heldQueryRuns) ? text(id) : namer(kind, id) }
        List<Map> scriptRecords = scripts.collect { labelled(record(ec, scriptSpec, it, scriptNamer), it.scriptName ?: it.userScriptId) }

        // DAR-BE-188: the chat spaces those automations (and DAR-BE-236 script deployments) post to, the tenant's own only.
        List<Map> chatSpaceRecords = []
        Set<String> spaceIds = reached[CHAT_SPACE]
        if (spaceIds) {
            String spaceEntity = spec(CHAT_SPACE).entityName as String
            List spaces = finder(ec, spaceEntity).condition("companyUserGroupId", tenantId).condition("chatSpaceId", "in", spaceIds)
                    .selectFields(readableFields(ec, spaceEntity)).orderBy(["spaceName", "chatSpaceId"]).useCache(false).list()
            (spaceIds - (spaces*.chatSpaceId.collect { it as String } as Set)).each { String id ->
                ec.message.addError("A routine posts to chat space '${id}', which tenant ${tenantId} does not own.")
            }
            chatSpaceRecords = spaces.collect {
                Map rec = labelled(record(ec, spec(CHAT_SPACE), it, namer), it.spaceName ?: it.chatSpaceId)
                rec.secretFields = secretFields(ec, spaceEntity)
                return rec
            }
        }

        // DAR-BE-161: the tenant's knowledge entries, ACTIVE and RETIRED (statusId travels, so a retire reaches the
        // target), by entryKey. Absent when it has none, so a tenant without any keeps the pack (and its hash) it had before.
        List<Map> knowledgeRecords = finder(ec, spec(KNOWLEDGE).entityName as String).condition("companyUserGroupId", tenantId)
                .orderBy(["entryKey", "knowledgeEntryId"]).useCache(false).list()
                .collect { labelled(record(ec, spec(KNOWLEDGE), it, namer), it.title ?: it.entryKey) }

        List<Map> queryRecords = []
        Set<String> queryIds = reached[NETSUITE_SUITEQL]
        if (queryIds) {
            List queries = finder(ec, spec(NETSUITE_SUITEQL).entityName as String).condition("companyUserGroupId", tenantId)
                    .condition("nsSuiteQlSourceQueryId", "in", queryIds).selectFields(readableFields(ec, spec(NETSUITE_SUITEQL).entityName as String))
                    .orderBy(["description", "nsSuiteQlSourceQueryId"]).useCache(false).list()
            (queryIds - (queries*.nsSuiteQlSourceQueryId.collect { it as String } as Set)).each { String id ->
                ec.message.addError("A run uses SuiteQL query '${id}', which tenant ${tenantId} does not own.")
            }
            queryRecords = queries.collect { labelled(record(ec, spec(NETSUITE_SUITEQL), it, namer), it.description ?: it.nsSuiteQlSourceQueryId) }
        }

        List<Map> codeRecords = (reached[CONC] as List<String>).collect { String enumId -> conclusionRecord(ec, tenantId, enumId) }
                .sort { a, b -> a.label <=> b.label ?: a.ref <=> b.ref }

        ((connectionRefs ?: []) as List).each { Object picked ->
            List<String> parsed = parseRef(picked)
            if (parsed == null || !(parsed[0] in CONNECTION_KINDS) || pickedBinned(ec, parsed[0], parsed[1])) {
                // DAR-BE-420: a binned connection is never offered, so picking one by hand answers as for a missing one.
                ec.message.addError("Connection '${picked}' was not found.")
            }
            else reached[parsed[0]].add(parsed[1])
        }
        List<Map> connectionRecords = []
        [NETSUITE_AUTH, SHOPIFY_AUTH, HOTWAX_OMS_REST].each { String kind ->
            new ArrayList<String>(reached[kind]).each { String id ->
                Map rec = connectionRecord(ec, tenantId, kind, id, namer)
                if (rec == null) ec.message.addError("Connection '${TransferSpecs.ref(kind, id)}' was not found for tenant ${tenantId}.")
                else connectionRecords << rec
            }
        }
        if (ec.message.hasError()) return null
        Map<String, Object> secrets = bundleKey == null ? null : sealSecrets(ec, tenantId, connectionRecords, chatSpaceRecords, bundleKey)

        Map<String, Object> out = [bundleVersion  : BUNDLE_VERSION,
                source         : [instanceLabel: sourceInstanceLabel, darpanVersion: darpanVersion(ec), tenantUserGroupId: tenantId],
                connections    : sortConnections(connectionRecords),
                queries        : queryRecords,
                conclusionCodes: codeRecords,
                runs           : runRecords,
                audits         : auditRecords,
                statements     : statementRecords,
                checks         : checkRecords] as Map<String, Object>
        if (withAutomations) {
            out.lifecycles = lifecycleRecords
            // A version never holds a space (its automations name theirs by id), so its pack is what it was.
            if (!forVersion) out.chatSpaces = chatSpaceRecords
            out.automations = automationRecords
        }
        if (knowledgeRecords) out.knowledge = knowledgeRecords
        // DAR-BE-236: absent when the tenant has none, so its version pack (and hash) is what it was before.
        if (scriptRecords) out.scripts = scriptRecords
        if (secrets != null) out.secrets = secrets
        return out
    }

    /**
     * Seals each owned connection's, and each chat space's, non-empty secret columns (TransferSpecs.secretFields) into its
     * sealedSecrets, and logs one source AdminAuditLog row naming the records, the fields and the target key's fingerprint.
     * A column this instance cannot decrypt reads as Moqui's placeholder: it is never sealed (writing it back throws),
     * only named in unreadableSecrets, so the target asks for it instead.
     */
    private static Map<String, Object> sealSecrets(def ec, String tenantId, List<Map> connections, List<Map> chatSpaces,
                                                   Map<String, Object> bundleKey) {
        List<String> sealedLines = []
        (connections.findAll { !it.granted } + chatSpaces).each { Map rec ->
            Map kindSpec = TransferSpecs.spec((rec.kind ?: parseRef(rec.ref)[0]) as String)
            String entityName = kindSpec.entityName as String
            List<String> secretColumns = secretFields(ec, entityName)
            String id = parseRef(rec.ref)[1]
            def row = finder(ec, entityName).condition("companyUserGroupId", tenantId).condition(kindSpec.pkField as String, id)
                    .selectFields([kindSpec.pkField as String] + secretColumns).useCache(false).list().find()
            Map<String, Map> sealed = new TreeMap<String, Map>()
            List<String> unreadable = []
            secretColumns.each { String field ->
                String value = row?.get(field) as String
                if (value == FieldInfo.decryptFailedMagicString) unreadable << field
                else if (value) sealed[field] = SecretSeal.seal(bundleKey.key as SecretKey, rec.ref as String, field, value)
            }
            rec.sealedSecrets = sealed
            rec.unreadableSecrets = unreadable
            if (sealed || unreadable) {
                sealedLines << ("${rec.ref} (${sealed.keySet().join(', ')}" +
                        (unreadable ? "; unreadable here: ${unreadable.join(', ')}" : "") + ")").toString()
            }
        }
        AdminAuditSupport.record(ec, "admin.TransferAdminServices.export#ConfigBundle", "Tenant", tenantId,
                "Sealed credentials to key ${bundleKey.keyFingerprint}: ${sealedLines ? sealedLines.join('; ') : 'none'}".toString())
        return [wrappedKey: bundleKey.wrappedKey, keyFingerprint: bundleKey.keyFingerprint, alg: SecretSeal.ALG] as Map<String, Object>
    }

    /**
     * One row as a bundle record: {ref (kinds and ruled children), fields, refs, children}. namer(kind, id) writes each
     * id-bearing column; the polymorphic compare-source id takes its kind from the source's connector.
     */
    static Map<String, Object> record(def ec, Map spec, def row, Closure<String> namer) {
        Map<String, Object> out = [:]
        if (spec.kind && spec.pkField) out.ref = namer(spec.kind as String, row.get(spec.pkField as String))
        Map<String, Object> fields = [:]
        List<String> auditOwned = auditScheduleFieldsOf(ec, spec, row)
        valueFields(ec, spec).findAll { !(it in auditOwned) }.each { String f ->
            Object value = f == "scriptBody" && spec.entityName == SCRIPT_ENTITY ? ScriptBodyStore.read(ec, (Map) row) : row.get(f)
            if (f in JSON_REF_FIELDS) {
                fields[f] = rewriteLookups(value) { Map item -> namer(lookupKind(ec, item.systemEnumId) ?: "UNKNOWN", item.sourceConfigId) }
            } else if (f in JSON_CONC_REF_FIELDS) {
                fields[f] = rewriteConclusionRules(value) { Object id -> namer(CONC, id) }
            } else if (JSON_KEYED_REF_FIELDS.containsKey(f) && !(f in ((spec.plainJsonFields ?: []) as List<String>))) {
                fields[f] = rewriteKeyed(value, JSON_KEYED_REF_FIELDS[f]) { String kind, Object v -> namer(kind, v) }
            } else if (f in JSON_PARAM_REF_FIELDS) {
                // The row's connector says which parameter holds its config id, and of what kind.
                Map connector = text(row.get("systemEnumId")) ? SourceSystemConnectorSupport.resolve(ec, text(row.get("systemEnumId"))) : null
                String param = text(connector?.configParameterName)
                String kind = lookupKind(ec, row.get("systemEnumId"))
                fields[f] = param && kind ? rewriteParams(value) { String key, Object v -> key == param && text(v) ? namer(kind, v) : v } : text(value)
            } else {
                fields[f] = text(value)
            }
        }
        out.fields = fields
        Map<String, String> refs = [:]
        ((spec.refFields ?: [:]) as Map<String, String>).each { String f, String kind ->
            Object value = row.get(f)
            if (text(value)) refs[f] = namer(kind, value)
        }
        if (spec.polymorphicRef && text(row.get(spec.polymorphicRef as String))) {
            refs[spec.polymorphicRef as String] = namer(polymorphicKind(ec, spec, row), row.get(spec.polymorphicRef as String))
        }
        // DAR-BE-188: a compare scope by its run and position, which is how the target finds its own copy of it.
        ((spec.positionRefs ?: [:]) as Map<String, String>).each { String f, String kind ->
            if (text(row.get(f))) refs[f] = scopeRefOf(ec, row, text(row.get(f)))
        }
        out.refs = refs
        if (spec.children) {
            Map<String, List> children = [:]
            (spec.children as List<Map>).each { Map child ->
                children[shortName(child.entityName as String)] = childRows(ec, child, row).collect { record(ec, child, it, namer) }
            }
            out.children = children
        }
        return out
    }

    /**
     * OC81. The spec's auditScheduleFields when an audit's checks run through this row (it runs on that audit's schedule,
     * DAR-BE-199), else none. Both sides of a diff ask, so a target automation that follows its audit reads UNCHANGED.
     */
    static List<String> auditScheduleFieldsOf(def ec, Map spec, def row) {
        List<String> fields = (spec.auditScheduleFields ?: []) as List<String>
        if (!fields) return []
        Map audit = AuditSchedule.auditOfAutomation(ec, text(row.get("companyUserGroupId")), text(row.get(spec.pkField as String)))
        return audit ? fields : []
    }

    /**
     * SCOPE:<ruleSetId>#<index> for a compare scope of a run the row's tenant owns; a scope that is gone, or another
     * tenant's, stays SCOPE:<id>, a ref no bundle carries, so the target refuses it by name.
     */
    private static String scopeRefOf(def ec, def row, String compareScopeId) {
        Map scopeSpec = (spec(RUN).children as List<Map>).find { it.positionKind == SCOPE }
        def scope = finder(ec, scopeSpec.entityName as String).condition("compareScopeId", compareScopeId).useCache(false).one()
        def run = scope ? finder(ec, "darpan.rule.RuleSet").condition("ruleSetId", scope.ruleSetId)
                .condition("companyUserGroupId", row.get("companyUserGroupId")).useCache(false).list().find() : null
        if (run == null) return TransferSpecs.ref(SCOPE, compareScopeId)
        int index = childRows(ec, scopeSpec, run).findIndexOf { it.compareScopeId == compareScopeId }
        return TransferSpecs.scopeRef(run.ruleSetId as String, index)
    }

    /** A child spec's rows under one parent row, in the spec's order, without encrypted columns. */
    static List childRows(def ec, Map child, def parentRow) {
        def query = finder(ec, child.entityName as String).selectFields(readableFields(ec, child.entityName as String))
        (child.parentFields as List<String>).each { String f -> query.condition(f, parentRow.get(f)) }
        List rows = query.orderBy(child.orderBy as List<String>).useCache(false).list()
        // DAR-BE-160: a child switched off (a lifecycle's old question) is history, not config.
        return child.activeOnly ? rows.findAll { it.get(child.activeOnly as String) != "N" } : rows
    }

    /** A check's links to the given statements, in statement order: refs for the statement, the rules and the codes. */
    static List<Map> linkRecords(def ec, String checkId, List links, List<String> statementOrder, Closure<String> namer) {
        Map linkSpec = spec(CHECK).links as Map
        return links.findAll { (it.statementId as String) in statementOrder }
                .sort { statementOrder.indexOf(it.statementId as String) }
                .collect { link ->
                    Map rec = record(ec, linkSpec, link, namer)
                    Map<String, List<String>> listRefs = [:]
                    (linkSpec.textListRefs as Map<String, String>).each { String f, String kind ->
                        listRefs[f] = splitList(link.get(f)).collect { String id ->
                            // A code that is no conclusion enum (UNEXPLAINED) is a literal, not a record.
                            kind == CONC && !isConclusionEnum(ec, id) ? id : namer(kind, id)
                        }
                    }
                    rec.listRefs = listRefs
                    return rec
                }
    }

    /** The kind a polymorphic ref column names: an automation's saved run is a lifecycle or a run; a compare source's, its connector's. */
    private static String polymorphicKind(def ec, Map spec, def row) {
        if (spec.kind == AUTOMATION) return text(row.get("savedRunType")) == "reconciliation" ? LIFECYCLE : RUN
        return sourceKind(ec, row)
    }

    private static String sourceKind(def ec, def source) {
        String type = text(source.get("sourceConfigType"))
        if (type in [NETSUITE_AUTH, SHOPIFY_AUTH, HOTWAX_OMS_REST, NETSUITE_SUITEQL]) return type
        return lookupKind(ec, source.get("systemEnumId")) ?: (type ?: "UNKNOWN")
    }

    private static String lookupKind(def ec, Object systemEnumId) {
        String entityName = text(systemEnumId) ? SourceSystemConnectorSupport.resolve(ec, text(systemEnumId))?.configEntityName : null
        return entityName ? specForEntity(entityName as String)?.kind : null
    }

    /** The JSON a text column holds; null when it is blank or no JSON at all (the caller then keeps the text as it is). */
    static Object parseJson(Object raw) {
        String json = text(raw)
        if (!json?.trim()) return null
        try {
            return new JsonSlurper().parseText(json)
        } catch (JsonException ignored) {
            return null
        }
    }

    /** A JSON list whose map items have key passed through mapItem(item); text that is no such list is kept as it is. */
    private static String rewriteListItems(Object raw, String key, Closure<Object> mapItem) {
        Object parsed = parseJson(raw)
        if (!(parsed instanceof List)) return text(raw)
        return JsonOutput.toJson(((List) parsed).collect { Object item ->
            if (!(item instanceof Map) || !text(((Map) item).get(key))) return item
            Map copy = new LinkedHashMap((Map) item)
            copy.put(key, mapItem(copy))
            return copy
        })
    }

    /** A JSON list of lookups with each sourceConfigId mapped (mapId gets the lookup); other text is kept. */
    static String rewriteLookups(Object raw, Closure<String> mapId) {
        return rewriteListItems(raw, "sourceConfigId", mapId)
    }

    /**
     * DAR-BE-160. A JSON map whose "parameters" map passes each value through mapValue(key, value); text that is no such
     * map is kept as it is.
     */
    private static String rewriteParams(Object raw, Closure<Object> mapValue) {
        Object parsed = parseJson(raw)
        if (!(parsed instanceof Map) || !(((Map) parsed).parameters instanceof Map)) return text(raw)
        Map copy = new LinkedHashMap((Map) parsed)
        copy.parameters = ((Map) copy.parameters).collectEntries { k, v -> [(k): mapValue(k as String, v)] }
        return JsonOutput.toJson(copy)
    }

    /** DAR-BE-160. A JSON list whose items name a conclusion code by conclusionEnumId, each mapped; other text is kept. */
    static String rewriteConclusionRules(Object raw, Closure<Object> mapId) {
        return rewriteListItems(raw, "conclusionEnumId") { Map item -> mapId(item.conclusionEnumId) }
    }

    /**
     * DAR-BE-334. A JSON document with each value under one of keyKinds' keys (at any depth) passed through
     * mapValue(kind, value); text that is not JSON is kept as it is.
     */
    private static String rewriteKeyed(Object raw, Map<String, String> keyKinds, Closure<Object> mapValue) {
        Object parsed = parseJson(raw)
        if (!(parsed instanceof Map) && !(parsed instanceof List)) return text(raw)
        Closure walk
        walk = { Object node ->
            if (node instanceof Map) {
                return ((Map) node).collectEntries { k, v ->
                    String kind = keyKinds[k as String]
                    [(k): kind && (v instanceof CharSequence || v instanceof Number) && text(v) ? mapValue(kind, v) : walk(v)]
                }
            }
            if (node instanceof List) return ((List) node).collect { walk(it) }
            return node
        }
        return JsonOutput.toJson(walk(parsed))
    }

    /** The import side of rewriteKeyed: a keyed value that is a ref of a transfer kind maps through mapRef. */
    static String mapKeyedRefs(Object raw, Map<String, String> keyKinds, Closure<String> mapRef) {
        return rewriteKeyed(raw, keyKinds) { String kind, Object v ->
            List<String> parsed = parseRef(v)
            parsed && parsed[0] in KIND_NAMES ? mapRef(v as String) : v
        }
    }

    /** Every value under key, at any depth, of a JSON document (none when it is not JSON). */
    private static List<String> keyedValues(Object raw, String key) {
        List<String> out = []
        rewriteKeyed(raw, [(key): "_"]) { String kind, Object v -> out << (v as String); v }
        return out
    }

    /** The import side of rewriteParams: a parameter value that is a ref of a transfer kind maps through mapRef. */
    static String mapParamRefs(Object raw, Closure<String> mapRef) {
        return rewriteParams(raw) { String key, Object v ->
            List<String> parsed = parseRef(v)
            parsed && parsed[0] in KIND_NAMES ? mapRef(v as String) : v
        }
    }

    private static List<String> splitList(Object raw) {
        return (text(raw) ?: "").split(",").collect { it.trim() }.findAll { it } as List<String>
    }

    private static boolean isConclusionEnum(def ec, String enumId) {
        def e = enumId ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).useCache(true).one() : null
        return e != null && e.enumTypeId == CONCLUSION_ENUM_TYPE
    }

    static String darpanVersion(def ec) {
        return ec.factory.getComponentInfoList().find { it.name == "darpan" }?.version as String
    }

    static boolean requireTenant(def ec, String tenantId) {
        def group = tenantId ? ec.entity.find("moqui.security.UserGroup").condition("userGroupId", tenantId).useCache(false).one() : null
        if (group == null || group.groupTypeEnumId != TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID) {
            ec.message.addError("Tenant ${tenantId ?: '(missing)'} was not found.")
            return false
        }
        return true
    }

    private static Map conclusionRecord(def ec, String tenantId, String enumId) {
        def e = ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).useCache(false).one()
        // Carried, not dropped: the target's plan refuses it by name instead of a run arriving with a dangling code.
        if (e == null || e.enumTypeId != CONCLUSION_ENUM_TYPE) {
            return [ref: TransferSpecs.ref(CONC, enumId), kind: CONC, label: enumId, tenantOwned: false, enumId: enumId, missing: true]
        }
        def owner = finder(ec, "darpan.rule.TenantConclusion").condition("enumId", enumId).useCache(false).list().find()
        boolean own = owner != null && owner.companyUserGroupId == tenantId
        // DAR-OPS-034: what this tenant says the code is (no row: CAUSE), own code or shared.
        String causeKind = finder(ec, "darpan.rule.TenantConclusionKind").condition("companyUserGroupId", tenantId)
                .condition("enumId", enumId).useCache(false).one()?.causeKind ?: "CAUSE"
        Map rec = [ref: TransferSpecs.ref(CONC, enumId), kind: CONC, label: e.description ?: enumId, tenantOwned: own, causeKind: causeKind]
        // A shared code is looked up by its id first on the target; a tenant's own code only by its label.
        if (!own) rec.enumId = enumId
        return rec
    }

    /**
     * DAR-BE-420 (Coordinator 22:28): each owned connection the bundle carries that is in the bin here, which only a picked run
     * that still reads it can bring in. Its bin state never travels (TransferSpecs.BIN_FIELDS), so it arrives active: say so.
     */
    static List<String> binnedWarnings(def ec, String tenantId, Map bundle) {
        return ((bundle?.connections ?: []) as List<Map>).findAll { !it.granted }.findResults { Map rec ->
            List<String> parsed = parseRef(rec.ref)
            if (parsed == null) return null
            Map kindSpec = TransferSpecs.spec(parsed[0])
            if (kindSpec == null || !isEntityAvailable(ec, kindSpec.entityName as String)) return null
            def row = finder(ec, kindSpec.entityName as String).condition("companyUserGroupId", tenantId).condition(kindSpec.pkField as String, parsed[1])
                    .selectFields([kindSpec.pkField, ConnectionBin.ARCHIVED_FIELD]).useCache(false).one()
            return ConnectionBin.isBinned(row) ? "${rec.label ?: parsed[1]} is in the bin here; it will arrive active.".toString() : null
        } as List<String>
    }

    /** DAR-BE-420: whether a connection picked by ref is in the bin (any tenant's row: picking another tenant's fails later anyway). */
    private static boolean pickedBinned(def ec, String kind, String id) {
        Map kindSpec = TransferSpecs.spec(kind)
        if (kindSpec == null || !isEntityAvailable(ec, kindSpec.entityName as String)) return false
        return ConnectionBin.isBinned(finder(ec, kindSpec.entityName as String).condition(kindSpec.pkField as String, id)
                .selectFields([kindSpec.pkField, ConnectionBin.ARCHIVED_FIELD]).useCache(false).one())
    }

    /** An owned connection with its non-secret columns; a granted one by name only; null when the tenant has neither. */
    private static Map connectionRecord(def ec, String tenantId, String kind, String id, Closure<String> namer) {
        Map kindSpec = TransferSpecs.spec(kind)
        String entityName = kindSpec.entityName as String
        if (!isEntityAvailable(ec, entityName)) return null
        def owned = finder(ec, entityName).condition("companyUserGroupId", tenantId).condition(kindSpec.pkField as String, id)
                .selectFields(readableFields(ec, entityName)).useCache(false).list().find()
        if (owned != null) {
            Map rec = record(ec, kindSpec, owned, namer)
            return [ref: rec.ref, kind: kind, label: owned.description ?: id, description: owned.description, granted: false,
                    fields: rec.fields, refs: rec.refs, secretFields: secretFields(ec, entityName)]
        }
        if (!SharedConfigAccessSupport.isSharedWithTenant(ec, kindSpec.grantType as String, id, tenantId)) return null
        def shared = finder(ec, entityName).condition(kindSpec.pkField as String, id).selectFields([kindSpec.pkField, "description"])
                .useCache(false).one()
        if (shared == null) return null
        return [ref: namer(kind, id), kind: kind, label: shared.description ?: id, description: shared.description, granted: true]
    }

    private static Map connectionEntry(String kind, String id, String description, boolean granted) {
        return [ref: TransferSpecs.ref(kind, id), kind: kind, id: id, description: description, granted: granted]
    }

    private static List<Map> sortConnections(List<Map> connections) {
        return connections.unique { it.ref }.sort { a, b ->
            CONNECTION_KINDS.indexOf(a.kind) <=> CONNECTION_KINDS.indexOf(b.kind) ?:
                    (a.description ?: "") <=> (b.description ?: "") ?: a.ref <=> b.ref
        }
    }

    private static Map labelled(Map rec, Object label) {
        return [ref: rec.ref, label: text(label)] + rec
    }

    private static String codeOf(List audits, Object auditId) {
        return audits.find { it.auditId == auditId }?.auditCode
    }
}
