package reconciliation.rule

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.kie.api.KieBase

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNotSame
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertSame
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-414a. A rule set's compiled KieBase kept in ec.cache (RuleSetKieBases), through the real Drools path with real
 * generated rules; stub execution context, no Moqui. The EECAs that forget it on a write are proved in
 * RuleEngineServiceSmokeTests.
 */
class RuleSetKieBaseTests {

    private static final String TENANT = "KREWE"
    private static final String RS = "RS_KIEBASE"

    @AfterEach
    void reset() {
        RuleEngineSupport.resetForTests()
    }

    private static Map rule(String ruleId, int sequenceNum, String file1Path, String file2Path) {
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"' + file1Path + '","file2FieldPath":"' + file2Path + '","operator":"="}'
        return [ruleId: ruleId, ruleSetId: RS, sequenceNum: sequenceNum, enabled: "Y",
                ruleLogic: FieldComparisonRuleLogicGenerator.generate(expression, 'id', 'id', ruleId, "WARN", 0)]
    }

    private static List<Map> rules() { [rule("SKU_RULE", 10, "sku", "sku"), rule("NAME_RULE", 20, "name", "name")] }

    private static Expando ecFor(String tenant, List<Map> rules, Expando cache = RuleEngineSupportTestEc.cacheFacade()) {
        return RuleEngineSupportTestEc.ec(tenant, [ruleSetId: RS, companyUserGroupId: TENANT, ruleSetName: RS], rules, cache)
    }

    private static List<Map> pairs() {
        return (1..9).collect { int i ->
            [compareScopeId: "S", primaryId: "K${i}",
             file1: [id: "K${i}", sku: "SKU${i}", name: "N${i}"],
             file2: [id: "K${i}", sku: (i % 3 == 0 ? "OTHER" : "SKU${i}"), name: (i % 2 == 0 ? "M${i}" : "N${i}")]]
        }
    }

    private static List<String> verdict(Map out) {
        assertNull(out.error, "unexpected error: ${out.error}")
        return (out.diffResults as List<Map>).collect { "${it.primaryId}:${it.ruleId}:${it.file1Value}:${it.file2Value}".toString() }
    }

    private static KieBase kept(def ec) { RuleSetKieBases.cached(ec, RS)?.kieBase as KieBase }

    /** Determinism: a miss, a hit and a rebuild after a forget give the same diffs, and each diff's ruleId is a DRL rule name. */
    @Test
    void theSameRulesGiveTheSameDiffsOnAMissAHitAndAfterAForget() {
        Expando ec = ecFor(TENANT, rules())
        assertNull(kept(ec))

        List<String> onMiss = verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs()))
        KieBase built = kept(ec)
        assertNotNull(built, "a miss keeps its build")

        List<String> onHit = verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs()))
        assertSame(built, kept(ec), "a hit reuses the kept KieBase")

        assertTrue(RuleEngineSupport.invalidateRuleSetCache(ec, RS))
        assertNull(kept(ec), "a forget drops the kept KieBase")
        List<String> afterForget = verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs()))
        assertNotSame(built, kept(ec), "after a forget the rule set is built again")

        assertEquals(onMiss, onHit)
        assertEquals(onMiss, afterForget)
        assertEquals(7, onMiss.size(), "3 sku and 4 name mismatches (K6 has both): ${onMiss}")
        Set<String> drlRuleNames = RuleDiffSupport.drlRuleNames((String) RuleEngineSupport.compileRuleSet(ec, RS, true, false).drlText) as Set
        assertEquals(["NAME_RULE", "SKU_RULE"] as Set, drlRuleNames)
        assertTrue(onMiss.every { String d -> drlRuleNames.contains(d.split(":")[1]) }, "a diff's ruleId is the DRL rule name: ${onMiss}")
    }

    /** A hit serves the kept build without reading rules, so an edit reaches a run only through a forget (the EECAs). */
    @Test
    void anEditIsFiredOnlyOnceTheRuleSetIsForgotten() {
        List<Map> rows = rules()
        Expando ec = ecFor(TENANT, rows)
        List<String> before = verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs()))

        rows.removeIf { it.ruleId == "NAME_RULE" }
        assertEquals(before, verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs())), "a hit, so the old rules")

        RuleEngineSupport.invalidateRuleSetCache(ec, RS)
        List<String> after = verdict(RuleEngineSupport.executeMatchedPairFacts(ec, RS, pairs()))
        assertTrue(after.every { it.contains(":SKU_RULE:") } && after.size() == 3, "only the sku rule is left: ${after}")
    }

    /** A build that a forget overtook may have read rows that are now stale: it is not kept, nor served if it was. */
    @Test
    void aBuildThatAForgetOvertookIsNeverServed() {
        Expando ec = ecFor(TENANT, rules())
        List<Long> started = RuleSetKieBases.generationOf(RS)
        RuleSetKieBases.forgetNowAndAtTransactionEnd(ec, RS)
        RuleSetKieBases.keep(ec, RS, started, [kieBase: "stale"])
        assertNull(RuleSetKieBases.cached(ec, RS), "an overtaken build is not kept")

        ec.cache.getCache(RuleSetKieBases.CACHE_NAME).put(RS, [kieBase: "stale", generation: started])
        assertNull(RuleSetKieBases.cached(ec, RS), "an entry from an older generation reads as a miss")
    }

    /**
     * Until the writing transaction ends, another caller can build from the old committed rows and keep that build: the
     * forget at transaction end drops it. One synchronization per transaction gathers every rule set.
     */
    @Test
    void theForgetAtTransactionEndDropsABuildMadeFromRowsBeforeTheCommit() {
        Map<String, Object> synchronizations = [:]
        Expando ec = ecFor(TENANT, rules())
        ec.transaction = new Expando(getStatus: { -> jakarta.transaction.Status.STATUS_ACTIVE },
                getActiveSynchronization: { String name -> synchronizations.get(name) },
                putAndEnlistActiveSynchronization: { String name, Object sync -> synchronizations.put(name, sync) })

        RuleSetKieBases.forgetNowAndAtTransactionEnd(ec, RS)
        RuleSetKieBases.forgetNowAndAtTransactionEnd(ec, "RS_OTHER")
        assertEquals(1, synchronizations.size(), "one synchronization per transaction")

        RuleSetKieBases.keep(ec, RS, RuleSetKieBases.generationOf(RS), [kieBase: "built from the old committed rows"])
        assertNotNull(RuleSetKieBases.cached(ec, RS))
        ((jakarta.transaction.Synchronization) synchronizations.values().first()).afterCompletion(jakarta.transaction.Status.STATUS_COMMITTED)
        assertNull(RuleSetKieBases.cached(ec, RS), "the commit forgets the rule set again")
    }

    @Test
    void forgettingEveryRuleSetAndResetForTestsBothTurnKeptBuildsIntoMisses() {
        Expando ec = ecFor(TENANT, rules())
        RuleEngineSupport.compileRuleSet(ec, RS, true, false)
        assertNotNull(kept(ec))
        RuleEngineSupport.invalidateRuleSetCache(ec, null)
        assertNull(kept(ec))

        RuleEngineSupport.compileRuleSet(ec, RS, true, false)
        assertNotNull(kept(ec))
        RuleEngineSupport.resetForTests()
        assertNull(kept(ec), "resetForTests moves the generation on, so the kept entry is stale without touching the cache")
    }

    /** The cache is keyed by the global ruleSetId: a hit must still pass the tenant gate. */
    @Test
    void aKeptBuildIsNeverServedToAnotherTenant() {
        Expando shared = RuleEngineSupportTestEc.cacheFacade()
        assertNull(RuleEngineSupport.executeMatchedPairFacts(ecFor(TENANT, rules(), shared), RS, pairs()).error)
        Map foreign = RuleEngineSupport.executeMatchedPairFacts(ecFor("ACME", rules(), shared), RS, pairs())
        assertTrue((foreign.error as String)?.contains("not found or access denied"), "another tenant is refused on a hit: ${foreign}")
    }

    private static String drl(String pkg, String rule) {
        return "package ${pkg}\nrule \"${rule}\"\nwhen\n    \$m : java.util.Map()\nthen\nend\n"
    }

    private static Set<String> rulesOf(KieBase kieBase) {
        return kieBase.getKiePackages().collectMany { it.getRules()*.getName() } as Set<String>
    }

    /** DAR-BE-289: rule sets compiling at once each get their own rules (the builds share no release id or repository). */
    @Test
    void ruleSetsBuiltAtOnceEachHoldTheirOwnRules() {
        ExecutorService pool = Executors.newFixedThreadPool(4)
        try {
            List<Callable<Set<String>>> builds = (1..16).collect { int i ->
                String pkg = "reconciliation.rules.test.rs_${i % 2 ? 'totals' : 'payments'}"
                String name = i % 2 ? "TOTALS_RULE" : "PAYMENTS_RULE"
                ({ -> rulesOf(RuleEngineSupport.buildKieBase("RS_TEST_${i}", pkg, drl(pkg, name))) } as Callable<Set<String>>)
            }
            List<Set<String>> built = pool.invokeAll(builds)*.get()
            built.eachWithIndex { Set<String> names, int idx ->
                assertEquals([(idx + 1) % 2 ? "TOTALS_RULE" : "PAYMENTS_RULE"] as Set, names, "build ${idx + 1}")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    void aRuleSetThatFailsToBuildIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException) {
            RuleEngineSupport.buildKieBase("RS_TEST_BROKEN", "darpan.test.engine",
                    "package darpan.test.engine\nrule \"broken\"\nwhen\n    \$m : NoSuchType(\nthen\nend\n")
        }
        assertTrue(e.message.startsWith("Drools build errors for RS_TEST_BROKEN: "), e.message)
    }
}
