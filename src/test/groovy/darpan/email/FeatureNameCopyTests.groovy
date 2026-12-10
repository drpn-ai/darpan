package darpan.email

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
}
