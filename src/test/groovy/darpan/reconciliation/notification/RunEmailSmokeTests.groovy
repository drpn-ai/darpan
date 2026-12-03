package darpan.reconciliation.notification

import darpan.facade.auth.PasswordResetSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.AutomationRunNotifier
import darpan.reconciliation.automation.AutomationRuntimeSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-451 (Aditi 2026-12-03: reconciliation runs can send an email too). Recipients live on the automation, as an
 * audit's run email does, and only a tenant admin sets them. A finished automation run emails them once, beside its chat
 * card; a saved run played by hand sends none; a disabled account is never mailed; another tenant's automation is never read.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class RunEmailSmokeTests {

    private static final String FACADE = "facade.ReconciliationFacadeServices"
    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String MINE = "KREWE"
    private static final String OTHER = "REMAIL_OTHER"
    private static final String AUTO = "AUTO_REMAIL"
    private static final String OTHER_AUTO = "AUTO_REMAIL_OTHER"
    private static final String AUDIT_AUTO = "AUTO_REMAIL_AUDIT"
    private static final String SPACE = "CS_REMAIL"

    private ExecutionContext ec
    private List<Map> sends
    private List<Map> deliveries
    private int resultSeq = 0

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-email")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        asSystem {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            // An account that was turned off still has its address on the automation: it is never mailed.
            insert("moqui.security.UserAccount", [userId: "REMAIL_GONE", username: "remail.gone", emailAddress: "gone@krewe.example",
                    disabled: "Y"])
            insert(AUTOMATION, automation(AUTO, MINE, "Daily Order Sync"))
            insert(AUTOMATION, automation(OTHER_AUTO, OTHER, "Their sync") + [runEmailAddresses: "them@other.example"])
            // An automation an audit's checks run through, with addresses stored as if set before the audit owned it.
            insert(AUTOMATION, automation(AUDIT_AUTO, MINE, "Shipments vs billing") + [runEmailAddresses: "audit@krewe.example"])
            insert("darpan.audit.Audit", [auditId: "REMAIL_AUDIT", companyUserGroupId: MINE, auditCode: "daily-close",
                    auditName: "Daily close", periodEnumId: "AUDP_MONTH"])
            insert("darpan.audit.AuditStatement", [statementId: "REMAIL_R1", companyUserGroupId: MINE, auditId: "REMAIL_AUDIT",
                    statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "Every shipment is billed."])
            insert("darpan.audit.AuditCheck", [checkId: "REMAIL_CHECK", companyUserGroupId: MINE, checkCode: "shipments-vs-billing",
                    label: "Shipments against billing", automationId: AUDIT_AUTO, file1RecordType: "order", file2RecordType: "order"])
            insert("darpan.audit.AuditStatementCheck", [checkId: "REMAIL_CHECK", statementId: "REMAIL_R1", companyUserGroupId: MINE,
                    diffTypes: "MISSING_IN_FILE_2"])
            insert("darpan.reconciliation.TenantChatSpace", [chatSpaceId: SPACE, companyUserGroupId: MINE, spaceName: "Ops",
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
        asSystem {
            ec.entity.find(AUTOMATION).condition("automationId", AUTO).one()
                    .set("runEmailAddresses", "ap@krewe.example, Close@Krewe.example, gone@krewe.example").update()
        }
    }

    @Test
    void aFinishedAutomationRunEmailsItsRecipientsOnceAndNeverADisabledAccount() {
        Map context = runContext(AUTO)
        TenantNotificationSupport.notifyRunCompleted(ec, context)

        assertEquals(1, sends.size(), "${sends}")
        Map sent = sends[0]
        assertEquals(RunEmailSupport.TEMPLATE, sent.templateId)
        assertEquals("ap@krewe.example,close@krewe.example", sent.to)
        List<String> lines = (sent.params as Map).runLines as List<String>
        assertTrue(lines && lines[0].contains("Daily Order Sync"), "${lines}")
        assertTrue(lines.every { !it.startsWith("Tenant: ") && !it.startsWith("Run result: ") }, "the chat card's own lines stay out: ${lines}")
        assertEquals("Daily Order Sync", (sent.params as Map).runName)
        assertFalse((sent.params as Map).quiet as boolean)
        assertTrue(((sent.params as Map).runSubject as String).contains(lines[0]), "${sent.params}")

        // The run is told once: a second notify finds it claimed and sends nothing.
        TenantNotificationSupport.notifyRunCompleted(ec, context)
        assertEquals(1, sends.size())
    }

    @Test
    void theEmailGoesBesideTheChatCard() {
        TenantNotificationSupport.notifyRunCompleted(ec, runContext(AUTO) + [chatSpaceId: SPACE])
        assertEquals(1, deliveries.size(), "the card still goes to the space")
        assertEquals(1, sends.size(), "and the email beside it")
    }

    @Test
    void aSavedRunPlayedByHandSendsNoEmail() {
        Map context = runContext(AUTO)
        context.remove("automationId")
        TenantNotificationSupport.notifyRunCompleted(ec, context)
        assertEquals(0, sends.size())
    }

    @Test
    void anAutomationWithNoRecipientsSendsNothingAndAnotherTenantsIsNeverRead() {
        asSystem { ec.entity.find(AUTOMATION).condition("automationId", AUTO).one().set("runEmailAddresses", null).update() }
        TenantNotificationSupport.notifyRunCompleted(ec, runContext(AUTO))
        // KREWE's run naming the other tenant's automation: its recipients are never read.
        TenantNotificationSupport.notifyRunCompleted(ec, runContext(OTHER_AUTO))
        assertEquals(0, sends.size(), "${sends}")
    }

    // Aditi 2026-12-03: an audit's automation is emailed by its audit (one email per audit run), never per check run.
    @Test
    void anAuditsAutomationIsEmailedByItsAuditNeverByEachCheckRun() {
        TenantNotificationSupport.notifyRunCompleted(ec, runContext(AUDIT_AUTO))
        assertEquals(0, sends.size(), "${sends}")
        assertEquals("AUDIT", RunEmailSupport.sendRun(ec, MINE, AUDIT_AUTO, false) { -> [lines: ["A line"]] }.reason)
    }

    @Test
    void theCardsLinesLoseChatsBoldAndTheirOuterBlanks() {
        assertEquals(["Daily Order Sync finished, but not cleanly.", "", "Details", "Missing from NetSuite: 3"],
                RunEmailSupport.cardLines(["", "Daily Order Sync finished, but not cleanly.", "", "*Details*", "Missing from NetSuite: 3", ""]))
        assertEquals(["a@x.example", "b@y.example"], RunEmailSupport.recipients(" A@x.example; b@y.example,a@x.example, nope"))
        assertEquals(["nope"], RunEmailSupport.notAddresses(["a@x.example", " nope "]))
        assertNull(RunEmailSupport.stored([]))
    }

    @Test
    void anAutomationsRunPayloadNamesItsAutomation() {
        Map payload = AutomationRuntimeSupport.runCompletedPayload([automationId: AUTO, automationName: "Daily Order Sync",
                companyUserGroupId: MINE, savedRunId: "RS_REMAIL"], [:], [:], "RR_X", null, [:], [:])
        assertEquals(AUTO, payload.automationId)
    }

    @Test
    void aQuietDayEmailsItsOneLine() {
        String resultId = newRunResult()
        def automationRow = asSystem { ec.entity.find(AUTOMATION).condition("automationId", AUTO).one() }
        AutomationRunNotifier.notifyQuietDay(ec, automationRow, null, null,
                [childWindowStartDate: Timestamp.valueOf("2026-11-26 08:00:00"), childWindowEndDate: Timestamp.valueOf("2026-11-27 08:00:00")],
                resultId, false)
        assertEquals(1, sends.size(), "${sends}")
        Map params = sends[0].params as Map
        assertTrue(params.quiet as boolean)
        assertEquals(1, (params.runLines as List).size(), "${params}")
        assertTrue(((params.runLines as List)[0] as String).contains("Daily Order Sync"), "${params}")
    }

    @Test
    void onlyATenantAdminSetsWhoGetsTheRunEmail() {
        Map editor = call("set#AutomationRunEmail", [automationId: AUTO, to: ["me@elsewhere.example"]])
        assertTrue(editor.hadError as boolean)
        assertTrue((editor.errorText as String).contains("Only a tenant admin can change who gets Daily Order Sync's run email."),
                editor.errorText as String)
        assertEquals("ap@krewe.example, Close@Krewe.example, gone@krewe.example", stored(AUTO), "nothing written")
        assertFalse((call("get#Automation", [automationId: AUTO]).automation as Map).runEmail.canEdit as boolean)

        Timestamp granted = new Timestamp(System.currentTimeMillis() - 1000)
        asSystem {
            insert("moqui.security.UserGroup", [userGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, description: "Tenant admin"])
            insert(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: MINE, userId: ec.user.userId,
                    permissionUserGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, fromDate: granted])
        }
        try {
            Map bad = call("set#AutomationRunEmail", [automationId: AUTO, to: ["ap@krewe.example", "not-an-address"]])
            assertTrue((bad.errorText as String).contains("Not an email address: not-an-address."), bad.errorText as String)
            assertEquals("ap@krewe.example, Close@Krewe.example, gone@krewe.example", stored(AUTO), "nothing written")

            Map stranger = call("set#AutomationRunEmail", [automationId: OTHER_AUTO, to: ["me@krewe.example"]])
            assertTrue((stranger.errorText as String).contains("was not found"), stranger.errorText as String)
            assertEquals("them@other.example", stored(OTHER_AUTO))

            Map saved = call("set#AutomationRunEmail", [automationId: AUTO, to: ["Close@Krewe.example", "ap@krewe.example", "close@krewe.example"]])
            assertFalse(saved.hadError as boolean, saved.errorText as String)
            assertEquals([to: ["close@krewe.example", "ap@krewe.example"], canEdit: true], saved.runEmail)
            assertEquals("close@krewe.example, ap@krewe.example", stored(AUTO))
            assertEquals([to: ["close@krewe.example", "ap@krewe.example"], canEdit: true],
                    (call("get#Automation", [automationId: AUTO]).automation as Map).runEmail)

            // Recorded: who changed it, and from what to what.
            List<Map> trail = asSystem {
                ec.entity.find("moqui.entity.EntityAuditLog").condition("changedEntityName", AUTOMATION)
                        .condition("pkPrimaryValue", AUTO).condition("changedFieldName", "runEmailAddresses").list()*.getMap()
            } as List<Map>
            assertTrue(trail.any { it.changedByUserId == ec.user.userId && it.newValueText == "close@krewe.example, ap@krewe.example" }, "${trail}")

            assertFalse(call("set#AutomationRunEmail", [automationId: AUTO, to: []]).hadError as boolean)
            assertNull(stored(AUTO), "an empty list sends none")

            // An audit's automation: the audit sends its run email, so its recipients are set there.
            Map audited = call("set#AutomationRunEmail", [automationId: AUDIT_AUTO, to: ["me@krewe.example"]])
            assertTrue(audited.hadError as boolean)
            assertTrue((audited.errorText as String).contains("Shipments vs billing runs audit Daily close's checks, so the audit " +
                    "sends its run email: set who gets it in the audit's settings."), audited.errorText as String)
            assertEquals("audit@krewe.example", stored(AUDIT_AUTO), "nothing written")
        } finally {
            asSystem {
                ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).condition("tenantUserGroupId", MINE)
                        .condition("permissionUserGroupId", TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID).deleteAll()
            }
        }
    }

    private Map automation(String id, String tenant, String name) {
        return [automationId: id, automationName: name, companyUserGroupId: tenant, savedRunId: "RS_REMAIL",
                inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE, isActive: "Y"]
    }

    private Map runContext(String automationId) {
        return [companyUserGroupId: MINE, reconciliationRunResultId: newRunResult(), automationId: automationId, runName: "Daily Order Sync",
                savedRunId: "RS_REMAIL", file1SystemLabel: "Shopify", file2SystemLabel: "NetSuite", differenceCount: 3,
                onlyInFile1Count: 0, onlyInFile2Count: 3, ruleDifferenceCount: 0, duplicateDifferenceCount: 0, processingWarnings: []]
    }

    private String newRunResult() {
        String id = "RR_REMAIL_${++resultSeq}".toString()
        asSystem { insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: id, savedRunId: "RS_REMAIL",
                companyUserGroupId: MINE]) }
        return id
    }

    private String stored(String automationId) {
        return asSystem { ec.entity.find(AUTOMATION).condition("automationId", automationId).useCache(false).one()?.runEmailAddresses } as String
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

    private Map call(String verbNoun, Map params) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }
}
