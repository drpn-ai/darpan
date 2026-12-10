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
import org.moqui.jexl.script.ScriptBodyStore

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
        // DAR-UI-181: people the schedule popup offers. A KREWE member with a name and a capitalised address, one with no
        // name, a disabled one, one whose membership ended, and a member of GORJANA.
        person("QT_MIA", "Mia Member", "Mia@Krewe.example", KREWE, null, "N")
        person("QT_NONAME", null, "noname@krewe.example", KREWE, null, "N")
        person("QT_OFF", "Off Person", "off@krewe.example", KREWE, null, "Y")
        person("QT_GONE", "Gone Person", "gone@krewe.example", KREWE, Timestamp.valueOf("2026-05-01 00:00:00"), "N")
        person("QT_GUS", "Gus Gorjana", "gus@gorjana.example", GORJANA, null, "N")
    }

    private void person(String userId, String name, String email, String tenant, Timestamp thruDate, String disabled) {
        insert(ec, "moqui.security.UserAccount", [userId: userId, username: userId.toLowerCase(), userFullName: name,
                emailAddress: email, currentPassword: "", disabled: disabled])
        insert(ec, "moqui.security.UserGroupMember", [userGroupId: tenant, userId: userId, fromDate: FROM_DATE, thruDate: thruDate])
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
        assertEquals([[name: "a.csv", columns: ["x"], rowCount: 2, rows: [[1], [2]]]], out.result.files)
        assertTrue(call("list#TenantQueries", [:]).queries*.tenantQueryId.contains(id))
    }

    @Test
    void anInsightLongerThanTheOldColumnSavesListsRunsAndLeavesNoFileWhenDeleted() {
        // DAR-BE-466: Gorjana's HotWax report (5,897 characters) was refused by SCRIPT_BODY VARCHAR(4095) on prod
        String body = "var n = 0;\n" + ("n = n + 1; // a comment long enough to carry the insight past the old column's cap\n" * 90) +
                "{ 'summary': 'n ' + n, 'files': [ { 'name': 'n.csv', 'columns': ['n'], 'rows': [[n]] } ] }"
        assertTrue(body.length() > 6_000)
        Map saved = call("save#TenantQuery", [queryName: "Long report", scriptBody: body])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String id = saved.query.tenantQueryId
        assertEquals(body, saved.query.scriptBody, "the saved insight answers with its whole text")
        def row = ec.entity.find("jexl.script.UserScript").condition("userScriptId", id).disableAuthz().useCache(false).one()
        assertEquals([null, ScriptBodyStore.locationFor(id)], [row.scriptBody, row.scriptLocation], "the text is in its file, not the column")

        assertEquals(body, (call("list#TenantQueries", [:]).queries as List<Map>).find { it.tenantQueryId == id }?.scriptBody)
        assertFalse(TenantQuerySupport.listQueries(ec, GORJANA)*.tenantQueryId.contains(id), "another tenant never lists it")
        Map ran = call("run#TenantQuery", [tenantQueryId: id])
        assertTrue(ran.ok as boolean, "${ran.errors} ${ran.result?.error}")
        assertEquals("n 90", ran.result.summary)

        assertTrue(call("delete#TenantQuery", [tenantQueryId: id]).ok as boolean)
        assertFalse(ec.resource.getLocationReference(ScriptBodyStore.locationFor(id)).exists, "its file and versions go with it")
    }

    @Test
    void aPlayGivesEveryRowNotAPreview() {
        // DAR-UI-188: the page shows and downloads the entire result; 20 was the old preview's cap
        String body = 'var rows = [...]; for (var i : 1..45) { fn:push(rows, [i]); } ' +
                '{ "summary": "45", "files": [ { "name": "all", "columns": ["n"], "rows": rows } ] }'
        Map out = call("run#TenantQuery", [scriptBody: body])
        assertTrue(out.ok as boolean, "${out.errors} ${out.result?.error}")
        assertEquals(1, ((List) out.result.files).size(), "${out.result}")
        Map file = (Map) ((List) out.result.files)[0]
        assertEquals(45, file.rowCount)
        assertEquals((1..45).collect { [it] }, file.rows)
        assertFalse(file.containsKey("previewRows"))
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

    // DAR-UI-181: the schedule popup's people picker. Other people's addresses, so only who may save a schedule sees them.
    private Map members() {
        Map out = ec.service.sync().name("facade.SettingsFacadeServices.list#TenantMembers").call()
        ec.message.clearErrors()
        return out
    }

    @Test
    void aTenantAdminSeesTheTenantsCurrentMembersByNameAndAddress() {
        Map out = members()
        assertTrue(out.ok as boolean, "${out.errors}")
        List<Map> people = out.members as List<Map>
        assertTrue(people.contains([name: "Mia Member", email: "mia@krewe.example"]), "lowercased, with the name: ${people}")
        assertTrue(people.contains([name: null, email: "noname@krewe.example"]), "a member with no name still offered: ${people}")
        List emails = people*.email
        assertFalse(emails.contains("off@krewe.example"), "a disabled account is never offered")
        assertFalse(emails.contains("gone@krewe.example"), "an ended membership is not offered")
        assertFalse(emails.contains("gus@gorjana.example"), "another tenant's member leaked: ${emails}")
        assertEquals(emails.unique(false), emails, "each address once")
    }

    @Test
    void anEditorWhoCannotScheduleSeesNoMembers() {
        assertTrue(ec.user.internalLoginUser("qt.editor2"))
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        Map out = members()
        assertFalse(out.ok as boolean)
        assertTrue("${out.errors}".contains("tenant-admin"), "${out.errors}")
        assertFalse(out.members as boolean, "an editor got the tenant's addresses: ${out.members}")
    }

    @Test
    void aScheduleRefusesAnAddressThatIsNotOne() {
        String id = saveHello("Hello bad address")
        Map out = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", emailTo: "ops@example.test", emailCc: "finance"])
        assertFalse(out.ok as boolean, "saved with a cc of 'finance'")
        assertTrue("${out.errors}".contains("finance is not an email address."), "${out.errors}")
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
        assertEquals(HELLO, ScriptBodyStore.read(ec, ec.entity.find("jexl.script.UserScript").condition("userScriptId", id).disableAuthz().useCache(false).one()))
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
        assertEquals(QueryAfterRun.NEVER_CRON, deployment(scheduleId).cronExpression)
        assertNull(deployment(scheduleId).nextRunDate)

        Timestamp done = Timestamp.valueOf("2026-12-02 10:15:00")
        assertEquals([scheduleId], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-02|2026-12", done))
        assertEquals(done, deployment(scheduleId).nextRunDate)
        assertEquals([], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-02|2026-12", done), "one run fires it once")
        assertEquals([], QueryAfterRun.fire(ec, GORJANA, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-03|2026-12", done), "only the audit's own tenant fires it")

        // moqui-jexl's own scan runs it (owner, lane and busy checks included), and it is not due again after
        Map scan = ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: done]).call()
        assertEquals(1, scan.ran, "${scan.results}")
        assertEquals(1, posts.size(), "${posts}")
        assertTrue(deployment(scheduleId).nextRunDate == null || deployment(scheduleId).nextRunDate.after(Timestamp.valueOf("2098-01-01 00:00:00")))
        assertEquals(0, ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: done]).call().ran)

        // the next morning's run fires it again; a paused schedule never fires
        assertEquals([scheduleId], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-03|2026-12", done))
        assertTrue(call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: false,
                chatSpaceId: "QT_SPACE"]).ok as boolean)
        assertEquals([], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-04|2026-12", done))
        assertTrue(QueryAfterRun.hasSchedules(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K") == false, "a paused schedule does not keep the run update asking")
    }

    @Test
    void anAfterAuditScheduleNeedsTheTenantsOwnAuditAndClearsWhenTimed() {
        audits()
        String id = saveHello("Hello audit choice")
        Map theirs = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_G", chatSpaceId: "QT_SPACE"])
        assertTrue("${theirs.errors}".contains("was not found"), "${theirs.errors}")
        Map both = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", dailyAt: "09:00", chatSpaceId: "QT_SPACE"])
        assertTrue("${both.errors}".contains("choose one"), "${both.errors}")

        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        Map timed = call("save#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, tenantQueryId: id, dailyAt: "09:00",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(timed.ok as boolean, "${timed.errors}")
        assertNull(timed.schedule.afterAuditId)
        assertEquals("0 0 9 * * ?", timed.schedule.cronExpression)
        assertTrue(timed.schedule.nextRunDate != null)
        assertEquals([], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-05|2026-12", Timestamp.valueOf("2026-12-05 10:00:00")))
    }

    // ---- DAR-BE-463: an after-run schedule held to one weekday

    @Test
    void anAfterAuditScheduleHeldToADayFiresOnlyAfterThatDaysRun() {
        audits()
        String id = saveHello("Hello on Saturdays")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", afterRunDay: "sat", isActive: true,
                chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        assertEquals("SAT", saved.schedule.afterRunDay)
        assertEquals("SAT", deployment(scheduleId).afterRunDay)

        // Friday's run leaves it alone and unstamped; Saturday's fires it once (noon: the same day in any zone the tenant has)
        assertEquals([], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-04|2026-12", Timestamp.valueOf("2026-12-04 12:00:00")))
        assertNull(deployment(scheduleId).nextRunDate)
        assertNull(deployment(scheduleId).lastAuditRunStamp, "another day's run is not claimed")
        Timestamp saturday = Timestamp.valueOf("2026-12-05 12:00:00")
        assertEquals("Saturdays after Month close", TenantQuerySupport.chatRoutes(ec, KREWE).find { it.sourceId == scheduleId }?.when)
        assertEquals([scheduleId], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-05|2026-12", saturday))
        assertEquals(saturday, deployment(scheduleId).nextRunDate)
        assertEquals([], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-05|2026-12", saturday), "one run fires it once")

        // several days: Monday's run fires it too, and the routes name both
        Map twoDays = call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, afterAuditId: "QT_AUD_K", afterRunDay: "SAT,MON",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(twoDays.ok as boolean, "${twoDays.errors}")
        assertEquals("MON,SAT", twoDays.schedule.afterRunDay)
        assertEquals("Mondays and Saturdays after Month close", TenantQuerySupport.chatRoutes(ec, KREWE).find { it.sourceId == scheduleId }?.when)
        assertEquals([scheduleId], QueryAfterRun.fire(ec, KREWE, QueryAfterRun.AUDIT, "QT_AUD_K", "2026-12-07|2026-12", Timestamp.valueOf("2026-12-07 12:00:00")))

        // the popup's recipients-only save keeps the day with the trigger; a save naming the trigger without a day clears it
        Map kept = call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, emailTo: "ops@example.test", isActive: true])
        assertTrue(kept.ok as boolean, "${kept.errors}")
        assertEquals(["QT_AUD_K", "MON,SAT"], [kept.schedule.afterAuditId, kept.schedule.afterRunDay])
        Map everyRun = call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: true,
                chatSpaceId: "QT_SPACE"])
        assertTrue(everyRun.ok as boolean, "${everyRun.errors}")
        assertNull(everyRun.schedule.afterRunDay)
        assertNull(deployment(scheduleId).afterRunDay)
    }

    @Test
    void aDayGoesOnlyWithAnAfterRunTriggerAndMustBeAWeekday() {
        audits()
        String id = saveHello("Hello bad day")
        Map timed = call("save#TenantQuerySchedule", [tenantQueryId: id, dailyAt: "09:00", afterRunDay: "SAT", chatSpaceId: "QT_SPACE"])
        assertTrue(timed.ok as boolean, "${timed.errors}")
        assertNull(timed.schedule.afterRunDay, "a time trigger drops the day")
        Map funday = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", afterRunDay: "FUNDAY", chatSpaceId: "QT_SPACE"])
        assertTrue("${funday.errors}".contains("not a day"), "${funday.errors}")

        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", afterRunDay: "SAT", isActive: true,
                chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        Map nowTimed = call("save#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, tenantQueryId: id, dailyAt: "09:00",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(nowTimed.ok as boolean, "${nowTimed.errors}")
        assertNull(nowTimed.schedule.afterRunDay, "a timed schedule keeps no day")
        // a time held to a day is its weekly cron, and the chat routes name the day
        Map weekly = call("save#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, tenantQueryId: id, cronExpression: "0 0 9 ? * SAT",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(weekly.ok as boolean, "${weekly.errors}")
        assertEquals("0 0 9 ? * SAT", weekly.schedule.cronExpression)
        assertEquals("Saturdays 09:00", TenantQuerySupport.chatRoutes(ec, KREWE).find { it.sourceId == saved.schedule.scheduleId }?.when)
        Map days = call("save#TenantQuerySchedule", [scheduleId: saved.schedule.scheduleId, tenantQueryId: id, cronExpression: "0 0 9 ? * MON,WED,FRI",
                isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(days.ok as boolean, "${days.errors}")
        assertEquals("Mondays, Wednesdays and Fridays 09:00", TenantQuerySupport.chatRoutes(ec, KREWE).find { it.sourceId == saved.schedule.scheduleId }?.when)
        assertNull(deployment(saved.schedule.scheduleId as String).afterRunDay)
    }

    // ---- DAR-BE-452: a save changes when a schedule runs only when it says when

    @Test
    void aSaveThatSendsNoTriggerKeepsTheStoredAfterAudit() {
        audits()
        String id = saveHello("Hello kept trigger")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAuditId: "QT_AUD_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        // the schedule popup's save: recipients and on/off only
        Map resaved = call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, emailTo: "ops@example.test", isActive: true])
        assertTrue(resaved.ok as boolean, "${resaved.errors}")
        assertEquals("QT_AUD_K", resaved.schedule.afterAuditId, "the stored after-audit trigger stays")
        assertEquals("QT_AUD_K", deployment(scheduleId).afterAuditId)
        assertEquals(QueryAfterRun.NEVER_CRON, deployment(scheduleId).cronExpression)
        assertNull(resaved.schedule.cronExpression)
        assertEquals("ops@example.test", resaved.schedule.emailTo)
    }

    @Test
    void aSaveSwitchesTheTriggerOnlyToTheOneItSends() {
        audits()
        automations()
        String id = saveHello("Hello trigger switch")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAutomationId: "QT_AUTO_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        Closure<Map> save = { Map p -> Map out = this.call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, isActive: true,
                chatSpaceId: "QT_SPACE"] + p); assertTrue(out.ok as boolean, "${p}: ${out.errors}"); out.schedule as Map }

        // a pending fire survives a save that keeps the trigger
        assertEquals([scheduleId], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_1", "AUT_STAT_SUCCESS")))
        Timestamp pending = deployment(scheduleId).nextRunDate
        assertTrue(pending != null)
        Map kept = save([emailTo: "ops@example.test"])
        assertEquals(["QT_AUTO_K", null, null], [kept.afterAutomationId, kept.afterAuditId, kept.cronExpression])
        assertEquals(pending, deployment(scheduleId).nextRunDate, "the run that already made it due still sends")

        Map afterAudit = save([afterAuditId: "QT_AUD_K"])
        assertEquals(["QT_AUD_K", null, null], [afterAudit.afterAuditId, afterAudit.afterAutomationId, afterAudit.cronExpression])
        assertNull(deployment(scheduleId).nextRunDate, "a new trigger is not due until its run ends")
        Map timed = save([dailyAt: "09:00"])
        assertEquals([null, null, "0 0 9 * * ?"], [timed.afterAuditId, timed.afterAutomationId, timed.cronExpression])
        Map keptTime = save([emailTo: "ops@example.test"])
        assertEquals([null, null, "0 0 9 * * ?"], [keptTime.afterAuditId, keptTime.afterAutomationId, keptTime.cronExpression])
        Map afterAutomation = save([afterAutomationId: "QT_AUTO_K"])
        assertEquals(["QT_AUTO_K", null, null], [afterAutomation.afterAutomationId, afterAutomation.afterAuditId, afterAutomation.cronExpression])
        assertEquals(QueryAfterRun.NEVER_CRON, deployment(scheduleId).cronExpression)

        Map fresh = call("save#TenantQuerySchedule", [tenantQueryId: id, chatSpaceId: "QT_SPACE"])
        assertTrue("${fresh.errors}".contains("Choose when"), "a new schedule still needs a trigger: ${fresh.errors}")
    }

    // ---- DAR-BE-452: a schedule that runs each time its automation's run ends complete

    private void automations() {
        if (ec.entity.find("moqui.basic.Enumeration").condition("enumId", "AUT_IN_API_RANGE").disableAuthz().useCache(false).one() == null) {
            ec.entity.makeDataLoader().location("component://darpan/data/AutomationSeedData.xml").dummyFks(true).load()
        }
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: "QT_AUTO_K",
                automationName: "Returns daily", companyUserGroupId: KREWE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "QT_SR"])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: "QT_AUTO_G",
                automationName: "Theirs", companyUserGroupId: GORJANA, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "QT_SR"])
    }

    private static Map kreweAutomation() {
        return [automationId: "QT_AUTO_K", companyUserGroupId: KREWE]
    }

    private static Map runOf(String executionId, String status) {
        return [automationId: "QT_AUTO_K", executionResults: [[automationExecutionId: executionId, statusEnumId: status]]]
    }

    @Test
    void aScheduleRunsOnceEachTimeItsAutomationsRunEndsComplete() {
        automations()
        String id = saveHello("Hello after automation")
        Map saved = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAutomationId: "QT_AUTO_K", isActive: true, chatSpaceId: "QT_SPACE"])
        assertTrue(saved.ok as boolean, "${saved.errors}")
        String scheduleId = saved.schedule.scheduleId
        assertEquals("QT_AUTO_K", saved.schedule.afterAutomationId)
        assertEquals("Returns daily", saved.schedule.afterAutomationName)
        assertNull(saved.schedule.afterAuditId)
        assertNull(saved.schedule.cronExpression, "an after-automation schedule shows no cron")
        assertNull(saved.schedule.nextRunDate, "it is not due until the automation's run ends")
        assertEquals(QueryAfterRun.NEVER_CRON, deployment(scheduleId).cronExpression)
        assertTrue(QueryAfterRun.hasSchedules(ec, KREWE, QueryAfterRun.AUTOMATION, "QT_AUTO_K"))
        assertEquals("After Returns daily", TenantQuerySupport.chatRoutes(ec, KREWE).find { it.sourceId == scheduleId }?.when)

        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_F", "AUT_STAT_FAILED")), "a failed run")
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_C", "AUT_STAT_CANCELLED")), "a cancelled run")
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], null), "a run that threw")
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [auditVerifyKeys: ["K1"]], runOf("QT_EX_V", "AUT_STAT_SUCCESS")),
                "re-checking one finding is not a run")
        assertNull(deployment(scheduleId).nextRunDate)
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, [automationId: "QT_AUTO_K", companyUserGroupId: GORJANA], [:],
                runOf("QT_EX_G", "AUT_STAT_SUCCESS")), "only the automation's own tenant fires it")

        assertEquals([scheduleId], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_1", "AUT_STAT_SUCCESS")))
        Timestamp due = deployment(scheduleId).nextRunDate
        assertTrue(due != null, "the complete run made it due")
        assertEquals("AE:QT_EX_1", deployment(scheduleId).lastAuditRunStamp)
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_1", "AUT_STAT_SUCCESS")), "one run fires it once")

        // moqui-jexl's own scan runs it, and it is not due again after
        Map scan = ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: due]).call()
        assertEquals(1, scan.ran, "${scan.results}")
        assertEquals(1, posts.size(), "${posts}")
        assertEquals(0, ec.service.sync().name("moqui.jexl.ScriptServices.run#DueUserScriptDeployments").parameters([nowTimestamp: due]).call().ran)

        assertEquals([scheduleId], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_2", "AUT_STAT_NO_DATA")),
                "the next run fires it again, a run that found no data included")
        assertTrue(call("save#TenantQuerySchedule", [scheduleId: scheduleId, tenantQueryId: id, isActive: false, chatSpaceId: "QT_SPACE"]).ok as boolean)
        assertEquals([], QueryAfterRun.afterAutomationRun(ec, kreweAutomation(), [:], runOf("QT_EX_3", "AUT_STAT_SUCCESS")), "a paused schedule never fires")
        assertEquals("QT_AUTO_K", deployment(scheduleId).afterAutomationId, "pausing kept the trigger")
    }

    @Test
    void anAfterAutomationScheduleNeedsTheTenantsOwnAutomationAndOneTrigger() {
        audits()
        automations()
        String id = saveHello("Hello automation choice")
        Map theirs = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAutomationId: "QT_AUTO_G", chatSpaceId: "QT_SPACE"])
        assertTrue("${theirs.errors}".contains("Routine 'QT_AUTO_G' was not found"), "${theirs.errors}")
        Map missing = call("save#TenantQuerySchedule", [tenantQueryId: id, afterAutomationId: "QT_NO_SUCH", chatSpaceId: "QT_SPACE"])
        assertTrue("${missing.errors}".contains("was not found"), "${missing.errors}")
        [[afterAuditId: "QT_AUD_K"], [dailyAt: "09:00"], [cronExpression: "0 0 9 * * ?"]].each { Map other ->
            Map both = this.call("save#TenantQuerySchedule", [tenantQueryId: id, afterAutomationId: "QT_AUTO_K", chatSpaceId: "QT_SPACE"] + other)
            assertTrue("${both.errors}".contains("choose one"), "${other}: ${both.errors}")
        }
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
