package darpan.audit

import org.moqui.context.ExecutionContext

/**
 * DAR-BE-401. Test-only: the ledger's one writer is record#CheckOutcome. Older tests describe a morning as its run, its
 * findings and its close; these turn each of those into the outcome that writes it, so their invariants keep testing the
 * ledger that runs:
 *  - run(...): a run and its reads, nothing judged (as record#CheckRun was called);
 *  - findings(...): findings, without a run, under a ran status; nothing closes (as record#CheckFindings was);
 *  - close(...): a run-less close over examinedRecordKeys, every statement of the check judged except unjudgedStatementIds,
 *    the reported findings absent under their own statement (as close#ResolvedFindings was). With no reportedFindingIds, a
 *    finding seen on reportDate or later counts as reported.
 * Each answers a call whose call() (and disableAuthz()) read like the service call it replaces.
 */
class AuditLedgerTestCalls {

    static final String OUTCOME = "audit.AuditLedgerServices.record#CheckOutcome"

    static class Pending {
        final ExecutionContext ec
        final Map params
        Pending(ExecutionContext ec, Map params) { this.ec = ec; this.params = params }
        Pending disableAuthz() { return this }
        Map call() { return ec.service.sync().name(OUTCOME).parameters(params).disableAuthz().call() }
    }

    /** The older test's call by service name: the outcome for a ledger name, else null. */
    static Pending legacy(ExecutionContext ec, String name, Map old) {
        if (name.endsWith("record#CheckRun")) return run(ec, old)
        if (name.endsWith("record#CheckFindings")) return findings(ec, old)
        if (name.endsWith("close#ResolvedFindings")) return close(ec, old)
        return null
    }

    static Pending run(ExecutionContext ec, Map old) {
        Map params = pick(old, ["companyUserGroupId", "checkId", "reportDate", "period", "sourceReads", "notRunReason"])
        params.run = pick(old, ["windowFromDate", "windowThruDate", "runStamp", "automationExecutionId"])
        if (old.runStamp != null) params.checkStamp = old.runStamp
        return new Pending(ec, params)
    }

    static Pending findings(ExecutionContext ec, Map old) {
        Map params = pick(old, ["companyUserGroupId", "checkId", "reportDate", "period", "checkStamp"])
        params.checkStatusEnumId = "AUDCS_RAN"
        Map<String, List<Map>> byCode = [:]
        ((List<Map>) (old.findings ?: [])).each { Map f -> byCode.computeIfAbsent(f.statementCode as String) { [] } << f }
        params.verdicts = [statements: byCode.collect { String code, List<Map> broken -> [statementCode: code, broken: broken] }]
        // The outside-rules group lives on the morning's run, so it is recorded again with them, from what it kept.
        def morning = old.outsideRules != null ? ec.entity.find("darpan.audit.AuditCheckRun").condition("companyUserGroupId", old.companyUserGroupId)
                .condition("checkId", old.checkId).condition("reportDate", old.reportDate).disableAuthz().one() : null
        if (morning != null) {
            params.remove("checkStatusEnumId")
            params.outsideRules = old.outsideRules
            params.run = [windowFromDate: morning.windowFromDate, windowThruDate: morning.windowThruDate, runStamp: morning.runStamp,
                          automationExecutionId: morning.automationExecutionId]
            params.sourceReads = ec.entity.find("darpan.audit.AuditSourceRead").condition("checkRunId", morning.checkRunId)
                    .orderBy("readSeqId").disableAuthz().list().collect { [systemEnumId: it.endpointEnumId ?: it.systemEnumId,
                    statusEnumId: it.statusEnumId, recordCount: it.recordCount, readStamp: it.readStamp, reason: it.reason] }
        }
        return new Pending(ec, params)
    }

    static Pending close(ExecutionContext ec, Map old) {
        Map params = pick(old, ["companyUserGroupId", "checkId", "reportDate", "period", "checkStamp", "checkStatusEnumId"])
        String tenant = old.companyUserGroupId as String
        List links = ec.entity.find("darpan.audit.AuditStatementCheck").condition("companyUserGroupId", tenant)
                .condition("checkId", old.checkId).disableAuthz().list()
        Map<String, String> codeById = ec.entity.find("darpan.audit.AuditStatement").condition("companyUserGroupId", tenant)
                .condition("statementId", org.moqui.entity.EntityCondition.IN, links*.statementId ?: ["_NONE_"]).disableAuthz().list()
                .collectEntries { [(it.statementId as String): it.statementCode as String] }
        Set<String> unjudged = ((old.unjudgedStatementIds ?: []) as List).collect { it as String } as Set<String>
        def reported = ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenant).condition("checkId", old.checkId)
        if (old.reportedFindingIds != null) {
            reported.condition("findingId", org.moqui.entity.EntityCondition.IN, ((List) old.reportedFindingIds) ?: ["_NONE_"])
        } else {
            reported.condition("stateEnumId", "AUDFS_OPEN").condition("lastSeenDate", org.moqui.entity.EntityCondition.GREATER_THAN_EQUAL_TO, old.reportDate)
        }
        Map<String, List<String>> reportedKeys = reported.disableAuthz().list()
                .groupBy { it.statementId as String }.collectEntries { k, v -> [(k): v*.recordKey.collect { it as String }] }
        Map explanations = (Map) (old.explanations ?: [:])
        params.verdicts = [scope     : ((old.examinedRecordKeys ?: []) as List).collect { it as String },
                           statements: codeById.findAll { !unjudged.contains(it.key) }.collect { String statementId, String code ->
                               [statementCode: code, absentKeys: reportedKeys.get(statementId) ?: [], cleanReasons: explanations]
                           }]
        return new Pending(ec, params)
    }

    private static Map pick(Map from, List<String> keys) {
        Map out = [:]
        keys.each { if (from.containsKey(it) && from.get(it) != null) out.put(it, from.get(it)) }
        return out
    }
}
