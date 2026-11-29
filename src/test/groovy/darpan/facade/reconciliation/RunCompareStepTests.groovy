package darpan.facade.reconciliation

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse

/** DAR-BE-400 (S18 DUP): the compare stage's parameters, one builder for both run paths. */
class RunCompareStepTests {

    @Test
    void aCompareSendsBothSidesReadsAndTheExtrasWithNullsDropped() {
        Map p = RunCompareStep.params(" RS1 ", "CS1", [fileLocation: "/a/f1.json", fileName: "f1.json", fileTypeEnumId: "DftJson"], null,
                [fileLocation: "/a/f2.csv", fileName: "f2.csv", fileTypeEnumId: "DftCsv", schemaFileName: "s2.json"], null,
                [file1Label: "Shopify", file2Label: null, hasHeader: true, sparkAppName: "SavedRunDiff"])
        assertEquals([ruleSetId: "RS1", compareScopeId: "CS1", file1Location: "/a/f1.json", file1Name: "f1.json", file1FileTypeEnumId: "DftJson",
                      file2Location: "/a/f2.csv", file2Name: "f2.csv", file2FileTypeEnumId: "DftCsv", file2SchemaFileName: "s2.json",
                      file1Label: "Shopify", hasHeader: true, sparkAppName: "SavedRunDiff"], p)
        assertEquals(RunCompareStep.COMPARE_SERVICE, RunCompareStep.serviceFor([:]))
    }

    /** The automation path's fallbacks, now both paths': the data-manager path for a read with no file, the source row's type. */
    @Test
    void aSideFallsBackToItsDataManagerPathAndItsSourceRowsTypeAndSchema() {
        Map p = RunCompareStep.params("RS1", null, [dataManagerPath: "runs/f1.json", fileName: "f1.json"],
                [fileTypeEnumId: "DftJson", schemaFileName: "s1.json"], null, null, null)
        assertEquals([ruleSetId: "RS1", file1Location: "runs/f1.json", file1Name: "f1.json", file1FileTypeEnumId: "DftJson",
                      file1SchemaFileName: "s1.json"], p)
        assertFalse(p.containsKey("file2Name"), "no second side: an evaluate")
        assertEquals(RunCompareStep.EVALUATE_SERVICE, RunCompareStep.serviceFor(null))
    }

    /** A source row is read only through the fields it defines (an entity value throws on any other). */
    private static class StrictRow extends LinkedHashMap<String, Object> {
        StrictRow(Map m) { super(m) }
        @Override Object get(Object key) { if (!containsKey(key)) throw new IllegalArgumentException("no field ${key}"); return super.get(key) }
    }

    @Test
    void aSourceRowWithoutTypeOrSchemaFieldsLeavesThemUnset() {
        Map p = RunCompareStep.params("RS1", "CS1", [fileLocation: "/a/f1.json"], new StrictRow([systemEnumId: "SHOPIFY"]), null, null, [:])
        assertEquals([ruleSetId: "RS1", compareScopeId: "CS1", file1Location: "/a/f1.json"], p)
    }
}
