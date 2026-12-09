package darpan.migration

import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.ReconciliationMappingSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.automation.AutomationRuntimeSupport
import darpan.reconciliation.core.CompareIdExpressionSupport
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-421 Release A, MAPPING_TO_RULESET (Aditi 2026-12-09). Moves every automation still on a mapping onto a one-scope,
 * no-rule RuleSet, one per (tenant, mapping, file-1 system, file-2 system), built by the builder create#CsvRun uses
 * (reconciliation.ReconciliationCoreServices.create#OneScopeRuleSet). The automation keeps reconciliationMappingId, so
 * {@link #rollback} can put a tenant back. A mapping that fails the mapping run's own readiness check cannot run today: its
 * automation is paused, stays on the mapping and gets one alerts-room line (Q3). Mappings no automation uses are listed and
 * left for MAPPING_RETIRE_DROP (Q2). Every read and write names the automation's own tenant: the migration runs as no tenant.
 * Each automation moves in its own transaction. Idempotent: a moved automation is no longer on a mapping, a paused one is
 * listed and left alone, and the RuleSet a move built is found again by the marker in its description.
 */
class MappingToRuleSet {
    private static final Logger logger = LoggerFactory.getLogger(MappingToRuleSet)

    static final String WHY = "DAR-BE-421 MAPPING_TO_RULESET: a system migration over every tenant's mapping automations; each read names the automation's own tenant"
    static final String BUILDER = "reconciliation.ReconciliationCoreServices.create#OneScopeRuleSet"
    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String AUTOMATION_SOURCE = "darpan.reconciliation.ReconciliationAutomationSource"
    private static final String MAPPING = "darpan.mapping.ReconciliationMapping"
    private static final String MAPPING_MEMBER = "darpan.mapping.ReconciliationMappingMember"

    /**
     * One run for {@code tenantUserGroupId} alone; with none, a dry run plans every tenant and a live run takes the next tenant
     * with an automation to move or pause (Q5, Aditi 2026-12-09: one tenant a day), naming the rest; re-run it for each.
     * Answers [changed, messages, errors, plan].
     */
    static Map<String, Object> run(def ec, boolean dryRun, String tenantUserGroupId) {
        String onlyTenant = normalize(tenantUserGroupId)
        List<String> messages = []
        List<String> errors = []
        List<Map<String, Object>> plan = []
        int moved = 0

        def automationFind = TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
        if (onlyTenant) automationFind.condition("companyUserGroupId", onlyTenant)
        List<Map<String, Object>> items = automationFind.orderBy(["companyUserGroupId", "automationId"]).useCache(false).list()
                .findAll { isOnMapping(it) }.collect { assess(ec, it) }
        if (!dryRun && !onlyTenant) {
            // Q5: a tenant whose only automations are already paused has nothing left to change, so it is not the next one.
            List<String> waiting = items.findAll { !it.issues || it.active }.collect { it.tenant as String }.unique()
            if (!waiting) {
                messages << "No tenant has an automation left to move or pause.".toString()
                return [changed: 0, messages: messages, errors: errors, plan: plan]
            }
            onlyTenant = waiting[0]
            items = items.findAll { it.tenant == onlyTenant }
            messages << ("Tenant ${onlyTenant} this run (one tenant a day); " + (waiting.size() > 1 ?
                    "next: ${waiting.drop(1).join(', ')}. Re-run the migration for each." : "no tenant is left after it.")).toString()
        }

        Map<String, Set<String>> pairsByMapping = [:]
        items.findAll { !it.issues }.each { Map item ->
            pairsByMapping.computeIfAbsent("${item.tenant}|${item.mappingId}".toString(), { new LinkedHashSet<String>() })
                    .add("${item.file1}|${item.file2}".toString())
        }
        Map<String, Map> builtByKey = [:]
        items.each { Map<String, Object> item ->
            try {
                if (item.issues) {
                    plan << fail(ec, item, dryRun, messages)
                } else if (move(ec, item, dryRun, messages, builtByKey,
                        pairsByMapping["${item.tenant}|${item.mappingId}".toString()].size() > 1, plan)) {
                    moved++
                }
            } catch (Throwable t) {
                String error = "Could not move ${item.automationId} of tenant ${item.tenant}: ${t.message}".toString()
                errors << error
                logger.warn("MAPPING_TO_RULESET: {}", error, t)
            }
        }

        listUnusedMappings(ec, onlyTenant, messages, plan)
        listRecentMappingRuns(ec, onlyTenant, messages)
        if (!items) messages << "No automation is on a mapping${onlyTenant ? ' in tenant ' + onlyTenant : ''}.".toString()
        logger.info("MAPPING_TO_RULESET{}: {} automation(s) {}", dryRun ? " (dry run)" : "", moved, dryRun ? "would move" : "moved")
        return [changed: moved, messages: messages, errors: errors, plan: plan]
    }

    /** Operator only (§6 of the DAR-BE-421 design): puts one tenant's moved automations back on the mapping they kept. */
    static Map<String, Object> rollback(def ec, String tenantUserGroupId) {
        String tenant = normalize(tenantUserGroupId)
        if (!tenant) return [changed: 0, messages: [], errors: ["tenantUserGroupId is required: a rollback is one tenant at a time."]]
        List<String> messages = []
        int changed = 0
        // Only a move leaves a rule-set automation with a mapping id: save#Automation clears it on a rule-set save.
        TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                .condition([companyUserGroupId: tenant, savedRunType: "ruleset"])
                .condition("reconciliationMappingId", "is-not-null", null).useCache(false).list().each { def automation ->
            String mappingId = normalize(automation.reconciliationMappingId)
            AutomationRuntimeSupport.runInNewTransaction(ec, "MAPPING_TO_RULESET could not roll back ${automation.automationId}".toString()) { ->
                TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                        .condition([automationId: automation.automationId, companyUserGroupId: tenant])
                        .updateAll([savedRunType: "mapping", savedRunId: mappingId, ruleSetId: null, compareScopeId: null,
                                    lastUpdatedDate: ec.user.nowTimestamp])
            }
            changed++
            messages << "Put ${automation.automationId} of tenant ${tenant} back on mapping ${mappingId}.".toString()
        }
        if (!changed) messages << "No moved automation in tenant ${tenant}.".toString()
        return [changed: changed, messages: messages, errors: []]
    }

    /** On a mapping: saved run type mapping, or (an old row with no type) a mapping id and no rule set. */
    static boolean isOnMapping(def automation) {
        String type = normalize(automation.savedRunType)?.toLowerCase(Locale.ROOT)
        return type == "mapping" || (!type && !normalize(automation.ruleSetId) && normalize(automation.reconciliationMappingId))
    }

    /** What moving this automation means: its mapping, its pair, the two translated sides, or the reasons it cannot run. */
    private static Map<String, Object> assess(def ec, def automation) {
        String tenant = normalize(automation.companyUserGroupId)
        String automationId = normalize(automation.automationId)
        String mappingId = normalize(automation.reconciliationMappingId) ?: normalize(automation.savedRunId)
        Map<String, Object> item = [tenant: tenant, automationId: automationId, automationName: normalize(automation.automationName),
                                    active: automation.isActive != "N", createdByUserId: normalize(automation.createdByUserId),
                                    mappingId: mappingId, issues: [], conflicts: []]

        Map<String, Object> sources = TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION_SOURCE, WHY)
                .condition([automationId: automationId, companyUserGroupId: tenant]).useCache(false).list()
                .collectEntries { [(it.fileSide): it] }
        item.file1 = normalize(sources.FILE_1?.systemEnumId)
        item.file2 = normalize(sources.FILE_2?.systemEnumId)
        if (!item.file1 || !item.file2) item.issues << "It has no file-1 and file-2 system."

        // By its key alone, then its owner checked on the row: a tenant condition beside a full key can be dropped.
        def mapping = TenantScopedFinder.findOneOwnedByTenant(ec, MAPPING, "reconciliationMappingId", mappingId, tenant, WHY)
        if (mapping == null) {
            item.issues << "Mapping ${mappingId} is not one of tenant ${tenant}'s mappings.".toString()
            return item
        }
        item.mappingName = normalize(mapping.mappingName) ?: mappingId

        // Members have no tenant of their own: the mapping above, read with the tenant named, owns them.
        List members = TenantScopedFinder.findGlobalUnscoped(ec, MAPPING_MEMBER, WHY)
                .condition("reconciliationMappingId", mappingId).useCache(false).list()
        item.issues.addAll(ReconciliationMappingSupport.collectReadinessIssues(ec, members, tenant))
        Map<String, Object> memberBySystem = members.collectEntries { [(normalize(it.systemEnumId)): it] }
        [item.file1, item.file2].findAll { it && !memberBySystem[it] }.each { String system ->
            item.issues << "Mapping ${mappingId} does not include system ${system}.".toString()
        }
        if (item.issues) return item

        // The mapping run re-checks with the automation's own file type and schema; so does the move.
        List<Map<String, Object>> effective = [[item.file1, sources.FILE_1], [item.file2, sources.FILE_2]].collect { String system, def source ->
            def member = memberBySystem[system]
            [systemEnumId     : system,
             fileTypeEnumId   : normalize(source.fileTypeEnumId) ?: member.fileTypeEnumId,
             schemaFileName   : normalize(source.schemaFileName) ?: member.schemaFileName,
             idFieldExpression: member.idFieldExpression ?: member.systemFieldName] as Map<String, Object>
        }
        item.issues.addAll(ReconciliationMappingSupport.collectReadinessIssues(ec, effective, tenant))
        if (item.issues) return item
        [[1, item.file1, effective[0]], [2, item.file2, effective[1]]].each { int side, String system, Map sideConfig ->
            def member = memberBySystem[system]
            try {
                Map translated = translate(member, system, item.conflicts as List)
                String issue = translationIssue(member, translated, isCsv(ec, sideConfig.fileTypeEnumId as String))
                if (issue) item.issues << "Its ${system} id expression does not translate: ${issue}".toString()
                else item["side${side}".toString()] = translated
            } catch (IllegalArgumentException e) {
                item.issues << "Its ${system} id expression does not translate: ${e.message}".toString()
            }
        }
        return item
    }

    /**
     * Null when the rule-set run reads the side's id exactly as the mapping run did: both compile the same id spec (the
     * mapping run's expression and normalizer against the translated source's). The mapping run cannot parse what this
     * refuses either (a blank in a dotted JSON property, an unknown normalizer), so the automation is paused, never moved.
     */
    static String translationIssue(def member, Map<String, Object> translated, boolean csv) {
        Map parsed = CompareIdExpressionSupport.splitIdExpression((member.idFieldExpression ?: member.systemFieldName ?: "id") as String)
        String inline = CompareIdExpressionSupport.resolveIdNormalizer(parsed.normalizer as String)
        String own = CompareIdExpressionSupport.resolveIdNormalizer(member.idValueNormalizer as String)
        String base = (parsed.idExpr as String) ?: "id"
        String mappingExpression = (own ?: inline) ? "${base}|${own ?: inline}" : base
        String ruleSetExpression = translated.idValueNormalizer ? "${translated.primaryIdExpression}|${translated.idValueNormalizer}" :
                translated.primaryIdExpression as String
        Map mappingSpec = CompareIdExpressionSupport.parseIdSpec(mappingExpression, csv)
        Map ruleSetSpec = CompareIdExpressionSupport.parseIdSpec(ruleSetExpression, csv)
        return mappingSpec == ruleSetSpec ? null : "the mapping run reads ${mappingSpec}, the rule set would read ${ruleSetSpec}.".toString()
    }

    private static boolean isCsv(def ec, String fileTypeEnumId) {
        if (!fileTypeEnumId) return false
        def fileType = TenantScopedFinder.findGlobalUnscoped(ec, "moqui.basic.Enumeration", WHY).condition("enumId", fileTypeEnumId).useCache(true).one()
        return normalize(fileType?.enumCode)?.toUpperCase(Locale.ROOT) == "CSV"
    }

    /** One mapping member as a RuleSetCompareSource, the way reconcileFilesByMapping reads it (member normalizer wins). */
    static Map<String, Object> translate(def member, String system, List<String> conflicts) {
        Map parsed = CompareIdExpressionSupport.splitIdExpression((member.idFieldExpression ?: member.systemFieldName ?: "id") as String)
        String inline = CompareIdExpressionSupport.resolveIdNormalizer(parsed.normalizer as String)
        String own = CompareIdExpressionSupport.resolveIdNormalizer(member.idValueNormalizer as String)
        if (own && inline && own != inline) {
            conflicts << "On ${system} the member normalizer ${own} wins over the inline ${inline}, as in the mapping run.".toString()
        }
        return [systemEnumId       : system,
                fileTypeEnumId     : normalize(member.fileTypeEnumId),
                schemaFileName     : normalize(member.schemaFileName),
                primaryIdExpression: normalize(parsed.idExpr as String) ?: "id",
                idValueNormalizer  : own ?: inline] as Map<String, Object>
    }

    private static boolean move(def ec, Map<String, Object> item, boolean dryRun, List<String> messages, Map<String, Map> builtByKey,
            boolean manyPairs, List<Map<String, Object>> plan) {
        String pair = "${item.file1} to ${item.file2}"
        String key = "${item.tenant}|${item.mappingId}|${item.file1}|${item.file2}".toString()
        String marker = "Moved from mapping ${item.mappingId} (${pair}) by MAPPING_TO_RULESET (DAR-BE-421).".toString()
        String name = manyPairs ? "${item.mappingName} (${pair})".toString() : item.mappingName as String
        Map existing = builtByKey[key] ?: findBuilt(ec, item.tenant as String, marker)
        plan << [tenant: item.tenant, automationId: item.automationId, action: "move", reconciliationMappingId: item.mappingId,
                 file1SystemEnumId: item.file1, file2SystemEnumId: item.file2, active: item.active, ruleSetName: name,
                 ruleSetId: existing?.ruleSetId, conflicts: item.conflicts]
        String what = "${item.automationId} (${item.automationName}, ${item.active ? 'active' : 'paused'}) of tenant ${item.tenant} " +
                "from mapping ${item.mappingId} (${pair})"
        if (dryRun) {
            messages << "Would move ${what} onto ${existing ? 'rule set ' + existing.ruleSetId : 'a new rule set \'' + name + '\''}.".toString()
            ((List<String>) item.conflicts).each { messages << "  ${it}".toString() }
            return true
        }
        Map built = (Map) AutomationRuntimeSupport.runInNewTransaction(ec, "MAPPING_TO_RULESET could not move ${item.automationId}".toString()) { ->
            Map ruleSet = existing ?: ec.service.sync().name(BUILDER).parameters([
                    companyUserGroupId: item.tenant, createdByUserId: item.createdByUserId, ruleSetName: name, description: marker,
                    scopeDescription: "Compare scope for ${name}".toString(), file1Source: item.side1, file2Source: item.side2]).call()
            if (ec.message.hasError() || !ruleSet?.ruleSetId) throw new IllegalStateException(ec.message.errorsString ?: "no rule set was built")
            // The mapping id stays: the rollback needs it.
            TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                    .condition([automationId: item.automationId, companyUserGroupId: item.tenant])
                    .updateAll([savedRunType: "ruleset", savedRunId: ruleSet.ruleSetId, ruleSetId: ruleSet.ruleSetId,
                                compareScopeId: ruleSet.compareScopeId, reconciliationMappingId: item.mappingId, lastUpdatedDate: ec.user.nowTimestamp])
            return [ruleSetId: ruleSet.ruleSetId, compareScopeId: ruleSet.compareScopeId]
        }
        builtByKey[key] = built
        messages << "Moved ${what} onto rule set ${built.ruleSetId}${existing ? '' : ' (new)'}.".toString()
        ((List<String>) item.conflicts).each { messages << "  ${it}".toString() }
        return true
    }

    /** The RuleSet an earlier move (or a move before a rollback) built for this mapping and pair, with its one scope. */
    private static Map findBuilt(def ec, String tenant, String marker) {
        def ruleSet = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.rule.RuleSet", WHY)
                .condition([companyUserGroupId: tenant, description: marker]).orderBy("ruleSetId").useCache(false).list()[0]
        if (ruleSet == null) return null
        def scope = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.rule.RuleSetCompareScope", WHY)
                .condition([ruleSetId: ruleSet.ruleSetId, companyUserGroupId: tenant]).orderBy("compareScopeId").useCache(false).list()[0]
        return scope == null ? null : [ruleSetId: ruleSet.ruleSetId, compareScopeId: scope.compareScopeId]
    }

    /** Q3: an active automation whose mapping cannot run is paused with one alerts-room line; a paused one is only listed. */
    private static Map<String, Object> fail(def ec, Map<String, Object> item, boolean dryRun, List<String> messages) {
        String why = ((List) item.issues).join(" ")
        String what = "${item.automationId} (${item.automationName}) of tenant ${item.tenant}, on mapping ${item.mappingId}"
        Map<String, Object> entry = [tenant: item.tenant, automationId: item.automationId, action: item.active ? "pause" : "paused",
                                     reconciliationMappingId: item.mappingId, file1SystemEnumId: item.file1,
                                     file2SystemEnumId: item.file2, issues: item.issues]
        if (!item.active) {
            messages << "Left paused ${what}: it cannot run. ${why}".toString()
        } else if (dryRun) {
            messages << "Would pause ${what}: it cannot run. ${why}".toString()
        } else {
            AutomationRuntimeSupport.runInNewTransaction(ec, "MAPPING_TO_RULESET could not pause ${item.automationId}".toString()) { ->
                TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                        .condition([automationId: item.automationId, companyUserGroupId: item.tenant])
                        .updateAll([isActive: "N", lastUpdatedDate: ec.user.nowTimestamp])
            }
            messages << "Paused ${what}: it cannot run. ${why}".toString()
            ErrorChatSupport.postAlertText(ec, ("MAPPING_TO_RULESET paused automation ${item.automationId} (${item.automationName}) of tenant " +
                    "${item.tenant}: its mapping ${item.mappingId} cannot run. ${why} It stays on its mapping until someone fixes it.").toString())
        }
        return entry
    }

    /** Q2: mappings no automation names are not moved; MAPPING_RETIRE_DROP drops them. */
    private static void listUnusedMappings(def ec, String onlyTenant, List<String> messages, List<Map<String, Object>> plan) {
        def mappingFind = TenantScopedFinder.findGlobalUnscoped(ec, MAPPING, WHY)
        if (onlyTenant) mappingFind.condition("companyUserGroupId", onlyTenant)
        List mappings = mappingFind.orderBy(["companyUserGroupId", "reconciliationMappingId"]).useCache(false).list()
        if (!mappings) return
        def automationFind = TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
        if (onlyTenant) automationFind.condition("companyUserGroupId", onlyTenant)
        Set<String> used = [] as Set<String>
        automationFind.useCache(false).list().each { def automation ->
            String tenant = normalize(automation.companyUserGroupId)
            if (normalize(automation.reconciliationMappingId)) used << "${tenant}|${normalize(automation.reconciliationMappingId)}".toString()
            if (normalize(automation.savedRunType)?.toLowerCase(Locale.ROOT) == "mapping") used << "${tenant}|${normalize(automation.savedRunId)}".toString()
        }
        mappings.findAll { !used.contains("${it.companyUserGroupId}|${it.reconciliationMappingId}".toString()) }.each { def mapping ->
            plan << [tenant: mapping.companyUserGroupId, action: "unused", reconciliationMappingId: mapping.reconciliationMappingId,
                     mappingName: mapping.mappingName]
            messages << "Unused mapping ${mapping.reconciliationMappingId} (${mapping.mappingName}) of tenant ${mapping.companyUserGroupId}: not moved; MAPPING_RETIRE_DROP drops it.".toString()
        }
    }

    private static void listRecentMappingRuns(def ec, String onlyTenant, List<String> messages) {
        Timestamp since = new Timestamp(ec.user.nowTimestamp.time - 30L * 24 * 60 * 60 * 1000)
        def runFind = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.reconciliation.ReconciliationRunResult", WHY)
                .condition("savedRunType", "mapping").condition("createdDate", ">=", since)
        if (onlyTenant) runFind.condition("companyUserGroupId", onlyTenant)
        runFind.selectField("companyUserGroupId").useCache(false).list().countBy { it.companyUserGroupId }.sort().each { tenant, count ->
            messages << "Tenant ${tenant}: ${count} mapping run(s) in the last 30 days.".toString()
        }
    }
}
