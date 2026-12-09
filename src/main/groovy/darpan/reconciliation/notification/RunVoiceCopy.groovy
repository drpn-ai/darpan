package darpan.reconciliation.notification

import darpan.email.EmailCopy
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.regex.Pattern

/**
 * DAR-BE-312: the run chat message's pools as data. A pool is the EmailCopyBlocks of DARPAN_RUN_VOICE named after it and
 * numbered (clean.headline.1, clean.headline.2, ...), one line per entry, in part order; data/RunVoiceSeedData.xml ships
 * them, each part at most 1,500 characters (an edit holds 2,000, the column 4,095). A production edit (copyText) of a part
 * adds, rewords or drops its lines with no deploy.
 *
 * A part is read through EmailCopy.text, so an edit EmailCopy refuses (markup, a web address) and a missing row (the seed
 * file's default goes) behave as for every other copy, and the admin preview's draft is honoured. Then each line is held to
 * its pool's token: a clean.headline line carries {run}, a shape.frame line {n}, and no line carries a token its pool does
 * not take. A line that breaks that is skipped; a part's edit with no line left uses that part's shipped lines. Never
 * throws: a pool it cannot read is left out, and the renderer's last-resort words go.
 */
class RunVoiceCopy {
    private static final Logger logger = LoggerFactory.getLogger(RunVoiceCopy.class)
    static final String TEMPLATE = "DARPAN_RUN_VOICE"
    private static final Pattern TOKEN = Pattern.compile(/\{[A-Za-z0-9_]+\}/)

    /** The one token every line of a pool carries; a pool not named here takes none. */
    static final Map<String, String> POOL_TOKEN = [
            (RunNotificationVoice.CLEAN_HEADLINE): "{run}",
            (RunNotificationVoice.SHAPE_FRAME)   : "{n}",
    ].asImmutable()

    /** Pool id -> its lines, every pool RunNotificationVoice draws from that has a usable line. */
    static Map<String, List<String>> pools(def ec) {
        Map<String, List<String>> out = [:]
        Set<String> shipped = EmailCopy.seedBlockDefaults(ec).keySet().findAll { it.startsWith(TEMPLATE + "/") }
                .collect { it.substring(TEMPLATE.length() + 1) } as Set<String>
        RunNotificationVoice.POOLS.each { String poolId ->
            try {
                List<String> lines = []
                parts(poolId, shipped).each { String partId ->
                    List<String> found = valid(poolId, EmailCopy.text(ec, TEMPLATE, partId, [:]))
                    // The text was a valid edit with no usable line: the part's shipped lines go.
                    lines.addAll(found ?: valid(poolId, EmailCopy.defaultText(ec, TEMPLATE, partId)))
                }
                if (lines) out.put(poolId, lines)
            } catch (Throwable t) {
                logger.warn("Run voice pool {}: not readable ({}); the message goes without it", poolId, t.message)
            }
        }
        return out
    }

    /** The block ids of a pool's parts among {@code blockIds} (`<pool>.<n>`), in part order. */
    static List<String> parts(String poolId, Collection<String> blockIds) {
        return blockIds.findAll { String id -> id.startsWith(poolId + ".") && id.substring(poolId.length() + 1).isInteger() }
                .sort { String id -> id.substring(poolId.length() + 1).toInteger() } as List<String>
    }

    /** The pool's lines from {@code text}, else from {@code defaultText}; empty when neither has one. Pure. */
    static List<String> lines(String poolId, String text, String defaultText) {
        List<String> found = valid(poolId, text)
        return found ?: valid(poolId, defaultText)
    }

    /** The lines of {@code text} that hold to the pool's token, in order. Blank lines and a trailing \r drop; nothing is trimmed. */
    static List<String> valid(String poolId, String text) {
        if (!text) return []
        String token = POOL_TOKEN.get(poolId)
        return text.split("\n").collect { String line -> line.endsWith("\r") ? line.substring(0, line.length() - 1) : line }
                .findAll { String line ->
                    if (!line.trim()) return false
                    if (token != null && !line.contains(token)) return false
                    def m = TOKEN.matcher(line)
                    while (m.find()) { if (m.group() != token) return false }
                    return true
                } as List<String>
    }
}
