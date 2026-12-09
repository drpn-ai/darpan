package darpan.reconciliation.flowchart

import darpan.reconciliation.automation.SourceSystemConnectorSupport
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-311 (audit 2026-11-18 row 2.14). What a lifecycle is built from is data on its system's connector row
 * (lifecycleVocabularyJson, set by netsuite-darpan's own seed), not code in core.
 */
class LifecycleVocabularyTests {

    static final String JSON = '{"columns":[["internalId","id"],["status","BUILTIN.DF(status) AS status"]]}'

    @Test
    void theColumnsEveryRecordShowsAreReadInOrder() {
        assertEquals([["internalId", "id"], ["status", "BUILTIN.DF(status) AS status"]], LifecycleVocabulary.parse(JSON).columns)
    }

    @Test
    void noValueOnTheRowRefusesWithWhatToLoad() {
        [null, "", "  "].each { String blank ->
            IllegalArgumentException e = assertThrows(IllegalArgumentException) { LifecycleVocabulary.parse(blank) }
            assertEquals(LifecycleVocabulary.NOT_LOADED, e.message)
        }
    }

    @Test
    void aMalformedValueIsAnErrorNamingTheField() {
        ["{not json", '[]', '{}', '{"columns":[]}', '{"columns":[["internalId"]]}', '{"columns":[["internalId",""]]}',
         '{"columns":[["internal id","id"]]}', '{"columns":[["order","tranid"]]}',
         '{"columns":[["internalId","id"],["internalId","tranid"]]}'].each { String bad ->
            IllegalArgumentException e = assertThrows(IllegalArgumentException) { LifecycleVocabulary.parse(bad) }
            assertTrue(e.message.contains("lifecycleVocabularyJson"), "${bad}: ${e.message}")
        }
    }

    @Test
    void theConnectorMapCarriesTheValue() {
        Map<String, Object> c = SourceSystemConnectorSupport.toConnectorMap([systemEnumId: "NETSUITE_SUITEQL", lifecycleVocabularyJson: JSON])
        assertEquals(JSON, c.lifecycleVocabularyJson)
    }
}
