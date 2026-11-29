package reconciliation.rule

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RuleEngineServiceSmokeTests {
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "rule-engine-service-smoke")
        ReconciliationSmokeTestSupport.seedBaseCompareRuleSet(ec)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        ec.message.clearErrors()
    }

    @Test
    void xmlBackedRuleSaveCreatesUpdatesAndCompilesRule() {
        Map<String, Object> created = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.save#Rule")
                .parameters([
                        ruleSetId     : "DARPAN_TEST_COMPARE_RS",
                        ruleText      : "status is Pending",
                        severity      : "WARN",
                        validateOnSave: true
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError())
        assertEquals("DARPAN_TEST_COMPARE_RS", created.ruleSetId)
        assertEquals(10L, ((Number) created.sequenceNum).longValue())
        // save#Rule always returns warnings as a List (set to compile#RuleSet's warnings when validateOnSave
        // compiles); an empty List is the compiled-clean marker, a missing key is not.
        assertTrue(created.warnings instanceof List, "save#Rule returned no warnings List: ${created}")
        assertTrue(((List) created.warnings).isEmpty(), "compile warnings: ${created.warnings}")

        String ruleId = created.ruleId as String
        assertNotNull(ruleId)

        Object ruleRow = ec.entity.find("darpan.rule.Rule")
                .condition("ruleId", ruleId)
                .disableAuthz()
                .useCache(false)
                .one()
        assertEquals("Y", ruleRow.enabled)
        assertEquals("status is Pending", ruleRow.ruleText)

        Map<String, Object> updated = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.save#Rule")
                .parameters([
                        ruleSetId: "DARPAN_TEST_COMPARE_RS",
                        ruleId   : ruleId,
                        ruleText : "status is Shipped",
                        enabled  : false
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError())
        assertEquals(ruleId, updated.ruleId)
        assertEquals(10L, ((Number) updated.sequenceNum).longValue())

        ruleRow = ec.entity.find("darpan.rule.Rule")
                .condition("ruleId", ruleId)
                .disableAuthz()
                .useCache(false)
                .one()
        assertEquals("N", ruleRow.enabled)
        assertEquals("status is Shipped", ruleRow.ruleText)
    }

    /**
     * DAR-BE-135: a rule id from another rule set (another tenant's, say) answers exactly as a missing
     * one does. Before, the refusal named the other rule set, and a rule set id carried its run's name.
     */
    @Test
    void aRuleIdFromAnotherRuleSetAnswersAsMissingAndNamesNothing() {
        ec.entity.makeValue("darpan.rule.RuleSet").setAll([ruleSetId: "RS_OTHER_TENANT_SECRET_RUN",
                ruleSetName: "Other tenant secret run"]).createOrUpdate()
        ec.entity.makeValue("darpan.rule.Rule").setAll([ruleId: "OTHER_TENANT_RULE", ruleSetId: "RS_OTHER_TENANT_SECRET_RUN",
                sequenceNum: 10, ruleText: "status is Pending", enabled: "Y"]).createOrUpdate()

        Map<String, Object> params = [ruleSetId: "DARPAN_TEST_COMPARE_RS", ruleText: "status is Shipped"]
        ec.service.sync().name("reconciliation.ReconciliationRuleEngineServices.save#Rule")
                .parameters(params + [ruleId: "OTHER_TENANT_RULE"]).disableAuthz().call()
        List<String> foreignErrors = new ArrayList<String>(ec.message.errors)
        ec.message.clearErrors()
        ec.service.sync().name("reconciliation.ReconciliationRuleEngineServices.save#Rule")
                .parameters(params + [ruleId: "NO_SUCH_RULE"]).disableAuthz().call()
        List<String> missingErrors = new ArrayList<String>(ec.message.errors)

        assertEquals(["Rule OTHER_TENANT_RULE was not found."], foreignErrors)
        assertEquals(["Rule NO_SUCH_RULE was not found."], missingErrors)
        assertEquals(null, ec.entity.find("darpan.rule.Rule").condition("ruleId", "NO_SUCH_RULE")
                .disableAuthz().useCache(false).one(), "a caller-named rule id must never create a rule")
        assertEquals("RS_OTHER_TENANT_SECRET_RUN", ec.entity.find("darpan.rule.Rule").condition("ruleId", "OTHER_TENANT_RULE")
                .disableAuthz().useCache(false).one().ruleSetId)
    }

    /**
     * DAR-BE-414a: the EECAs in entity/RuleSetKieBase.eecas.xml forget a rule set's compiled KieBase on any write to it or
     * its rules: plain entity writes here, so no service's own invalidation call helps. The delete names only the key.
     */
    @Test
    void anyWriteToARuleSetOrItsRulesForgetsItsCompiledKieBase() {
        String rs = "DARPAN_TEST_KIEBASE_RS"
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("darpan.rule.RuleSet").setAll([ruleSetId: rs, ruleSetName: rs, companyUserGroupId: "KREWE"]).create()
            ["KB_SKU": "sku", "KB_NAME": "name"].eachWithIndex { String ruleId, String field, int i ->
                String expression = groovy.json.JsonOutput.toJson([type: FieldComparisonRuleLogicGenerator.FIELD_COMPARISON_TYPE,
                                                                   file1FieldPath: field, file2FieldPath: field, operator: "="])
                ec.entity.makeValue("darpan.rule.Rule").setAll([ruleId: ruleId, ruleSetId: rs, companyUserGroupId: "KREWE",
                        sequenceNum: 10 * (i + 1), ruleType: FieldComparisonRuleLogicGenerator.FIELD_COMPARISON_TYPE, expression: expression,
                        ruleLogic: FieldComparisonRuleLogicGenerator.generate(expression, "", "", ruleId, "WARN", 0), enabled: "Y"]).create()
            }
            Closure<Boolean> kept = { -> RuleSetKieBases.cached(ec, rs) != null }
            Closure compile = { ->
                Map out = ec.service.sync().name("reconciliation.ReconciliationRuleEngineServices.compile#RuleSet")
                        .parameters([ruleSetId: rs]).disableAuthz().call()
                assertNull(out.error, "compile failed: ${out.error}")
                assertTrue(kept(), "a compile keeps its KieBase")
            }

            compile()
            ec.entity.find("darpan.rule.Rule").condition("ruleId", "KB_SKU").useCache(false).one().set("severity", "ERROR").update()
            assertFalse(kept(), "a rule update forgets the rule set")

            compile()
            ec.entity.makeValue("darpan.rule.Rule").set("ruleId", "KB_SKU").delete()
            assertFalse(kept(), "a rule delete (by key alone) forgets the rule set")

            compile()
            assertEquals(1, ((Number) ec.service.sync().name("reconciliation.ReconciliationRuleEngineServices.compile#RuleSet")
                    .parameters([ruleSetId: rs, useCache: true, forceRebuild: false]).disableAuthz().call().ruleCount).intValue(),
                    "the rebuilt rule set holds the one rule left")
            ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", rs).useCache(false).one().set("ruleSetName", "renamed").update()
            assertFalse(kept(), "a rule set update forgets it")
        } finally {
            ec.entity.find("darpan.rule.Rule").condition("ruleSetId", rs).deleteAll()
            ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", rs).deleteAll()
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
