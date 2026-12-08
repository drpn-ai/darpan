package darpan.reconciliation.conclusion

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue
import darpan.reconciliation.support.SharedMoqui

/**
 * DAR-UI-064 — a run's conclusion tree through the facade, in the ACTIVE tenant (KREWE): saved as a tree, read back in
 * order; a refused tree writes nothing; another tenant's run is not found.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation)
class RunConclusionAuthoringSmokeTests {

    private static final String FACADE = "facade.RunConclusionFacadeServices"
    private static final String MINE = "KREWE"
    private static final String OTHER = "TCON_OTHER"
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-conclusion-authoring")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Conclusion"])
            [["CONC_TCON_OPEN", "RMA still open"], ["CONC_TCON_PENDING", "Pending receipt"], ["CONC_TCON_DEEP", "Deep"]].each {
                insert("moqui.basic.Enumeration", [enumId: it[0], enumTypeId: "DarpanConclusion", enumCode: it[0], description: it[1]])
            }
            insert("moqui.basic.EnumerationType", [enumTypeId: "TconOther", description: "Not a conclusion"])
            insert("moqui.basic.Enumeration", [enumId: "TCON_NOT_A_CONCLUSION", enumTypeId: "TconOther", enumCode: "X"])
            insert("moqui.basic.Enumeration", [enumId: "CONC_TCON_THEIRS", enumTypeId: "DarpanConclusion", enumCode: "CONC_TCON_THEIRS",
                    description: "Their private label"])
            insert("darpan.rule.TenantConclusion", [enumId: "CONC_TCON_THEIRS", companyUserGroupId: OTHER])
            run("TCON_RS", MINE, "COMPARE")
            run("TCON_RS_EVAL", MINE, "EVALUATE")
            run("TCON_RS_OTHER", OTHER, "COMPARE")
            run("TCON_RS_NOMODE", MINE, null)
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    @Test
    @Order(1)
    void savesATreeAndReadsItBackInOrder() {
        Map out = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [
                [key: "a", conclusion: "CONC_TCON_OPEN", bucket: "RULE", fix: "Close RMA {rma} in NetSuite.", conditions: [
                        [subject: "FILE_1", field: "statusId", operator: "IN", values: ["RETURN_CANCELLED"], checkLabel: "Cancelled in HotWax"],
                        [subject: "FILE_2", presence: "KEPT", checkLabel: "An open RMA"],
                        [subject: "FILE_1", field: "refundAmount", operator: "gt", values: ["5"], checkLabel: "More than \$5"]]],
                [key: "b", parent: "a", conclusion: "CONC_TCON_PENDING", conditions: [
                        [subject: "FILE_2", field: "status", operator: "IN", values: ["Return Authorization : Pending Receipt"],
                         checkLabel: "Pending receipt"]]]]])
        assertFalse(out.hadError as boolean, out.errorText as String)
        List nodes = (List) ((Map) out.savedConclusions).conclusions
        assertEquals(["10", "20"], nodes*.key)
        assertEquals([null, "10"], nodes*.parent)
        assertEquals("RMA still open", nodes[0].label)
        assertEquals([["RETURN_CANCELLED"], [], ["5"]], nodes[0].conditions*.values)
        assertEquals("GT", nodes[0].conditions[2].operator)
        assertEquals("KEPT", nodes[0].conditions[1].presence)
        assertEquals(["Close RMA {rma} in NetSuite.", null], nodes*.fix, "DAR-BE-120: a cause's own fix")

        Map read = (Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions
        assertEquals(nodes, read.conclusions)
        assertTrue(read.catalog*.id.contains("CONC_TCON_OPEN"))
        assertFalse(read.catalog*.id.contains("TCON_NOT_A_CONCLUSION"))
        assertEquals(["MISSING_FROM_FILE_1", "MISSING_FROM_FILE_2", "RULE", "DUPLICATE_IN_FILE_1", "DUPLICATE_IN_FILE_2",
                      "DUPLICATE_IN_FILE_1_PAIRED", "DUPLICATE_IN_FILE_2_PAIRED", "FINDING"], read.buckets)
    }

    @Test
    @Order(2)
    void aRefusedTreeWritesNothing() {
        Map ok = [key: "a", conclusion: "CONC_TCON_OPEN", conditions: [[field: "status", operator: "NOT_BLANK", checkLabel: "x"]]]
        [
                [tree: [ok + [conclusion: "TCON_NOT_A_CONCLUSION"]], says: "is not a conclusion"],
                [tree: [ok + [parent: "z"]], says: "not above it"],
                [tree: [ok + [bucket: "EVERYTHING"]], says: "applies to"],
                [tree: [ok + [conditions: []]], says: "at least one condition"],
                [tree: [ok + [fix: "x" * 1001]], says: "fix longer than 1000"],
                [tree: [ok + [conditions: [[field: "status) OR (1", operator: "IN", values: ["x"], checkLabel: "x"]]]], says: "not a record field"],
                [tree: [ok + [conditions: [[field: "status", operator: "IN", values: ["a,b"], checkLabel: "x"]]]], says: "without commas"],
                [tree: [ok + [conditions: [[field: "status", operator: "NOT_BLANK"]]]], says: "says what it checks"],
                [tree: [ok + [conditions: [[field: "unapplied", operator: "GT", checkLabel: "x"]]]], says: "one number"],
                [tree: [ok + [conditions: [[field: "unapplied", operator: "GT", values: ["five"], checkLabel: "x"]]]], says: "one number"],
                [tree: [ok + [conditions: [[field: "unapplied", operator: "GT", values: ["5", "6"], checkLabel: "x"]]]], says: "one number"],
                [tree: [ok + [conditions: [[field: "returnDate", operator: "LT", checkLabel: "x"]]]], says: "one number"],
                [tree: [ok + [conditions: [[field: "returnDate", operator: "LT", values: ["2024-10-08"], checkLabel: "x"]]]], says: "one number"],
                [tree: [ok, ok + [key: "b", parent: "a"], ok + [key: "c", parent: "b"], ok + [key: "d", parent: "c"]], says: "levels deep"],
                [tree: [ok, ok], says: "share the key"],
        ].each { Map c ->
            Map out = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: c.tree])
            assertTrue(out.hadError as boolean, "should refuse: ${c.says}")
            assertTrue((out.errorText as String).contains(c.says as String), out.errorText as String)
        }
        assertEquals(2, ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).conclusions.size(), "the saved tree is untouched")
    }

    @Test
    @Order(3)
    void aOneSystemRunReadsOnlyItsOwnSide() {
        Map out = facade("save#RunConclusions", [savedRunId: "TCON_RS_EVAL", conclusions: [[key: "a", conclusion: "CONC_TCON_OPEN",
                conditions: [[subject: "FILE_2", field: "status", operator: "NOT_BLANK", checkLabel: "x"]]]]])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("reads one system"), out.errorText as String)
    }

    @Test
    @Order(3)
    void aScopeWithNoModeIsATwoSystemRun() {
        // DAR-BE-168: SM's RS_PROD_ORDERS scope has no scopeMode; saving its tree answered a 500.
        Map out = facade("save#RunConclusions", [savedRunId: "TCON_RS_NOMODE", conclusions: [[key: "a", conclusion: "CONC_TCON_OPEN",
                conditions: [[subject: "FILE_2", field: "status", operator: "NOT_BLANK", checkLabel: "x"]]]]])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals(1, ((Map) out.savedConclusions).conclusions.size())
    }

    @Test
    @Order(4)
    void anotherTenantsRunIsNotFoundAndAnEmptyListClears() {
        assertTrue(facade("get#RunConclusions", [savedRunId: "TCON_RS_OTHER"]).hadError as boolean)
        assertTrue(facade("save#RunConclusions", [savedRunId: "TCON_RS_OTHER", conclusions: []]).hadError as boolean)
        Map cleared = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: []])
        assertFalse(cleared.hadError as boolean, cleared.errorText as String)
        assertEquals([], ((Map) cleared.savedConclusions).conclusions)
    }

    @Test
    @Order(5)
    void aTenantMakesItsOwnCodeAndNeverSeesAnothersLabel() {
        Map made = facade("create#RunConclusionCode", [label: "HG credit not on 42065"])
        assertFalse(made.hadError as boolean, made.errorText as String)
        String id = (made.conclusionCode as Map).id
        assertTrue(id.startsWith("CONC_"), id)
        assertEquals("KREWE", row("darpan.rule.TenantConclusion", id).companyUserGroupId)

        List catalog = (List) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).catalog
        assertTrue(catalog.find { it.id == id }?.own as boolean, "the tenant's own code is listed, marked own")
        assertTrue(catalog*.id.contains("CONC_TCON_OPEN"), "shared codes are listed")
        assertFalse(catalog*.label.contains("Their private label"), "another tenant's code never reaches this tenant")

        Map again = facade("create#RunConclusionCode", [label: "hg credit NOT on 42065"])
        assertTrue(again.hadError as boolean)
        assertTrue((again.errorText as String).contains("already a conclusion"), again.errorText as String)

        Map theirs = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [[key: "a", conclusion: "CONC_TCON_THEIRS",
                conditions: [[field: "status", operator: "NOT_BLANK", checkLabel: "x"]]]]])
        assertTrue(theirs.hadError as boolean, "another tenant's code cannot be named")
        Map mine = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [[key: "a", conclusion: id,
                conditions: [[field: "status", operator: "NOT_BLANK", checkLabel: "x"]]]]])
        assertFalse(mine.hadError as boolean, mine.errorText as String)
    }

    // DAR-BE-174: a run's lookups are set with its tree (SM RS_PROD_ORDERS: the order's items). Absent keeps them; a lookup
    // through a connector that cannot be asked by id, or with a part missing, is refused and writes nothing.
    @Test
    @Order(6)
    void aRunsLookupsAreSavedWithItsTree() {
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml")
        Map items = [name: "items", subject: "FILE_1", idField: "orderId", systemEnumId: "OMS_ORDER_ITEMS_GQL",
                     sourceConfigId: "steve_madden_prodhw", keyField: "omsOrderId", many: true]
        Map node = [key: "a", conclusion: "CONC_TCON_OPEN", bucket: "RULE", conditions: [[subject: "FILE_1", field: "items.statusId",
                operator: "IN", values: ["ITEM_COMPLETED", "ITEM_CANCELLED"], quantifier: "ALL", checkLabel: "Every item completed or cancelled"]]]

        Map saved = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [node], lookups: [items]])
        assertFalse(saved.hadError as boolean, saved.errorText as String)
        assertEquals([items], ((Map) saved.savedConclusions).lookups)

        Map kept = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [node]])
        assertFalse(kept.hadError as boolean, kept.errorText as String)
        assertEquals([items], ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).lookups, "absent keeps them")

        [[lookups: [items + [systemEnumId: "TCON_NO_SUCH_SYSTEM"]], says: "cannot be asked by id"],
         [lookups: [items - [keyField: "omsOrderId"]], says: "needs keyField"],
         [lookups: [items + [many: "yes"]], says: "many is true or false"],
         [lookups: [items, items], says: "Two lookups are named items"],
         [lookups: [items + [parameters: [outputLocation: "runtime://elsewhere"]]], says: "take only keepRecordFields"]].each { Map c ->
            Map out = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [], lookups: c.lookups])
            assertTrue(out.hadError as boolean, "should refuse: ${c.says}")
            assertTrue((out.errorText as String).contains(c.says as String), out.errorText as String)
        }
        Map read = (Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions
        assertEquals([items], read.lookups, "a refused save writes nothing")
        assertEquals(1, read.conclusions.size())

        Map cleared = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [node], lookups: []])
        assertFalse(cleared.hadError as boolean, cleared.errorText as String)
        assertEquals([], ((Map) cleared.savedConclusions).lookups, "an empty list clears them")
    }

    // DAR-BE-198 (prod gorjana R1, 2026-11-04): a rule's outcome (HIDE, DAR-BE-157; EXPECTED, DAR-BE-196), engine (BRAIN,
    // DAR-BE-151) and suggested filter are not in the editor's nodes, so saving a tree dropped them; and a save naming only
    // lookups cleared the whole tree. Now: the tree reads them back, a node that does not name one keeps its rule's, and
    // lookups alone leave the tree as it is.
    @Test
    @Order(7)
    void aSaveKeepsWhatTheEditorDoesNotSendAndLookupsAloneKeepTheTree() {
        Map within = [key: "a", conclusion: "CONC_TCON_OPEN", bucket: "RULE", fix: "Nothing yet.", conditions: [
                [subject: "FILE_1", field: "statusId", operator: "IN", values: ["RETURN_COMPLETED"], checkLabel: "Completed"]]]
        Map brain = [key: "b", conclusion: "CONC_TCON_PENDING", fix: "Close the RMA.", conditions: [
                [subject: "FILE_1", field: "concludedByTheBrainOnly", operator: "NOT_BLANK", checkLabel: "Concluded by the conclusion brain only"]]]
        Map first = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [within, brain], lookups: []])
        assertFalse(first.hadError as boolean, first.errorText as String)
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", "TCON_RS_SCOPE").condition("sequenceNum", 10)
                    .useCache(false).one().set("outcome", "EXPECTED").set("suggestedFilterJson", '{"fileSide":"FILE_1"}').update()
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", "TCON_RS_SCOPE").condition("sequenceNum", 20)
                    .useCache(false).one().set("engine", "BRAIN").update()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Closure<List<Map>> tree = { -> ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).conclusions as List<Map> }
        Closure<List<String>> kept = { -> tree().collect { "${it.key} ${it.conclusion} ${it.outcome} ${it.engine} ${it.suggestedFilterJson}".toString() } }
        List<String> stored = ['10 CONC_TCON_OPEN EXPECTED null {"fileSide":"FILE_1"}', '20 CONC_TCON_PENDING null BRAIN null']
        assertEquals(stored, kept(), "the tree reads them back")

        // The editor's save: the nodes as it builds them, without outcome, engine or suggested filter.
        List<Map> edited = tree().collect { it.subMap(["key", "parent", "conclusion", "bucket", "question", "fix", "conditions"]) }
        Map resaved = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: edited])
        assertFalse(resaved.hadError as boolean, resaved.errorText as String)
        assertEquals(stored, kept(), "a node that does not name them keeps its rule's")

        Map items = [name: "items", subject: "FILE_1", idField: "orderId", systemEnumId: "OMS_ORDER_ITEMS_GQL",
                     sourceConfigId: "steve_madden_prodhw", keyField: "omsOrderId", many: true]
        Map lookupsOnly = facade("save#RunConclusions", [savedRunId: "TCON_RS", lookups: [items]])
        assertFalse(lookupsOnly.hadError as boolean, lookupsOnly.errorText as String)
        assertEquals(stored, kept(), "lookups alone leave the tree")
        assertEquals([items], ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).lookups)

        Map cleared = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: edited.collect { it + [outcome: "", engine: ""] }])
        assertFalse(cleared.hadError as boolean, cleared.errorText as String)
        assertEquals(['10 CONC_TCON_OPEN null null {"fileSide":"FILE_1"}', '20 CONC_TCON_PENDING null null null'], kept(),
                "a node that names one sets it")
        Map refused = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: edited.collect { it + [outcome: "MAYBE"] }])
        assertTrue(refused.hadError as boolean)
        assertTrue((refused.errorText as String).contains("HIDE or EXPECTED"), refused.errorText as String)
    }

    // DAR-BE-198 (b), gorjana R6: whether a run's Unexplained rows count is set on the run alone (EXPECTED / COUNTS), with
    // nothing else of the run touched; absent keeps it.
    @Test
    @Order(8)
    void aRunsUnexplainedOutcomeIsSetAloneAndAbsentKeepsIt() {
        Closure<Map> read = { -> (Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions }
        Map before = read()
        Map set = facade("save#RunConclusions", [savedRunId: "TCON_RS", unexplainedOutcome: "EXPECTED"])
        assertFalse(set.hadError as boolean, set.errorText as String)
        Map after = read()
        assertEquals("EXPECTED", after.unexplainedOutcome)
        assertEquals(before.conclusions, after.conclusions, "the tree is untouched")
        assertEquals(before.lookups, after.lookups, "the lookups are untouched")
        assertFalse(facade("save#RunConclusions", [savedRunId: "TCON_RS", lookups: before.lookups]).hadError as boolean)
        assertEquals("EXPECTED", read().unexplainedOutcome, "absent keeps it")
        assertFalse(facade("save#RunConclusions", [savedRunId: "TCON_RS", unexplainedOutcome: "COUNTS"]).hadError as boolean)
        assertEquals(null, read().unexplainedOutcome, "COUNTS counts Unexplained again")
        Map refused = facade("save#RunConclusions", [savedRunId: "TCON_RS", unexplainedOutcome: "MAYBE"])
        assertTrue(refused.hadError as boolean)
        assertTrue((refused.errorText as String).contains("EXPECTED or COUNTS"), refused.errorText as String)
    }

    // DAR-BE-444 (d): a "not mine" node names the check that reports its rows by that check's code, one of the active tenant's
    // checks only; another tenant's check of the same code is not found. Read back as `owner`; a save without it keeps it.
    @Test
    @Order(9)
    void aNotMineNodeNamesOneOfThisTenantsChecks() {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.AuditCheck", [checkId: "TCON_CHK_MINE", companyUserGroupId: MINE, checkCode: "tcon-owner", label: "Owner"])
            insert("darpan.audit.AuditCheck", [checkId: "TCON_CHK_THEIRS", companyUserGroupId: OTHER, checkCode: "tcon-theirs", label: "Theirs"])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Closure<Map> tree = { String owner -> [savedRunId: "TCON_RS", conclusions: [[key: "a", conclusion: "CONC_TCON_OPEN",
                bucket: "MISSING_FROM_FILE_2", outcome: "EXPECTED", owner: owner,
                conditions: [[subject: "FILE_1", presence: "KEPT", checkLabel: "In HotWax"]]]]] }
        Map refused = facade("save#RunConclusions", tree("tcon-theirs"))
        assertTrue(refused.hadError as boolean)
        assertEquals("'tcon-theirs' is not one of this tenant's audit checks.", refused.errorText?.trim())
        Map saved = facade("save#RunConclusions", tree("tcon-owner"))
        assertFalse(saved.hadError as boolean, saved.errorText as String)
        Closure<Map> node = { -> ((List<Map>) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).conclusions)[0] }
        assertEquals("tcon-owner", node().owner)
        Map kept = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [node().findAll { k, v -> k != "owner" }]])
        assertFalse(kept.hadError as boolean, kept.errorText as String)
        assertEquals("tcon-owner", node().owner, "a node that does not name it keeps it")
    }

    // DAR-BE-444 (e): a save that stops expecting a cause another check over the same two endpoints still expects says so
    // (it is saved: refusing would leave no order in which both trees can drop a shared cause), and the check's settings
    // list the gap until the trees agree.
    @Test
    @Order(10)
    void aSaveThatDropsACauseASiblingExpectsWarnsAndTheSettingsListIt() {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            run("TCON_RS7", MINE, null)
            // As on gorjana: R1 reads HotWax order lines and R7 HotWax orders, two endpoints about the same orders.
            [TCON_RS_SCOPE: "OMS_ORDER_ITEMS_GQL", TCON_RS7_SCOPE: "OMS_GQL"].each { String scope, String hotwax ->
                insert("darpan.rule.RuleSetCompareSource", [compareScopeId: scope, fileSide: "FILE_1", systemEnumId: hotwax, companyUserGroupId: MINE])
                insert("darpan.rule.RuleSetCompareSource", [compareScopeId: scope, fileSide: "FILE_2", systemEnumId: "NETSUITE_SUITEQL", companyUserGroupId: MINE])
            }
            insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TCON_RS7_SCOPE", sequenceNum: 10L, conclusionEnumId: "CONC_TCON_OPEN",
                    appliesToBucket: "MISSING_FROM_FILE_2", outcome: "EXPECTED", companyUserGroupId: MINE])
            insert("darpan.audit.AuditCheck", [checkId: "TCON_CHK_R1", companyUserGroupId: MINE, checkCode: "tcon-r1", label: "R1", savedRunId: "TCON_RS",
                    file1RecordType: "orderItem", file2RecordType: "salesOrderLine"])
            insert("darpan.audit.AuditCheck", [checkId: "TCON_CHK_R7", companyUserGroupId: MINE, checkCode: "tcon-r7", label: "R7", savedRunId: "TCON_RS7",
                    file1RecordType: "order", file2RecordType: "salesOrder"])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Closure<Map> tree = { String outcome -> [savedRunId: "TCON_RS", conclusions: [[key: "a", conclusion: "CONC_TCON_OPEN",
                bucket: "MISSING_FROM_FILE_2", outcome: outcome, conditions: [[subject: "FILE_1", presence: "KEPT", checkLabel: "In HotWax"]]]]] }
        Map both = facade("save#RunConclusions", tree("EXPECTED"))
        assertFalse(both.hadError as boolean, both.errorText as String)
        assertFalse((both.messages ?: []).any { (it as String).contains("tcon-r7") }, "both expect it: nothing to say")
        Map dropped = facade("save#RunConclusions", tree(null))
        assertFalse(dropped.hadError as boolean, dropped.errorText as String)
        assertTrue((dropped.messages ?: []).any { (it as String).contains("expected on tcon-r7") }, "${dropped.messages}")
        Map gaps = darpan.audit.AuditSettingsSupport.causeGapsOf(ec, MINE)
        assertEquals([[conclusion: "CONC_TCON_OPEN", expectedOn: ["TCON_RS7"]]], gaps.TCON_RS)
    }

    // DAR-BE-448 (Aditi 2026-12-09, Dolls Kill CONC_100828): a node carries what a finding it explains shows in place of the
    // check's: fixedWhen, fixWhere (OMS, NETSUITE or SHOPIFY), fixOwner and headline. Read back; a save that does not name one
    // keeps it (the editor and the agent's levers send what they read); one that names it blank clears it; a bad value is refused.
    @Test
    @Order(11)
    void aNodeCarriesItsFixedWhenWhereOwnerAndHeadline() {
        Map node = [key: "a", conclusion: "CONC_TCON_OPEN", bucket: "RULE", fix: "Cancel order {recordKey} in HotWax.",
                    fixedWhen: "HotWax shows order {recordKey} cancelled.", fixWhere: "oms", fixOwner: "Ops",
                    headline: "Shopify order {recordKey} was cancelled; HotWax shows it completed",
                    conditions: [[subject: "FILE_1", field: "statusId", operator: "IN", values: ["ORDER_COMPLETED"], checkLabel: "Completed"]]]
        Map saved = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [node]])
        assertFalse(saved.hadError as boolean, saved.errorText as String)
        Closure<Map> read = { -> ((List<Map>) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).conclusions)[0] }
        List<String> keys = ["fixedWhen", "fixWhere", "fixOwner", "headline"]
        Map stored = [fixedWhen: "HotWax shows order {recordKey} cancelled.", fixWhere: "OMS", fixOwner: "Ops",
                      headline: "Shopify order {recordKey} was cancelled; HotWax shows it completed"]
        assertEquals(stored, read().subMap(keys))

        Map edited = read().findAll { k, v -> !(k in keys) }
        assertFalse(facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [edited]]).hadError as boolean)
        assertEquals(stored, read().subMap(keys), "a node that does not name them keeps its rule's")

        Map cleared = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [edited + [fixedWhen: "", fixWhere: null]]])
        assertFalse(cleared.hadError as boolean, cleared.errorText as String)
        assertEquals(stored + [fixedWhen: null, fixWhere: null], read().subMap(keys), "a node that names one blank clears it")

        [[fixWhere: "AMAZON"]: "Fix where", [fixedWhen: "x" * 1001]: "fixed-when", [headline: "x" * 256]: "headline",
         [fixOwner: "x" * 256]: "owner"].each { Map bad, String says ->
            Map refused = facade("save#RunConclusions", [savedRunId: "TCON_RS", conclusions: [edited + bad]])
            assertTrue(refused.hadError as boolean, "${bad.keySet()} is refused")
            assertTrue((refused.errorText as String).contains(says), refused.errorText as String)
        }
        assertEquals(stored + [fixedWhen: null, fixWhere: null], read().subMap(keys), "a refused save writes nothing")
    }

    @Test
    @Order(12)
    void anotherTenantsRunTakesNoCauseFieldsAndKeepsItsOwn() {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TCON_RS_OTHER_SCOPE", sequenceNum: 10L, companyUserGroupId: OTHER,
                    conclusionEnumId: "CONC_TCON_THEIRS", passesWhenTemplate: "Theirs.", headlineTemplate: "Their headline"])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Map refused = facade("save#RunConclusions", [savedRunId: "TCON_RS_OTHER", conclusions: [[key: "a", conclusion: "CONC_TCON_OPEN",
                fixedWhen: "Mine.", headline: "My headline", conditions: [[subject: "FILE_1", presence: "KEPT", checkLabel: "In HotWax"]]]]])
        assertTrue(refused.hadError as boolean, "another tenant's run is not found")
        assertTrue(facade("get#RunConclusions", [savedRunId: "TCON_RS_OTHER"]).hadError as boolean)
        def theirs = ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", "TCON_RS_OTHER_SCOPE")
                .disableAuthz().useCache(false).list()
        assertEquals([["CONC_TCON_THEIRS", "Theirs.", "Their headline"]],
                theirs.collect { [it.conclusionEnumId, it.passesWhenTemplate, it.headlineTemplate] }, "their rule is untouched")
    }

    // DAR-OPS-034 (A5): what a tenant says a code is. No row is a CAUSE; GENERIC and HANDOFF are the tenant's own mark, on
    // a shared code too, and never reach another tenant.
    @Test
    @Order(13)
    void causeKindDefaultsToCause() {
        List catalog = (List) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).catalog
        assertTrue(catalog.size() > 0)
        assertEquals([ConclusionCatalogSupport.CAUSE] as Set, catalog.collect { it.kind } as Set, "no row: every code is a cause")
        assertEquals([:], ConclusionCatalogSupport.kindsByCode(ec, MINE))
    }

    @Test
    @Order(14)
    void setKindMarksSharedAndOwnCodes() {
        String own = (String) (facade("create#RunConclusionCode", [label: "Kind own code"]).conclusionCode as Map).id
        Map shared = facade("set#ConclusionKind", [enumId: "CONC_TCON_PENDING", causeKind: "GENERIC"])
        assertFalse(shared.hadError as boolean, shared.errorText as String)
        assertEquals([id: "CONC_TCON_PENDING", label: "Pending receipt", own: false, kind: "GENERIC"], shared.code)
        Map mine = facade("set#ConclusionKind", [enumId: own, causeKind: "handoff"])
        assertFalse(mine.hadError as boolean, mine.errorText as String)
        assertEquals([id: own, label: "Kind own code", own: true, kind: "HANDOFF"], mine.code)
        assertEquals([CONC_TCON_PENDING: "GENERIC", (own): "HANDOFF"], ConclusionCatalogSupport.kindsByCode(ec, MINE))
        List catalog = (List) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).catalog
        assertEquals("GENERIC", catalog.find { it.id == "CONC_TCON_PENDING" }.kind)
        assertEquals("HANDOFF", catalog.find { it.id == own }.kind)
        assertEquals("CAUSE", catalog.find { it.id == "CONC_TCON_OPEN" }.kind)

        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_PENDING", causeKind: "HANDOFF"]).hadError as boolean)
        assertEquals("HANDOFF", ConclusionCatalogSupport.kindsByCode(ec, MINE).CONC_TCON_PENDING, "re-marking updates the row")
        Map back = facade("set#ConclusionKind", [enumId: "CONC_TCON_PENDING", causeKind: "CAUSE"])
        assertFalse(back.hadError as boolean, back.errorText as String)
        assertEquals("CAUSE", (back.code as Map).kind)
        assertEquals([(own): "HANDOFF"], ConclusionCatalogSupport.kindsByCode(ec, MINE), "CAUSE removes the row")
        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_PENDING", causeKind: "CAUSE"]).hadError as boolean, "nothing to remove is fine")
        assertFalse(facade("set#ConclusionKind", [enumId: own, causeKind: "CAUSE"]).hadError as boolean)
        assertEquals([:], ConclusionCatalogSupport.kindsByCode(ec, MINE))
    }

    @Test
    @Order(19)
    void setKindTwiceUpdatesTheRow() {
        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_DEEP", causeKind: "GENERIC"]).hadError as boolean)
        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_DEEP", causeKind: "HANDOFF"]).hadError as boolean)
        // Final review item 6: only this tenant's mark of this code is read, whatever other tests of the class left marked.
        Closure<Long> mine = { -> ec.entity.find("darpan.rule.TenantConclusionKind").condition("companyUserGroupId", MINE)
                .condition("enumId", "CONC_TCON_DEEP").disableAuthz().useCache(false).count() }
        assertEquals(1L, mine())
        assertEquals("HANDOFF", ConclusionCatalogSupport.kindsByCode(ec, MINE).get("CONC_TCON_DEEP"))
        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_DEEP", causeKind: "CAUSE"]).hadError as boolean)
        assertFalse(ConclusionCatalogSupport.kindsByCode(ec, MINE).containsKey("CONC_TCON_DEEP"))
        assertEquals(0L, mine())
    }

    @Test
    @Order(15)
    void setKindRefusesAnotherTenantsCode() {
        Map out = facade("set#ConclusionKind", [enumId: "CONC_TCON_THEIRS", causeKind: "GENERIC"])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("was not found"), out.errorText as String)
        assertEquals(0L, kindRows("CONC_TCON_THEIRS"))
        assertTrue(facade("set#ConclusionKind", [enumId: "TCON_NOT_A_CONCLUSION", causeKind: "GENERIC"]).hadError as boolean)
        assertTrue(facade("set#ConclusionKind", [enumId: "TCON_NO_SUCH_CODE", causeKind: "GENERIC"]).hadError as boolean)
    }

    @Test
    @Order(16)
    void setKindRefusesUnknownKind() {
        ["COMPLETE", "", null].each { String kind ->
            Map out = facade("set#ConclusionKind", [enumId: "CONC_TCON_OPEN", causeKind: kind])
            assertTrue(out.hadError as boolean, "kind '${kind}'")
        }
        assertEquals(0L, kindRows("CONC_TCON_OPEN"))
        Map bad = facade("set#ConclusionKind", [enumId: "CONC_TCON_OPEN", causeKind: "COMPLETE"])
        assertTrue((bad.errorText as String).contains("CAUSE, GENERIC or HANDOFF"), bad.errorText as String)
    }

    @Test
    @Order(17)
    void viewOnlyTenantCannotSetKind() {
        setPermission(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
        try {
            Map out = facade("set#ConclusionKind", [enumId: "CONC_TCON_OPEN", causeKind: "GENERIC"])
            assertTrue(out.hadError as boolean)
            assertTrue((out.errorText as String).contains("only has view access"), out.errorText as String)
            assertEquals(0L, kindRows("CONC_TCON_OPEN"))
        } finally {
            setPermission(TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        }
        assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_OPEN", causeKind: "CAUSE"]).hadError as boolean, "an editor again")
    }

    @Test
    @Order(18)
    void kindsByCodeReadsOnlyTheTenantsRows() {
        insert("darpan.rule.TenantConclusionKind", [companyUserGroupId: OTHER, enumId: "CONC_TCON_OPEN", causeKind: "HANDOFF"])
        insert("darpan.rule.TenantConclusionKind", [companyUserGroupId: OTHER, enumId: "CONC_TCON_DEEP", causeKind: "GENERIC"])
        try {
            assertEquals([:], ConclusionCatalogSupport.kindsByCode(ec, MINE), "another tenant's marks are not mine")
            assertEquals("CAUSE", ((List) ((Map) facade("get#RunConclusions", [savedRunId: "TCON_RS"]).conclusions).catalog)
                    .find { it.id == "CONC_TCON_OPEN" }.kind)
            assertFalse(facade("set#ConclusionKind", [enumId: "CONC_TCON_OPEN", causeKind: "GENERIC"]).hadError as boolean)
            assertEquals([CONC_TCON_OPEN: "GENERIC"], ConclusionCatalogSupport.kindsByCode(ec, MINE))
            assertEquals("HANDOFF", ec.entity.find("darpan.rule.TenantConclusionKind").condition("companyUserGroupId", OTHER)
                    .condition("enumId", "CONC_TCON_OPEN").disableAuthz().useCache(false).one().causeKind, "the other tenant's row is untouched")
            assertEquals([:], ConclusionCatalogSupport.kindsByCode(ec, null))
        } finally {
            boolean was = ec.artifactExecution.disableAuthz()
            try {
                ec.entity.find("darpan.rule.TenantConclusionKind").condition("enumId", "in", ["CONC_TCON_OPEN", "CONC_TCON_DEEP"]).disableAuthz().deleteAll()
            } finally {
                if (!was) ec.artifactExecution.enableAuthz()
            }
        }
    }

    private long kindRows(String enumId) {
        return ec.entity.find("darpan.rule.TenantConclusionKind").condition("enumId", enumId).disableAuthz().useCache(false).count()
    }

    /** Makes the signed-in editor the active tenant's member of just this permission group. */
    private void setPermission(String permissionGroupId) {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            String entity = TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME
            ec.entity.find(entity).condition("tenantUserGroupId", MINE).condition("userId", "TEST_CUSTOMER_USER").disableAuthz().deleteAll()
            if (ec.entity.find("moqui.security.UserGroup").condition("userGroupId", permissionGroupId).disableAuthz().one() == null) {
                insert("moqui.security.UserGroup", [userGroupId: permissionGroupId, description: permissionGroupId,
                        groupTypeEnumId: TenantAccessSupport.DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID])
            }
            insert(entity, [tenantUserGroupId: MINE, userId: "TEST_CUSTOMER_USER", permissionUserGroupId: permissionGroupId,
                    fromDate: java.sql.Timestamp.valueOf("2026-04-21 00:00:00")])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
    }

    private def row(String entity, String id) {
        return ec.entity.find(entity).condition("enumId", id).disableAuthz().useCache(false).one()
    }

    private Map facade(String verbNoun, Map params = [:]) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    private void run(String ruleSetId, String tenant, String mode) {
        insert("darpan.rule.RuleSet", [ruleSetId: ruleSetId, ruleSetName: "${ruleSetId} run".toString(), version: "1.0", companyUserGroupId: tenant])
        insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "${ruleSetId}_SCOPE".toString(), ruleSetId: ruleSetId,
                scopeMode: mode, objectType: "RETURN", companyUserGroupId: tenant])
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, entityName, fields)
    }
}
