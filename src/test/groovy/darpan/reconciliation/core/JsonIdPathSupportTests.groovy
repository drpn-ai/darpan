package darpan.reconciliation.core

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-421: the JSON id path checks moved here from ReconciliationMappingSupportTests with JsonIdPathSupport. */
class JsonIdPathSupportTests {

    private static final String NESTED_SCHEMA = """
        {
          "type": "array",
          "items": {
            "type": "object",
            "properties": {
              "data": {
                "type": "object",
                "properties": {
                  "orders": {
                    "type": "object",
                    "properties": {
                      "edges": {
                        "type": "array",
                        "items": {
                          "type": "object",
                          "properties": {
                            "node": {
                              "type": "object",
                              "properties": {
                                "legacyResourceId": { "type": "string" },
                                "id": { "type": "string" }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
    """

    @Test
    void resolvesPlainAndJsonPathExpressionsAgainstNestedSchema() {
        assertTrue(JsonIdPathSupport.isResolvableJsonIdExpression("legacyResourceId", NESTED_SCHEMA))
        assertTrue(JsonIdPathSupport.isResolvableJsonIdExpression("\$.data.orders.edges[*].node.legacyResourceId", NESTED_SCHEMA))
    }

    @Test
    void rejectsJsonPathThatOnlyMatchesLeafNameElsewhere() {
        assertFalse(JsonIdPathSupport.isResolvableJsonIdExpression("\$.foo.legacyResourceId", NESTED_SCHEMA))
    }

    /** DAR-OPS-029 S99-023 (S21b F9): a malformed saved schema is "not resolvable", never a throw through list#SavedRuns. */
    @Test
    void aMalformedSchemaIsNotResolvableInsteadOfThrowing() {
        assertFalse(JsonIdPathSupport.isResolvableJsonIdExpression("orderId", '{"properties": {"orderId": '))
        assertFalse(JsonIdPathSupport.isResolvableJsonIdExpression("\$.orders[*].orderId", "not json at all"))
    }

    @Test
    void rejectsUnknownJsonSchemaProperty() {
        assertFalse(JsonIdPathSupport.isResolvableJsonIdExpression("order_id", NESTED_SCHEMA))
        assertFalse(JsonIdPathSupport.isResolvableJsonIdExpression("\$.data.orders.edges[*].node.order_id", NESTED_SCHEMA))
    }

    @Test
    void resolvesWizardDisplayPathsAgainstNestedSchema() {
        assertTrue(JsonIdPathSupport.isResolvableJsonIdExpression("data.orders.edges.[0].node.legacyResourceId", NESTED_SCHEMA))
        assertTrue(JsonIdPathSupport.isResolvableJsonIdExpression("[0].data.orders.edges.[0].node.id", NESTED_SCHEMA))
    }
}
