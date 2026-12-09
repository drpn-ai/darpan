package darpan.facade.reconciliation

import darpan.reconciliation.automation.SourceSystemConnectorSupport
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-311 (audit 2026-11-18 row 2.15). The record fields a SuiteQL template adds beside its projection are data on the
 * NETSUITE_SUITEQL connector row (queryTemplateFieldsJson, set by netsuite-darpan's own seed), not a copy kept here.
 */
class SuiteQlTemplateFieldsTests {

    static final String JSON = '{"SALES_LINES":["orderLineId","lineId","nsUnkeyedLine"],"STATE_CONTRADICTION":["contradiction","contradictionBrief"]}'

    @Test
    void aTemplateOffersTheFieldsItsConnectorRowNamesInOrder() {
        assertEquals(["orderLineId", "lineId", "nsUnkeyedLine"], AutomationSourceOptionsSupport.templateFields(JSON, "SALES_LINES"))
        assertEquals(["contradiction", "contradictionBrief"], AutomationSourceOptionsSupport.templateFields(JSON, "STATE_CONTRADICTION"))
    }

    @Test
    void aTemplateTheRowDoesNotNameAddsNothing() {
        assertEquals([], AutomationSourceOptionsSupport.templateFields(JSON, "RECORDS"))
        assertEquals([], AutomationSourceOptionsSupport.templateFields(JSON, null))
        assertEquals([], AutomationSourceOptionsSupport.templateFields(JSON, " "))
    }

    @Test
    void noValueOnTheRowOffersNothing() {
        // netsuite-darpan not installed: there are no SuiteQL queries to offer fields for (system repos are optional)
        assertEquals([], AutomationSourceOptionsSupport.templateFields(null, "SALES_LINES"))
        assertEquals([], AutomationSourceOptionsSupport.templateFields("  ", "SALES_LINES"))
    }

    @Test
    void aMalformedValueIsAnErrorNamingTheField() {
        ["{not json", '["orderLineId"]', '{"SALES_LINES":"orderLineId"}', '{"SALES_LINES":[1]}'].each { String bad ->
            IllegalArgumentException e = assertThrows(IllegalArgumentException) {
                AutomationSourceOptionsSupport.templateFields(bad, "SALES_LINES")
            }
            assertTrue(e.message.contains("queryTemplateFieldsJson"), "${bad}: ${e.message}")
        }
    }

    @Test
    void theConnectorMapCarriesTheValue() {
        // memory source-system-connector-field-three-places: toConnectorMap is a whitelist; a field it drops reads as null
        Map<String, Object> c = SourceSystemConnectorSupport.toConnectorMap([systemEnumId: "NETSUITE_SUITEQL", queryTemplateFieldsJson: JSON])
        assertEquals(JSON, c.queryTemplateFieldsJson)
    }
}
