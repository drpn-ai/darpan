package darpan.reconciliation.automation

import darpan.facade.auth.PasswordResetSupport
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

/**
 * DRP-196: a run that belongs to an audit's check sends no chat post, no subscriber post and no run email of its own,
 * and its notify-me subscriptions are cleared; a run outside an audit still sends all three.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditCheckRunNotificationTests {

    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String SUBSCRIPTION = "darpan.reconciliation.ReconciliationRunNotifySubscription"
    private static final String TENANT = "KREWE"
    private static final String AUTO = "AUTO_AUDNOTE"
    private static final String SPACE = "CS_AUDNOTE"

    private ExecutionContext ec
    private List<Map> sends
    private List<Map> deliveries
    private int resultSeq = 0

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-check-run-notification")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem {
            insert(AUTOMATION, [automationId: AUTO, automationName: "Daily Order Sync", companyUserGroupId: TENANT,
                    savedRunId: "RS_AUDNOTE", inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                    isActive: "Y", runEmailAddresses: "ap@example.test"])
            insert("darpan.reconciliation.TenantChatSpace", [chatSpaceId: SPACE, companyUserGroupId: TENANT, spaceName: "Ops",
                    webhookUrl: "https://chat.googleapis.com/v1/spaces/X/messages?key=k&token=t", isActive: "Y"])
        }
    }

    @AfterAll
    void cleanup() {
        PasswordResetSupport.resetForTests()
        TenantNotificationSupport.resetDeliveryHook()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void prepare() {
        ec.message.clearErrors()
        sends = []
        deliveries = []
        PasswordResetSupport.sendEmail = { def sendEc, String templateId, String to, Map params ->
            sends << [templateId: templateId, to: to, params: params]
        }
        TenantNotificationSupport.setDeliveryHook { String url, Map payload ->
            deliveries << payload
            return [ok: true, statusCode: 200]
        }
    }

    @Test
    void anAuditCheckRunSendsNothingAndClearsItsSubscriptions() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationExecutionSupport.notifyCompletedRun(ec, [[checkId: "CHK_AUDNOTE"]], resultId, [:], payload(resultId))

        assertEquals(0, deliveries.size(), "no chat or subscriber post: ${deliveries}")
        assertEquals(0, sends.size(), "no run email: ${sends}")
        assertEquals(0, subscriptionCount(resultId), "subscriptions cleared")
    }

    @Test
    void aRunOutsideAnAuditStillNotifiesAsBefore() {
        String resultId = newRunResult()
        subscribe(resultId)

        AutomationExecutionSupport.notifyCompletedRun(ec, [], resultId, [:], payload(resultId) + [chatSpaceId: SPACE])

        assertEquals(1, deliveries.size(), "the chat space and the subscriber share one space, posted once")
        assertEquals(1, sends.size(), "the run email goes")
        assertEquals(0, subscriptionCount(resultId), "subscriptions consumed by the notification")
    }

    private Map payload(String resultId) {
        return [companyUserGroupId: TENANT, reconciliationRunResultId: resultId, automationId: AUTO, runName: "Daily Order Sync",
                savedRunId: "RS_AUDNOTE", file1SystemLabel: "Shopify", file2SystemLabel: "NetSuite", differenceCount: 3,
                onlyInFile1Count: 0, onlyInFile2Count: 3, ruleDifferenceCount: 0, duplicateDifferenceCount: 0, processingWarnings: []]
    }

    private void subscribe(String resultId) {
        asSystem { insert(SUBSCRIPTION, [reconciliationRunResultId: resultId, userId: ec.user.userId, chatSpaceId: SPACE,
                subscribedDate: new java.sql.Timestamp(System.currentTimeMillis())]) }
    }

    private long subscriptionCount(String resultId) {
        return asSystem { ec.entity.find(SUBSCRIPTION).condition("reconciliationRunResultId", resultId).useCache(false).count() } as long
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
