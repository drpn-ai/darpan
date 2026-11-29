package darpan.migration

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.sql.Connection
import java.sql.DriverManager

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-167. RekeyMascotActions on a bare H2 database through its seam (a connection and the key table), with no Moqui:
 * prod words are editable data, so an edit moves to its id row once and is never overwritten.
 */
class RekeyMascotActionsTests {

    private Connection conn
    private static int dbSeq = 0

    private static final Map<String, String> KEYS = ['stop run': 'stop-run', '+ add tenant': 'add-tenant', 'cancel run': 'cancel-run',
                                                     'keep running': 'keep-running', 'notify me': 'notify-me']

    @BeforeEach
    void open() {
        conn = DriverManager.getConnection("jdbc:h2:mem:rekey_mascot_${dbSeq++};DB_CLOSE_DELAY=-1".toString(), "sa", "")
        sql("CREATE TABLE APP_CONTENT_SEED (SEED_ID VARCHAR(40) PRIMARY KEY, SEED_MARK VARCHAR(40))")
        sql("CREATE TABLE APP_CONTENT_ENTRY (CONTENT_KIND VARCHAR(40), CONTENT_KEY VARCHAR(255), SOURCE VARCHAR(40), SEED_MARK VARCHAR(40), " +
                "TITLE VARCHAR(255), BODY VARCHAR(255), ALIASES VARCHAR(255), HIDDEN CHAR(1), LAST_CHANGED_BY_USER_ID VARCHAR(40), " +
                "LAST_CHANGED_DATE TIMESTAMP, PRIMARY KEY (CONTENT_KIND, CONTENT_KEY))")
        // The release with the ids has loaded: CURRENT is M2, the name rows still carry M1.
        sql("INSERT INTO APP_CONTENT_SEED VALUES ('CURRENT', 'M2')")
        for (String id in KEYS.values()) seed(id, 'M2')
        seed('stop run', 'M1', "BODY = 'ends the run and keeps nothing.', ALIASES = 'halt it', LAST_CHANGED_BY_USER_ID = 'U7', LAST_CHANGED_DATE = TIMESTAMP '2026-11-20 10:00:00'")
        seed('+ add tenant', 'M1', "HIDDEN = 'Y'")
        seed('cancel run', 'M1', "HIDDEN = 'N'")
        // Edited on both rows, differently: an admin edited the id row after the release.
        seed('keep running', 'M1', "TITLE = 'Carry on'")
        sql("UPDATE APP_CONTENT_ENTRY SET TITLE = 'Let it run' WHERE CONTENT_KEY = 'keep-running'")
        // 'notify me' is not in this database.
    }

    @AfterEach
    void close() { conn?.close() }

    private void sql(String statement) { conn.createStatement().withCloseable { it.execute(statement) } }

