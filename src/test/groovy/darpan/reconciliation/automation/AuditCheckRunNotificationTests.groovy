package darpan.reconciliation.automation

import darpan.agent.RunTriageSupport
import darpan.config.DarpanSettings
import darpan.facade.auth.PasswordResetSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.notification.TenantNotificationSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DRP-196 (Aditi 2026-12-04, "audit notifications are all encompassing"): a run of an audit's check tells no chat space, no
 * notify-me subscriber and no run email, on any outcome (completed, run error, quiet day); its audit's run update does. Darpan
 * still hears: a completed run's warnings go to the alerts room, a run error's card to the error space. A run outside an
 * audit is told as before.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditCheckRunNotificationTests {

    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String SUBSCRIPTION = "darpan.reconciliation.ReconciliationRunNotifySubscription"
    private static final String TENANT = "KREWE"
    private static final String AUDIT_AUTO = "AUTO_AUDNOTE"
    private static final String PLAIN_AUTO = "AUTO_AUDNOTE_PLAIN"
    private static final String SPACE = "CS_AUDNOTE"
    private static final String WARNING = "Shopify exchange sweep failed: connection reset"

    private ExecutionContext ec
    private List<Map> sends
    private List<Map> deliveries
    private List<String> alerts
    private List<Map> cards
    private int resultSeq = 0

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-check-run-notification")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem {
            insert("darpan.reconciliation.TenantChatSpace", [chatSpaceId: SPACE, companyUserGroupId: TENANT, spaceName: "Ops",
                    webhookUrl: "https://chat.googleapis.com/v1/spaces/X/messages?key=k&token=t", isActive: "Y"])
            [AUDIT_AUTO, PLAIN_AUTO].each { String automationId ->
                insert(AUTOMATION, [automationId: automationId, automationName: "Daily Order Sync", companyUserGroupId: TENANT,
                        savedRunId: "RS_AUDNOTE", inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                        isActive: "Y", chatSpaceId: SPACE, runEmailAddresses: "ap@example.test"])
            }
            // AUDIT_AUTO runs a check that a statement tests, so it feeds the audit (AuditAutomationSupport.checksFor).
            insert("darpan.audit.Audit", [auditId: "AUD_AUDNOTE", companyUserGroupId: TENANT, auditCode: "month-close-audnote",
                    auditName: "Month close", periodEnumId: "AUDP_MONTH"])
            insert("darpan.audit.AuditStatement", [statementId: "ST_AUDNOTE", companyUserGroupId: TENANT, auditId: "AUD_AUDNOTE",
                    statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                    statementText: "Every Shopify order reaches NetSuite."])
            insert("darpan.audit.AuditCheck", [checkId: "CHK_AUDNOTE", companyUserGroupId: TENANT, checkCode: "orders-in-sync",
                    label: "Orders in sync", automationId: AUDIT_AUTO, file1RecordType: "order", file2RecordType: "order"])
            insert("darpan.audit.AuditStatementCheck", [statementId: "ST_AUDNOTE", checkId: "CHK_AUDNOTE", companyUserGroupId: TENANT,
                    diffTypes: "MISSING_IN_FILE_2"])
        }
    }

    @AfterAll
    void cleanup() {
        PasswordResetSupport.resetForTests()
        TenantNotificationSupport.resetDeliveryHook()
        ErrorChatSupport.resetForTests()
        DarpanSettings.resetForTests()
        AutomationRunNotifier.resetForTests()
        RunTriageSupport.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void prepare() {
        ec.message.clearErrors()
        sends = []
        deliveries = []
        alerts = []
        cards = []
        PasswordResetSupport.sendEmail = { def sendEc, String templateId, String to, Map params ->
            sends << [templateId: templateId, to: to, params: params]
        }
        TenantNotificationSupport.setDeliveryHook { String url, Map payload ->
            deliveries << payload
            return [ok: true, statusCode: 200]
        }
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(ErrorChatSupport.WEBHOOK_SETTING): [settingValue: "https://chat.googleapis.com/v1/spaces/ALERTS/messages"]] as Map<String, Map> }
        ErrorChatSupport.postHook = { String url, Map payload -> alerts << (payload.text as String); return [ok: true, statusCode: 200] }
        AutomationRunNotifier.errorCardPoster = { def postEc, Map event -> cards << event }
    }

    @Test
    void anAuditCheckRunTellsNoClientButItsWarningsStillReachDarpan() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationExecutionSupport.notifyRunCompletedWithStage(ec, resultId, [:], payload(resultId), false)

        assertEquals(0, deliveries.size(), "no chat or subscriber post: ${deliveries}")
        assertEquals(0, sends.size(), "no run email: ${sends}")
        assertEquals(0, subscriptionCount(resultId), "subscriptions cleared")
        assertEquals(1, alerts.size(), "the warning goes to Darpan's alerts room once: ${alerts}")
        assertTrue(alerts[0].contains(WARNING), alerts[0])
        assertTrue(notified(resultId), "the run is claimed, so nothing tells it again")
    }

    @Test
    void aRunOutsideAnAuditStillNotifiesAsBefore() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationExecutionSupport.notifyRunCompletedWithStage(ec, resultId, [:], payload(resultId) + [chatSpaceId: SPACE, automationId: PLAIN_AUTO])

        assertEquals(1, deliveries.size(), "the chat space and the subscriber share one space, posted once")
        assertEquals(1, sends.size(), "the run email goes")
        assertEquals(0, subscriptionCount(resultId), "subscriptions consumed by the notification")
        assertEquals(1, alerts.size(), "the warning goes to Darpan's alerts room as well: ${alerts}")
    }

    /**
     * DAR-OPS-034 (A7): the in-run triage is handed off only once the notice has gone and the NOTIFY step is closed, on every
     * run that notifies (an audit check's too), and the hand-off is the async seam: the notice never waits for the model.
     */
    @Test
    void noticeNotDelayed() {
        List<Map> handedOff = []
        RunTriageSupport.dispatcher = { def e, Map params ->
            handedOff << [params: params, deliveries: deliveries.size(), sends: sends.size(), notifyStep: notifyStepStatus(params.runResultId as String)]
        }
        try {
            String plain = newRunResult()
            subscribe(plain)
            AutomationExecutionSupport.notifyRunCompletedWithStage(ec, plain, [:], payload(plain) + [chatSpaceId: SPACE, automationId: PLAIN_AUTO])
            String audit = newRunResult()
            AutomationExecutionSupport.notifyRunCompletedWithStage(ec, audit, [:], payload(audit), false)

            assertEquals([[companyUserGroupId: TENANT, runResultId: plain], [companyUserGroupId: TENANT, runResultId: audit]], handedOff*.params)
            assertEquals(1, handedOff[0].deliveries, "the chat post went before the triage was handed off")
            assertEquals(1, handedOff[0].sends, "and the run email")
            handedOff.each { assertEquals("AUT_STAT_SUCCESS", it.notifyStep, "NOTIFY was closed before the hand-off: ${it}") }
        } finally {
            RunTriageSupport.resetForTests()
        }
    }

    @Test
    void anAuditCheckRunErrorPostsItsCardAndTellsNoSubscriber() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationRunNotifier.notifyRunError(ec, automation(AUDIT_AUTO), failedExecution(), resultId, "Compare scope SCOPE_X was not found")

        assertEquals(["orders-in-sync"], cards*.checkId, "Darpan's error card, one per check")
        assertEquals(0, deliveries.size(), "no neutral line to the subscriber: ${deliveries}")
        assertEquals(0, subscriptionCount(resultId), "subscriptions cleared")
    }

    @Test
    void aRunErrorOutsideAnAuditStillTellsItsSubscriber() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationRunNotifier.notifyRunError(ec, automation(PLAIN_AUTO), failedExecution(), resultId, "Compare scope SCOPE_X was not found")

        assertEquals(1, cards.size(), "Darpan's error card")
        assertEquals(1, deliveries.size(), "the subscriber gets the neutral line: ${deliveries}")
        assertEquals(0, subscriptionCount(resultId), "subscriptions consumed by the line")
    }

    @Test
    void anAuditCheckQuietDayTellsNobodyAndAPlainOneStillIsAQuietDay() {
        Map empty = [recordCount: 0, readCount: 0]
        assertNull(AutomationNoDataJudge.noDataNotice(null, null, empty, empty, [:], false, true),
                "an audit check's quiet day: its audit's run update tells")
        assertEquals(AutomationNoDataJudge.NOTICE_QUIET_DAY, AutomationNoDataJudge.noDataNotice(null, null, empty, empty, [:], false))
        assertEquals(AutomationNoDataJudge.NOTICE_RUN_ERROR, AutomationNoDataJudge.noDataNotice("ONE_SIDE_EMPTY", null, empty, empty, [:], false, true),
                "a did-not-run window is still a run error (Darpan's card)")
    }

    private Map payload(String resultId) {
        return [companyUserGroupId: TENANT, reconciliationRunResultId: resultId, automationId: AUDIT_AUTO, runName: "Daily Order Sync",
                savedRunId: "RS_AUDNOTE", file1SystemLabel: "Shopify", file2SystemLabel: "NetSuite", differenceCount: 3,
                onlyInFile1Count: 0, onlyInFile2Count: 3, ruleDifferenceCount: 0, duplicateDifferenceCount: 0, processingWarnings: [WARNING]]
    }

    private static Map failedExecution() {
        return [automationExecutionId: "EXEC_AUDNOTE", statusEnumId: AutomationExecutionSupport.STATUS_FAILED,
                scheduledDate: new java.sql.Timestamp(System.currentTimeMillis()), triggerType: "scheduled"]
    }

    private Object automation(String automationId) {
        return asSystem { ec.entity.find(AUTOMATION).condition("automationId", automationId).useCache(false).one() }
    }

    private void subscribe(String resultId) {
        asSystem { insert(SUBSCRIPTION, [reconciliationRunResultId: resultId, userId: ec.user.userId, chatSpaceId: SPACE,
                subscribedDate: new java.sql.Timestamp(System.currentTimeMillis())]) }
    }

    private long subscriptionCount(String resultId) {
        return asSystem { ec.entity.find(SUBSCRIPTION).condition("reconciliationRunResultId", resultId).useCache(false).count() } as long
    }

    private boolean notified(String resultId) {
        return asSystem { ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("reconciliationRunResultId", resultId)
                .useCache(false).one()?.get("notifiedDate") != null } as boolean
    }

    private String notifyStepStatus(String resultId) {
        return asSystem { ec.entity.find("darpan.reconciliation.ReconciliationRunStep").condition("reconciliationRunResultId", resultId)
                .condition("stageCode", "NOTIFY").useCache(false).list().find()?.get("statusEnumId") } as String
    }

    private String newRunResult() {
        String id = "RR_AUDNOTE_${++resultSeq}".toString()
        asSystem { insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: id, savedRunId: "RS_AUDNOTE",
                companyUserGroupId: TENANT]) }
        return id
    }

    private Object asSystem(Closure body) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            return body.call()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }
}
