package darpan.query

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import static darpan.query.QueryTestSupport.EDITOR_ID
import static darpan.query.QueryTestSupport.GORJANA
import static darpan.query.QueryTestSupport.KREWE
import static darpan.query.QueryTestSupport.insert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-458: a scheduled query's webhook posts its data, stamped, to a destination with one of the tenant's connections'
 * sign-in — the tenant's own connections only, destinations only, a refusal fails the delivery — and a schedule names it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class QueryWebhookSmokeTests {
    private static final String DESTINATION = '''{"connection": {"urlTemplate": "{baseUrl}/rest/s1/acme/reports",
        "auth": {"kindField": "authType", "defaultKind": "NONE", "kinds": {"NONE": {"method": "NONE"},
            "API_KEY": {"method": "HEADER", "header": "api_key", "tokenFields": ["apiToken", "password"]}}}}}'''
    private static final Map STAMP = ["run.savedRunId": "queryId", "run.createdDate": "sentAt"]
    private ExecutionContext ec
    private final List<Map> posts = []
    private Map answer = [statusCode: 200, body: '{"ok":true}']

    @BeforeAll
    void setup() {
        ec = QueryTestSupport.boot("query-webhook")
        insert(ec, "darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "QW_DEST_V1", definitionName: "Acme reports",
                protocol: "HTTP_POST", definitionVersion: 1, statusId: "DRAFT", definitionJson: DESTINATION])
        insert(ec, "darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "QW_READ_V1", definitionName: "Acme orders",
                protocol: "GRAPHQL", definitionVersion: 1, statusId: "ACTIVE", definitionJson: DESTINATION])
        insert(ec, "darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "QW_OLD_V1", definitionName: "Acme old",
                protocol: "HTTP_POST", definitionVersion: 1, statusId: "RETIRED", definitionJson: DESTINATION])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_K_OMS", companyUserGroupId: KREWE,
                description: "Krewe OMS", baseUrl: "https://oms.krewe.example.test/", authType: "API_KEY", apiToken: "k-secret-123", isActive: "Y"])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_K_OFF", companyUserGroupId: KREWE,
                description: "Krewe old OMS", baseUrl: "https://old.krewe.example.test", authType: "API_KEY", apiToken: "old", isActive: "N"])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_G_OMS", companyUserGroupId: GORJANA,
                description: "Gorjana OMS", baseUrl: "https://oms.gorjana.example.test", authType: "API_KEY", apiToken: "g-secret", isActive: "Y"])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_K_META", companyUserGroupId: KREWE,
                description: "Krewe metadata", baseUrl: "http://169.254.169.254", authType: "API_KEY", apiToken: "meta-secret", isActive: "Y"])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_K_PLAIN", companyUserGroupId: KREWE,
                description: "Krewe plain OMS", baseUrl: "http://oms.krewe.example.test", authType: "API_KEY", apiToken: "plain-secret", isActive: "Y"])
        insert(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "QW_K_BAD", companyUserGroupId: KREWE,
                description: "Krewe bad OMS", baseUrl: "https://bad host^k-secret.example.test", authType: "API_KEY", apiToken: "bad-secret", isActive: "Y"])
        ["QW_K": KREWE, "QW_G": GORJANA].each { String id, String tenant ->
            insert(ec, "jexl.script.UserScript", [userScriptId: id, companyUserGroupId: tenant, scriptName: "Month report",
                    scriptProfile: "QUERY", scriptBody: "'x'", isActive: "Y", ownerUserId: EDITOR_ID])
            insert(ec, "jexl.script.UserScriptDeployment", [scriptDeploymentId: id + "_D", userScriptId: id, companyUserGroupId: tenant,
                    cronExpression: "0 0 9 * * ?", ownerUserId: EDITOR_ID, isActive: "N"])
        }
        QueryDelivery.webhookSender = { String url, Map headers, String body -> posts << [url: url, headers: headers, body: body]; return answer }
    }

    @AfterAll
    void cleanup() {
        QueryDelivery.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void reset() {
        posts.clear()
        answer = [statusCode: 200, body: '{"ok":true}']
        ec.message.clearAll()
        QueryTestSupport.actAsKreweEditor(ec)
    }

    private Map deliver(String deploymentId, Map parameters, Object data = [run: [auditId: "MONTH_CLOSE"], findings: []]) {
        Map deployment = ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", deploymentId).disableAuthz().useCache(false).one().getMap()
        Map out = ec.service.sync().name("query.QueryHostServices.deliver#QueryWebhook").parameters([scriptDeployment: deployment,
                delivery: [parameters: parameters], scriptResult: [summary: "report", files: [], data: data], files: [], scriptRunId: "QW_RUN"]).call()
        String errors = ec.message.errorsString
        ec.message.clearErrors()
        return out + [errors: errors]
    }

    @Test
    void postsTheStampedDataWithTheConnectionsKeyToItsOwnHost() {
        Map out = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS", stamp: STAMP])
        assertEquals("OK", out.outcome, out.errors as String)
        assertEquals(1, posts.size())
        assertEquals("https://oms.krewe.example.test/rest/s1/acme/reports", posts[0].url)
        assertEquals("k-secret-123", posts[0].headers.api_key)
        assertEquals("application/json", posts[0].headers["Content-Type"])
        Map body = (Map) new JsonSlurper().parseText(posts[0].body as String)
        assertEquals("QW_K", body.run.savedRunId)
        assertEquals("MONTH_CLOSE", body.run.auditId)
        assertTrue((body.run.createdDate as String) ==~ /\d{4}-\d\d-\d\dT.*Z/, body.run.createdDate as String)
        def logs = ec.entity.find("darpan.admin.DataExportLog").condition("resourceType", "SCRIPT_WEBHOOK").disableAuthz().useCache(false).list()
        assertEquals(1, logs.size())
        assertEquals(KREWE, logs[0].companyUserGroupId)
        assertEquals("QW_DEST_V1", logs[0].resourceRef)
        assertFalse((logs[0].recipients as String).contains("k-secret"))
    }

    @Test
    void aRefusalFailsTheDeliveryWithoutTheKey() {
        answer = [statusCode: 400, body: '{"errors":"bad api_key k-secret-123 for report"}']
        Map out = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS"])
        assertTrue((out.errors as String).contains("Acme reports refused the post (HTTP 400)"), out.errors as String)
        assertFalse((out.errors as String).contains("k-secret-123"), out.errors as String)
        assertTrue((out.errors as String).contains("for report"), out.errors as String)
        assertNull(out.outcome)
    }

    @Test
    void onlyTheTenantsOwnLiveConnectionSignsIn() {
        Map foreign = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_G_OMS"])
        assertTrue((foreign.errors as String).contains("QW_G_OMS was not found"), foreign.errors as String)
        Map off = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OFF"])
        assertTrue((off.errors as String).contains("switched off"), off.errors as String)
        assertEquals(0, posts.size())
    }

    @Test
    void onlyALiveDestinationIsPostedTo() {
        assertTrue((deliver("QW_K_D", [destinationId: "QW_READ_V1", omsRestSourceConfigId: "QW_K_OMS"]).errors as String).contains("a read, not a destination"))
        assertTrue((deliver("QW_K_D", [destinationId: "QW_OLD_V1", omsRestSourceConfigId: "QW_K_OMS"]).errors as String).contains("missing or retired"))
        assertTrue((deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS"], null).errors as String).contains("no data"))
        assertEquals(0, posts.size())
    }

    // DAR-BE-480: the webhook ran no outbound URL check, so a connection on http:// sent its sign-in in clear text and a
    // metadata address was posted to. The built URL now passes OutboundHttpPolicy.validate (https only, no unsafe host)
    // on every post and at save, like the GraphQL and REST reads; the sign-in never leaves.
    @Test
    void aWebhookPostsOnlyToAnHttpsUrlTheOutboundPolicyAllows() {
        Map metadata = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_META"])
        assertTrue((metadata.errors as String).contains("blocked by the outbound policy"), metadata.errors as String)
        Map plain = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_PLAIN"])
        assertTrue((plain.errors as String).contains("must use https"), plain.errors as String)
        Map unparseable = deliver("QW_K_D", [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_BAD"])
        assertTrue((unparseable.errors as String).contains("URL is not a valid URI."), unparseable.errors as String)
        assertFalse(((metadata.errors as String) + (plain.errors as String) + (unparseable.errors as String)).contains("secret"),
                "a refusal never quotes the URL a template filled")
        assertEquals(0, posts.size(), "nothing is sent, so no sign-in travels in clear text")

        assertNull(TenantQuerySupport.saveSchedule(ec, KREWE, [tenantQueryId: "QW_K", dailyAt: "09:00",
                webhook: [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_PLAIN"]]))
        assertTrue(ec.message.errorsString.contains("must use https"), ec.message.errorsString)
        ec.message.clearErrors()
        // the https connection still posts: postsTheStampedDataWithTheConnectionsKeyToItsOwnHost (a post here would add a
        // second export log to the count that test asserts)
    }

    @Test
    void aScheduleNamesItsWebhookAndKeepsItWhenASaveLeavesItOut() {
        Map webhook = [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS", stamp: STAMP, apiToken: "smuggled"]
        Map saved = TenantQuerySupport.saveSchedule(ec, KREWE, [tenantQueryId: "QW_K", dailyAt: "09:00", webhook: webhook])
        assertEquals("", ec.message.errorsString)
        Map schedule = (Map) saved.schedule
        assertEquals([destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS", stamp: STAMP], schedule.webhook)
        assertEquals(["webhook"], schedule.deliveries*.kind)
        def stored = ec.entity.find("jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", schedule.scheduleId)
                .disableAuthz().useCache(false).one()
        assertFalse((stored.parametersJson as String).contains("smuggled"))

        Map again = TenantQuerySupport.saveSchedule(ec, KREWE, [scheduleId: schedule.scheduleId, tenantQueryId: "QW_K", emailTo: "ops@example.test"])
        assertEquals(["email", "webhook"] as Set, (again.schedule.deliveries*.kind) as Set)
        Map dropped = TenantQuerySupport.saveSchedule(ec, KREWE, [scheduleId: schedule.scheduleId, tenantQueryId: "QW_K", emailTo: "ops@example.test", webhook: [:]])
        assertEquals(["email"], dropped.schedule.deliveries*.kind)
        assertNull(dropped.schedule.webhook)
    }

    @Test
    void aScheduleRefusesAWebhookItCouldNotPost() {
        assertNull(TenantQuerySupport.saveSchedule(ec, KREWE, [tenantQueryId: "QW_K", dailyAt: "09:00",
                webhook: [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_G_OMS"]]))
        assertTrue(ec.message.errorsString.contains("was not found"), ec.message.errorsString)
        ec.message.clearErrors()
        assertNull(TenantQuerySupport.saveSchedule(ec, KREWE, [tenantQueryId: "QW_K", dailyAt: "09:00",
                webhook: [destinationId: "QW_DEST_V1", omsRestSourceConfigId: "QW_K_OMS", stamp: ["run.savedRunId": "apiToken"]]]))
        assertTrue(ec.message.errorsString.contains("not 'apiToken'"), ec.message.errorsString)
        ec.message.clearErrors()
        assertNull(TenantQuerySupport.saveSchedule(ec, KREWE, [tenantQueryId: "QW_K", dailyAt: "09:00", webhook: JsonOutput.toJson([destinationId: "x"])]))
        assertTrue(ec.message.errorsString.contains("The webhook is a map"), ec.message.errorsString)
    }
}