    private void seed(String key, String mark, String set = null) {
        sql("INSERT INTO APP_CONTENT_ENTRY (CONTENT_KIND, CONTENT_KEY, SOURCE, SEED_MARK) VALUES ('MASCOT_ACTION', '${key.replace("'", "''")}', 'SEED', '${mark}')")
        if (set) sql("UPDATE APP_CONTENT_ENTRY SET ${set} WHERE CONTENT_KEY = '${key.replace("'", "''")}'")
    }

    private Map<String, Object> row(String key) { RetiredSeedRows.readRow(conn, "APP_CONTENT_ENTRY", [CONTENT_KIND: "MASCOT_ACTION", CONTENT_KEY: key]) }

    private Map run(boolean dryRun) { RekeyMascotActions.apply(conn, KEYS, dryRun) }

    @Test
    void anEditedRowsWordsMoveToItsIdRowWithWhoAndWhen() {
        Map out = run(false)
        assertEquals([], out.errors)
        Map<String, Object> moved = row('stop-run')
        assertEquals('ends the run and keeps nothing.', moved.BODY)
        assertEquals('halt it', moved.ALIASES)
        assertEquals('U7', moved.LAST_CHANGED_BY_USER_ID)
        assertEquals('2026-11-20 10:00:00.0', moved.LAST_CHANGED_DATE.toString())
        assertNull(moved.TITLE, "an empty title stays empty: the default shows")
        assertNull(row('stop run'), "the name row goes once its words moved")
        assertEquals('M2', moved.SEED_MARK, "the id row stays the current seed's")
    }

    @Test
    void aHideIsAnEditAndAnUneditedNameRowIsDeleted() {
        run(false)
        assertEquals('Y', row('add-tenant').HIDDEN)
        assertNull(row('+ add tenant'))
        assertNull(row('cancel-run').HIDDEN, "hidden N is the default, not an edit to carry")
        assertNull(row('cancel run'))
    }

    @Test
    void wordsEditedOnBothRowsAreNeverOverwrittenAndAreListed() {
        Map out = run(false)
        assertEquals('Let it run', row('keep-running').TITLE)
        assertEquals('Carry on', row('keep running').TITLE, "both rows kept")
        assertEquals(["MASCOT_ACTION 'keep running' -> 'keep-running'"], out.bothEdited)
        assertTrue((out.messages as List<String>).any { it.contains("kept both, each edited (old: title; new: title)") }, "${out.messages}")
    }

    @Test
    void aDryRunNamesEachPairAndChangesNothing() {
        Map out = run(true)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("MASCOT_ACTION 'stop run' -> 'stop-run': would carry body, aliases, then would delete the old row."), "${words}")
        assertTrue(words.contains("MASCOT_ACTION 'cancel run' -> 'cancel-run': would delete the old row (unedited)."), "${words}")
        assertTrue(words.contains("APP_CONTENT_ENTRY MASCOT_ACTION: 5 re-keyed name(s): 2 would carry an edit, 3 old row(s) would go, " +
                "1 edited on both rows (kept, listed), 0 waiting, 1 not in this database."), "${words}")
        assertEquals(0, out.carried)
        assertEquals(0, out.deleted)
        assertNull(row('stop-run').BODY, "a dry run writes nothing")
        assertEquals('ends the run and keeps nothing.', row('stop run').BODY)
    }

    @Test
    void nothingMovesBeforeTheReleaseWithTheIdsHasLoaded() {
        sql("UPDATE APP_CONTENT_SEED SET SEED_MARK = 'M1'")
        Map out = run(false)
        assertEquals(0, out.carried)
        assertEquals(0, out.deleted)
        assertEquals(4, out.waiting)
        assertEquals('ends the run and keeps nothing.', row('stop run').BODY)
    }

    @Test
    void aSecondRunHasNothingToDoAndARunCutOffBetweenUpdateAndDeleteIsFinished() {
        run(false)
        Map again = run(false)
        assertEquals(0, again.carried)
        assertEquals(0, again.deleted)
        assertEquals(["MASCOT_ACTION 'keep running' -> 'keep-running'"], again.bothEdited)
        // A run that copied the words but died before deleting: the same edit on both rows. The next run only deletes.
        seed('notify me', 'M1', "BODY = 'pings the room once.'")
        sql("UPDATE APP_CONTENT_ENTRY SET BODY = 'pings the room once.' WHERE CONTENT_KEY = 'notify-me'")
        Map finish = run(false)
        assertNull(row('notify me'))
        assertEquals('pings the room once.', row('notify-me').BODY)
        assertEquals(1, finish.deleted)
    }

    @Test
    void theShippedTableIsOneToOneAndNeverMapsOntoAPatternOrAdminKey() {
        assertEquals(221, RekeyMascotActions.KEYS.size())
        assertEquals(RekeyMascotActions.KEYS.size(), new HashSet(RekeyMascotActions.KEYS.values()).size(), "two names onto one id")
        RekeyMascotActions.KEYS.each { String name, String id ->
            assertTrue(id ==~ /[a-z0-9]+(-[a-z0-9]+)*/, id)
            assertTrue(!RekeyMascotActions.KEYS.containsKey(id), "${id} is both a new and an old key")
            assertTrue(!name.startsWith("pattern:") && !name.startsWith("admin:"), name)
        }
        assertEquals('add-tenant', RekeyMascotActions.KEYS['+ add tenant'])
    }
}
