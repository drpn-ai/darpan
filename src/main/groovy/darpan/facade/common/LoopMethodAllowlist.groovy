package darpan.facade.common

/**
 * DAR-OPS-034: the only methods a LOOP-scope CLI key (a self-starting loop) may call, checked by RpcMethodFence on top of
 * CliMethodAllowlist. The loop user is an editor, so its role alone would reach every tenant edit; this list holds it to
 * reading findings and runs, the read-only system queries, and the categorization path (propose, plan, apply, revert, reject,
 * recheck). apply#AuditChange adds LoopApplyPolicy for a LOOP session. Spec: 2026-12-07-agent-loops-design.md sections 6 and 10.
 */
class LoopMethodAllowlist {
    static final Set<String> ALLOWED = ([
            // who am I, which tenants (darpan whoami, tenants)
            "facade.AuthFacadeServices.get#SessionInfo",
            // audits and findings (audits, report, audit settings/progress/extracts, findings show/by-order, audit read report)
            "facade.AuditFacadeServices.get#Audits",
            "facade.AuditFacadeServices.get#AuditReport",
            "facade.AuditFacadeServices.get#AuditSettings",
            "facade.AuditFacadeServices.get#AuditProgress",
            "facade.AuditFacadeServices.get#AuditCheckExtracts",
            "facade.AuditFacadeServices.get#AuditFinding",
            "facade.AuditFacadeServices.get#AuditFindingsByOrder",
            "facade.AuditFacadeServices.get#AuditReadReport",
            "facade.AgentReadFacadeServices.find#AuditFindingLookalikes",
            // findings recheck: re-checks by key, sends no run update (auditVerifyKeys)
            "facade.AuditFacadeServices.verify#AuditFinding",
            "facade.AuditFacadeServices.verify#AuditFindings",
            // lookup: what Darpan already holds, no live call
            "facade.LookupFacadeServices.lookup#Order",
            "facade.IdIndexFacadeServices.get#IdIndexStatus",
            // runs and results (runs, result)
            "facade.ReconciliationFacadeServices.list#SavedRuns",
            "facade.ReconciliationFacadeServices.get#ReconciliationRunStatus",
            "facade.ReconciliationFacadeServices.list#GeneratedOutputs",
            "facade.ReconciliationFacadeServices.get#GeneratedOutput",
            "facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences",
            // systems, describe, query run: read-only queries (SELECT / GraphQL query, enforced by those services)
            "facade.SourceEndpointFacadeServices.list#SourceConfigEndpoints",
            "facade.NetSuiteQueryFacadeServices.list#NsAgentConnections",
            "facade.NetSuiteQueryFacadeServices.get#NsSuiteQlQueryOptions",
            "facade.NetSuiteQueryFacadeServices.list#NsSuiteQlSourceQueries",
            "facade.NetSuiteQueryFacadeServices.run#NsSuiteQlAgentQuery",
            "facade.HotWaxOmsFacadeServices.list#HotWaxOmsRestSourceConfigs",
            "facade.HotWaxOmsFacadeServices.get#OmsGraphqlSchema",
            "facade.HotWaxOmsFacadeServices.run#OmsGraphqlAgentQuery",
            "facade.ShopifyFacadeServices.list#ShopifyAuthConfigs",
            "facade.ShopifyFacadeServices.get#ShopifyGraphqlSchema",
            "facade.ShopifyFacadeServices.run#ShopifyGraphqlAgentQuery",
            // causes (conclusions show, conclusions code)
            "facade.RunConclusionFacadeServices.get#RunConclusions",
            "facade.RunConclusionFacadeServices.create#RunConclusionCode",
            // change proposals (cause add/expect, change list/show/plan/apply/revert/reject)
            "facade.AgentChangeFacadeServices.propose#AuditChange",
            "facade.AgentChangeFacadeServices.list#AuditChangeProposals",
            "facade.AgentChangeFacadeServices.get#AuditChangeProposal",
            "facade.AgentChangeFacadeServices.plan#AuditChange",
            "facade.AgentChangeFacadeServices.apply#AuditChange",
            "facade.AgentChangeFacadeServices.revert#AuditChange",
            "facade.AgentChangeFacadeServices.reject#AuditChange",
            // sign out
            "facade.CliAuthFacadeServices.logout#CliSession",
    ] as Set<String>).asImmutable()
}
