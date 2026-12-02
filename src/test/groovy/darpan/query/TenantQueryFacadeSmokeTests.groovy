package darpan.query

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.notification.TenantNotificationSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.sql.Timestamp

import static darpan.query.QueryTestSupport.EDITOR_ID
import static darpan.query.QueryTestSupport.FROM_DATE
import static darpan.query.QueryTestSupport.GORJANA
import static darpan.query.QueryTestSupport.KREWE
import static darpan.query.QueryTestSupport.insert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-334: facade.TenantScriptFacadeServices — the active tenant's queries and schedules on moqui-jexl. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class TenantQueryFacadeSmokeTests {
    private static final String SVC = "facade.TenantScriptFacadeServices"
    private static final String HELLO = "{ 'summary': 'hi', 'files': [ { 'name': 'a.csv', 'columns': ['x'], 'rows': [[1], [2]] } ] }"
    private ExecutionContext ec
    private final List<Map> posts = []

    @BeforeAll
    void setup() {
        ec = QueryTestSupport.boot("query-facade")
        insert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: KREWE, userId: EDITOR_ID,
                permissionUserGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, fromDate: FROM_DATE])
        insert(ec, "moqui.security.UserAccount", [userId: "QT_EDITOR2", username: "qt.editor2", userFullName: "Editor Two", currentPassword: "", disabled: "N"])
        insert(ec, "moqui.security.UserGroupMember", [userGroupId: KREWE, userId: "QT_EDITOR2", fromDate: FROM_DATE])
        insert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_USER", userId: "QT_EDITOR2", fromDate: FROM_DATE])
        insert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: KREWE, userId: "QT_EDITOR2",
                permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM_DATE])
        insert(ec, "darpan.reconciliation.TenantChatSpace", [chatSpaceId: "QT_SPACE", companyUserGroupId: KREWE, spaceName: "Krewe ops",
                webhookUrl: "https://chat.example.test/krewe", isActive: "Y"])
        insert(ec, "jexl.script.UserScript", [userScriptId: "QT_GORJANA", companyUserGroupId: GORJANA, scriptName: "Gorjana secret",
                scriptProfile: "QUERY", scriptBody: "'g'", isActive: "Y"])
        TenantNotificationSupport.setDeliveryHook { String ref, Map payload -> posts << [ref: ref, text: payload?.text]; return [ok: true, statusCode: 200] }
    }

    @AfterAll
    void cleanup() {
        TenantNotificationSupport.resetDeliveryHook()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void asEditor() {
        QueryTestSupport.actAsKreweEditor(ec)
        posts.clear()
        ec.message.clearAll()
    }

    private Map call(String name, Map p) {
        Map out = ec.service.sync().name("${SVC}.${name}").parameters(p).call()
        ec.message.clearErrors()
        return out
    }

    private String saveHello(String name) {
        Map out = call("save#TenantQuery", [queryName: name, scriptBody: HELLO])
        assertTrue(out.ok as boolean, "${out.errors}")
        return out.query.tenantQueryId
    }

    @Test
    void aQueryRunsOnTheTenantsData() {
        String id = saveHello("Hello")
        Map out = call("run#TenantQuery", [tenantQueryId: id])
        assertTrue(out.ok as boolean, "${out.errors}")
        assertEquals("hi", out.result.summary)
        assertEquals([[name: "a.csv", columns: ["x"], rowCount: 2, previewRows: [[1], [2]]]], out.result.files)
        assertTrue(call("list#TenantQueries", [:]).queries*.tenantQueryId.contains(id))
    }

    @Test
    void previewSendsNothing() {
        String id = saveHello("Hello preview")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", chatSpaceId: "QT_SPACE", emailTo: "ops@example.test"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        assertEquals("0 0 9 * * ?", saved.schedule.cronExpression)
        assertEquals(EDITOR_ID, saved.schedule.ownerUserId)
        assertEquals(1, saved.schedule.recipientCount)
        Map out = call("run#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId])
        assertTrue(out.ok as boolean, "${out.errors}")
        assertEquals("PREVIEW", out.outcome.status)
        assertTrue((out.outcome.message as String).contains("1 email address and the chat space Krewe ops"), out.outcome.message as String)
        assertEquals("hi", out.outcome.result.summary)
        assertEquals(0, posts.size())
    }

    @Test
    void scheduleNeedsThePermission() {
        String id = saveHello("Hello perm")
        assertTrue(ec.user.internalLoginUser("qt.editor2"))
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        Map out = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", emailTo: "ops@example.test"])
        assertFalse(out.ok as boolean)
        assertTrue("${out.errors}".contains("tenant-admin"), "${out.errors}")
    }

    @Test
    void aRemovedMemberStopsTheirSchedule() {
        String id = saveHello("Hello owner")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", chatSpaceId: "QT_SPACE", isActive: true])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", scheduleId).disableAuthz().one()
                .set("nextRunDate", Timestamp.valueOf("2030-01-01 00:00:00")).update()
        def adminRow = ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
                .condition([tenantUserGroupId: KREWE, userId: EDITOR_ID, permissionUserGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID])
                .disableAuthz().useCache(false).one()
        adminRow.set("thruDate", Timestamp.valueOf("2026-05-01 00:00:00")).update()
        try {
            ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: Timestamp.valueOf("2030-01-01 00:01:00")]).call()
            def schedule = ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", scheduleId).disableAuthz().useCache(false).one()
            assertEquals("OWNER_LOST", schedule.lastRunStatus)
            assertTrue((schedule.lastRunMessage as String).contains("no longer an admin"), schedule.lastRunMessage as String)
            assertEquals("N", schedule.isActive)
            assertEquals(0, posts.size())
        } finally {
            adminRow.set("thruDate", null).update()
        }
    }

    @Test
    void anEditorCannotChangeOrDeleteAScheduledQuery() {
        String id = saveHello("Hello scheduled")
        assertTrue(call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", emailTo: "ops@example.test"]).ok as boolean)
        assertTrue(ec.user.internalLoginUser("qt.editor2"))
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        Map save = call("save#TenantQuery", [tenantQueryId: id, queryName: "Hello scheduled", scriptBody: "'changed'"])
        assertTrue("${save.errors}".contains("tenant-admin"), "${save.errors}")
        Map delete = call("delete#TenantQuery", [tenantQueryId: id])
        assertTrue("${delete.errors}".contains("tenant-admin"), "${delete.errors}")
        assertEquals(HELLO, ec.entity.find("jexl.script.UserScript").condition("userScriptId", id).disableAuthz().useCache(false).one().scriptBody)
        // an unscheduled query stays any editor's
        Map other = call("save#TenantQuery", [queryName: "Editor's own", scriptBody: HELLO])
        assertTrue(other.ok as boolean, "${other.errors}")
    }

    @Test
    void aDraftOfASavedQueryRunsAsWritten() {
        String id = saveHello("Hello draft")
        Map out = call("run#TenantQuery", [tenantQueryId: id, scriptBody: "{ 'summary': 'the draft' }"])
        assertTrue(out.ok as boolean, "${out.errors}")
        assertEquals("the draft", out.result.summary)
    }

    @Test
    void aScheduleRefusesAnotherTenantsChatSpace() {
        String id = saveHello("Hello space")
        // direct: a create made while KREWE is active would be stamped KREWE by the tenant stamp
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.TenantChatSpace", [chatSpaceId: "QT_GORJANA_SPACE",
                companyUserGroupId: GORJANA, spaceName: "Theirs", webhookUrl: "https://chat.example.test/g", isActive: "Y"])
        Map out = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", chatSpaceId: "QT_GORJANA_SPACE"])
        assertTrue("${out.errors}".contains("was not found"), "${out.errors}")
    }

    // ---- DAR-BE-449: a schedule that runs when its audit's run is done

    private void audits() {
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "QtPeriod", description: "QtPeriod"])
        insert(ec, "moqui.basic.Enumeration", [enumId: "QT_PER", enumTypeId: "QtPeriod", description: "Month"])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.audit.Audit", [auditId: "QT_AUD_K", companyUserGroupId: KREWE,
                auditCode: "month-close", auditName: "Month close", periodEnumId: "QT_PER"])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.audit.Audit", [auditId: "QT_AUD_G", companyUserGroupId: GORJANA,
                auditCode: "month-close", auditName: "Theirs", periodEnumId: "QT_PER"])
    }

    private def deployment(String scheduleId) {
        return ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", scheduleId).disableAuthz().useCache(false).one()
    }

    @Test
    void aScheduleRunsOnceEachTimeItsAuditsRunIsDone() {
        audits()
        String id = saveHello("Hello after audit")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        assertEquals("QT_AUD_K", saved.schedule.afterAuditId)
        assertEquals("Month close", saved.schedule.afterAuditName)
        assertNull(saved.schedule.cronExpression, "an after-audit schedule shows no cron")
        assertNull(saved.schedule.nextRunDate, "it is not due until the audit's run is done")
        assertEquals(QueryAfterAudit.NEVER_CRON, deployment(scheduleId).cronExpression)
        assertNull(deployment(scheduleId).nextRunDate)

        Timestamp done = Timestamp.valueOf("2026-12-02 10:15:00")
        assertEquals([scheduleId], QueryAfterAudit.fire(ec, KREWE, "QT_AUD_K", "2026-12-02|2026-12", done))
        assertEquals(done, deployment(scheduleId).nextRunDate)
        assertEquals([], QueryAfterAudit.fire(ec, KREWE, "QT_AUD_K", "2026-12-02|2026-12", done), "one run fires it once")
        assertEquals([], QueryAfterAudit.fire(ec, GORJANA, "QT_AUD_K", "2026-12-03|2026-12", done), "only the audit's own tenant fires it")

        // moqui-jexl's own scan runs it (owner, lane and busy checks included), and it is not due again after
        Map scan = ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: done]).call()
        assertEquals(1, scan.ran, "${scan.results}")
        assertEquals(1, posts.size(), "${posts}")
        assertTrue(deployment(scheduleId).nextRunDate == null || deployment(scheduleId).nextRunDate.after(Timestamp.valueOf("2098-01-01 00:00:00")))
        assertEquals(0, ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: done]).call().ran)

        // the next morning's run fires it again; a paused schedule never fires
        assertEquals([scheduleId], QueryAfterAudit.fire(ec, KREWE, "QT_AUD_K", "2026-12-03|2026-12", done))
        assertTrue(call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: false,
                chatSpaceId: "QT_SPACE"]).ok as boolean)
        assertEquals([], QueryAfterAudit.fire(ec, KREWE, "QT_AUD_K", "2026-12-04|2026-12", done))
        assertTrue(QueryAfterAudit.hasSchedules(ec, KREWE, "QT_AUD_K") == false, "a paused schedule does not keep the run update asking")
    }

    @Test
    void anAfterAuditScheduleNeedsTheTenantsOwnAuditAndClearsWhenTimed() {
        audits()
        String id = saveHello("Hello audit choice")
        Map theirs = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_G", chatSpaceId: "QT_SPACE"])
        assertTrue("${theirs.errors}".contains("was not found"), "${theirs.errors}")
        Map both = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", dailyAt: "09:00", chatSpaceId: "QT_SPACE"])
        assertTrue("${both.errors}".contains("either"), "${both.errors}")

        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        Map timed = call("save#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, tenantQueryId: id, dailyAt: "09:00",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(timed.ok as boolean, "${timed.errors}")
        assertNull(timed.schedule.afterAuditId)
        assertEquals("0 0 9 * * ?", timed.schedule.cronExpression)
        assertTrue(timed.schedule.nextRunDate != null)
        assertEquals([], QueryAfterAudit.fire(ec, KREWE, "QT_AUD_K", "2026-12-05|2026-12", Timestamp.valueOf("2026-12-05 10:00:00")))
    }

    @Test
    void anotherTenantsQueryIsUntouchable() {
        assertFalse(call("list#TenantQueries", [:]).queries*.tenantQueryId.contains("QT_GORJANA"))
        Map run = call("run#TenantQuery", [tenantQueryId: "QT_GORJANA"])
        assertTrue("${run.errors}".contains("was not found"), "${run.errors}")
        Map save = call("save#TenantQuery", [tenantQueryId: "QT_GORJANA", queryName: "Mine now", scriptBody: "'x'"])
        assertTrue("${save.errors}".contains("was not found"), "${save.errors}")
        Map schedule = call("save#TenantQuerySchedule", [tenantQueryId: "QT_GORJANA", dailyAt: "09:00", emailTo: "x@example.test"])
        assertTrue("${schedule.errors}".contains("was not found"), "${schedule.errors}")
        Map delete = call("delete#TenantQuery", [tenantQueryId: "QT_GORJANA"])
        assertTrue("${delete.errors}".contains("was not found"), "${delete.errors}")
        assertEquals("Gorjana secret", ec.entity.find("jexl.script.UserScript").condition("userScriptId", "QT_GORJANA").disableAuthz().useCache(false).one().scriptName)
    }

    @Test
    void pinsKeepTheTenantsOwnQueriesInOrder() {
        String a = saveHello("Pinned A")
        String b = saveHello("Pinned B")
        ec.user.setPreference("darpan.queries.pinnedIds.${GORJANA}", '["QT_GORJANA"]')
        Map saved = call("save#TenantQueryPins", [pinnedQueryIds: [b, "NO_SUCH_QUERY", "QT_GORJANA", a, b]])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        assertEquals([b, a], saved.pinnedQueryIds)
        assertEquals([b, a], call("list#TenantQueries", [:]).pinnedQueryIds)
        // pins are kept per tenant: saving Krewe's leaves Gorjana's alone
        assertEquals('["QT_GORJANA"]', ec.user.getPreference("darpan.queries.pinnedIds.${GORJANA}"))
    }

    @Test
    void aDeletedQueryDropsOutOfThePins() {
        String a = saveHello("Pinned gone")
        String b = saveHello("Pinned kept")
        assertTrue(call("save#TenantQueryPins", [pinnedQueryIds: [a, b]]).ok as boolean)
        assertTrue(call("delete#TenantQuery", [tenantQueryId: a]).ok as boolean)
        assertEquals([b], call("list#TenantQueries", [:]).pinnedQueryIds)
    }

    /** DRP-187: /rpc/json's transition (moqui-runtime webroot rpc.xml) begins a transaction around every call, and
     *  moqui-jexl refuses to start a script inside one; the call runs as that request makes it. */
    private Map callInRequestTransaction(String name, Map p) {
        boolean began = ec.transaction.begin(null)
        assertTrue(began, "the test begins the request's transaction")
        try {
            Map out = call(name, p)
            assertTrue(ec.transaction.isTransactionInPlace(), "the request's transaction is back after ${name}")
            return out
        } finally {
            ec.transaction.commit(began)
        }
    }

    @Test
    void aQueryRunsFromInsideTheRequestsTransaction() {
        Map out = callInRequestTransaction("run#TenantQuery", [scriptBody: "{ 'summary': 'hello' }"])
        assertTrue(out.ok as boolean, "${out.errors}")
        assertNull(out.result.error, "${out.result.error}")
        assertEquals("hello", out.result.summary)
    }

    @Test
    void aScheduleSendsFromInsideTheRequestsTransaction() {
        String id = saveHello("Hello in a request")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        Map out = callInRequestTransaction("run#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, send: true])
        assertTrue(out.ok as boolean, "${out.errors}")
        assertTrue(out.outcome.status != "IN_TRANSACTION", "${out.outcome}")
        assertEquals("hi", out.outcome.result?.summary, "${out.outcome}")
        assertEquals(1, posts.size())
    }

    @Test
    void readTextDescribesTheRead() {
        assertEquals("Reads dataset D1, last 30 days, status = B, 2 fields",
                TenantQuerySupport.readText('{"inputs":[{"name":"o","source":"dataset","datasetId":"D1","fields":["id","status"],"where":{"field":"status","op":"equals","value":"B"},"window":{"field":"createdAt","lastDays":30}}]}'))
        assertNull(TenantQuerySupport.readText(null))
    }
}
