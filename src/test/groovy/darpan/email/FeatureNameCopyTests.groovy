package darpan.email

import darpan.agent.pipeline.AuditChangeLevers
import darpan.facade.reconciliation.AutomationSaveSupport
import darpan.query.QueryDelivery
import darpan.query.TenantQuerySupport
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/** DAR-UI-184: the emails name the features as the app does: an insight's answer, a routine's run. */
class FeatureNameCopyTests {
    private static Map<String, String> blocks(String file) {
        def root = new groovy.xml.XmlSlurper().parse(new File("data/${file}"))
        root.children().findAll { it.name() == 'darpan.email.EmailCopyBlock' }
                .collectEntries { [(it.@blockId.text()): it.@defaultText.text()] }
    }

    private static String description(String file) {
        new groovy.xml.XmlSlurper().parse(new File("data/${file}")).children()
                .find { it.name() == 'moqui.basic.email.EmailTemplate' }.@description.text()
    }

    @Test
    void anInsightsEmailSaysInsight() {
        Map<String, String> copy = blocks("QueryEmailSeedData.xml")
        assertEquals("This is a scheduled Darpan insight. Its owner can change what it says and who gets it.", copy.note)
        assertEquals(true, copy.tooLarge.contains("Narrow the insight, or group it"), copy.tooLarge)
        assertEquals("Darpan scheduled insight result", description("QueryEmailSeedData.xml"))
    }

    @Test
    void aRoutinesRunEmailIsARoutineRun() {
        assertEquals("Darpan routine run", description("RunEmailSeedData.xml"))
    }

    // The messages a person reads when saving a routine or asking the audit agent for a schedule.
    @Test
    void savingARoutineAndTheAuditAgentSayRoutine() {
        assertEquals(true, AutomationSaveSupport.MAPPING_RUN_RETIRED.startsWith("New routines need a rule-set run."),
                AutomationSaveSupport.MAPPING_RUN_RETIRED)
        assertEquals(true, AuditChangeLevers.NO_CHANGE_SCHEDULE_MESSAGE.contains("every routine already run"),
                AuditChangeLevers.NO_CHANGE_SCHEDULE_MESSAGE)
    }

    // Preview send on an empty insight, and the name a nameless insight's email or card carries.
    @Test
    void anInsightPreviewAndItsFallbackNameSayInsight() {
        assertEquals("Nothing to send: the insight returned nothing.", TenantQuerySupport.NOTHING_TO_SEND)
        assertEquals("Insight", QueryDelivery.FALLBACK_NAME)
    }

    // The staff error digest links the renamed troubleshooting page directly, not through its redirect.
    @Test
    void theErrorDigestLinksRoutinesAndAlerts() {
        assertEquals(true, blocks("OpsSeedData.xml").guides.startsWith("Routines and alerts|troubleshooting/routines-and-alerts"),
                blocks("OpsSeedData.xml").guides)
    }
}
