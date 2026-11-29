package reconciliation.rule

import darpan.common.DarpanEntityConstants
import darpan.reconciliation.support.FakeEntityFacade
import darpan.reconciliation.support.FakeTenantEc

import java.util.concurrent.ConcurrentHashMap

/**
 * A stub ExecutionContext for RuleEngineSupport without Moqui: a signed-in user whose active tenant is {@code tenant},
 * over the shared {@link FakeEntityFacade} (finders answer as Moqui's do), with its own ec.cache (DAR-BE-414a: the
 * compiled rule sets live there). Shared by the tenant-denial, invariant and KieBase cache tests.
 */
class RuleEngineSupportTestEc {

    /**
     * An ec whose user is active in {@code tenant}; {@code ruleSet} is the one RuleSet row (null: none), {@code rules} the
     * Rule rows (kept by reference, so a test can edit them), {@code cache} its ec.cache (pass one to share it).
     */
    static Expando ec(String tenant, Map ruleSet, List<Map> rules = [], Expando cache = cacheFacade()) {
        FakeEntityFacade entity = new FakeEntityFacade()
                .table(DarpanEntityConstants.RULE_SET, ["ruleSetId"], ruleSet ? [ruleSet] : [])
                .table("darpan.rule.Rule", ["ruleId"], rules)
        Expando ec = FakeTenantEc.ec("EX_USER", tenant, entity)
        ec.cache = cache
        return ec
    }

    /** ec.cache: one map per cache name, used as RuleSetKieBases uses a javax.cache.Cache (get, put, remove, clear). */
    static Expando cacheFacade() {
        Map<String, Map> caches = new ConcurrentHashMap<>()
        return new Expando(getCache: { String name -> caches.computeIfAbsent(name) { new ConcurrentHashMap() } })
    }
}
