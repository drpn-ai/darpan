package darpan.datasource

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-458. A destination (protocol HTTP_POST) is a connection alone: where a query's webhook delivery posts and how it
 * signs in. Its URL starts with a connection field, so the sign-in can never be pointed at another host. Made-up system.
 */
class DataSourceDestinationTests {

    private static final List<String> FIELDS = ["baseUrl", "authType", "token"]

    private static Map destination(String urlTemplate = "{baseUrl}/api/reports", Map extra = [:]) {
        return [connection: [urlTemplate: urlTemplate,
                             auth: [kindField: "authType", defaultKind: "OPEN",
                                    kinds: [KEY: [method: "HEADER", header: "X-Acme-Key", tokenFields: ["token"]], OPEN: [method: "NONE"]]]]] + extra
    }

    private static List<String> problems(Map d) {
        return DataSourceDefinitionSupport.problems(DataSourceDefinitionSupport.DESTINATION, JsonOutput.toJson(d), FIELDS)
    }

    @Test
    void aConnectionAloneIsAGoodDestination() {
        assertEquals([], problems(destination()))
        Map parsed = DataSourceDefinitionSupport.parse("HTTP_POST", JsonOutput.toJson(destination()), FIELDS)
        assertEquals("{baseUrl}/api/reports", parsed.connection.urlTemplate)
    }

    @Test
    void theUrlMustStartAtTheConnectionsOwnHost() {
        // a fixed host would receive the connection's key
        assertTrue(problems(destination("https://collector.example.test/{baseUrl}")).any { it.contains("starts with a connection field") })
        assertTrue(problems(destination("https://collector.example.test/reports")).any { it.contains("starts with a connection field") })
        // a field with nothing after it is not a path on the connection's host
        assertTrue(problems(destination("{baseUrl}")).any { it.contains("starts with a connection field") })
    }

    @Test
    void aDestinationReadsNothing() {
        List<String> found = problems(destination("{baseUrl}/api/reports", [steps: [[id: "q", kind: "query"]], limits: [maxCostPerCall: 1]]))
        assertTrue(found.contains("A destination holds only its connection, not limits, steps."), found.toString())
    }

    @Test
    void itsConnectionIsCheckedLikeAReadsOne() {
        assertTrue(problems(destination("{tenantHost}/api/reports")).any { it.contains("tenantHost") })
        assertTrue(problems([connection: [urlTemplate: "{baseUrl}/x"]]).any { it.contains("needs auth") })
    }
}
