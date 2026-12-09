package darpan.reconciliation.notification

import groovy.xml.XmlSlurper

import java.time.ZonedDateTime

/**
 * DAR-BE-312: the run voice's shipped pools for tests that run no Moqui, read from data/RunVoiceSeedData.xml as the
 * notification service reads them from its rows (RunVoiceCopy): pool id -> its parts' lines, in part order.
 */
class VoiceSeed {
    private static Map<String, List<String>> cached

    static synchronized Map<String, List<String>> pools() {
        if (cached == null) {
            Map<String, String> parts = blocks()
            Map<String, List<String>> found = [:]
            RunNotificationVoice.POOLS.each { String poolId ->
                List<String> lines = RunVoiceCopy.parts(poolId, parts.keySet()).collectMany { RunVoiceCopy.lines(poolId, parts.get(it), null) }
                if (lines) found.put(poolId, lines)
            }
            cached = found.asImmutable()
        }
        return cached
    }

    static List<String> pool(String poolId) { return pools().get(poolId) }

    /** Every DARPAN_RUN_VOICE block the seed ships: block id -> its default text. */
    static Map<String, String> blocks() {
        Map<String, String> found = [:]
        new XmlSlurper().parse(new File("data/RunVoiceSeedData.xml")).children().each { node ->
            if (node.name() == "darpan.email.EmailCopyBlock" && node.@emailTemplateId.text() == RunVoiceCopy.TEMPLATE) {
                found.put(node.@blockId.text(), node.@defaultText.text())
            }
        }
        return found
    }

    /** The model with the shipped pools, as the notification service passes them (a model's own pools win). */
    static Map withPools(Map model) { return [voicePools: pools()] + (model ?: [:]) }

    static List<String> render(Map model) { return RunNotificationVoice.renderLines(withPools(model)) }

    static String timeOfDayLine(ZonedDateTime moment) { return RunNotificationVoice.timeOfDayLine(moment, pools()) }
}
