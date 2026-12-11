package darpan.reconciliation.notification

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.sql.Connection
import java.sql.DriverManager

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-479. TenantChatSpace.googleChatWebhookUrl left the entity model, but an instance that skips releases still has the
 * column, and its webhooks, when CHAT_WEBHOOK_URLS runs after the deploy. So the copy reads the column by SQL: it copies a
 * readable old-only webhook into WEBHOOK_URL, empties an unreadable one (it would never post, and it would hold the column's
 * drop gate shut forever), and leaves every other row alone. No Moqui: a plain H2 table shaped like the old one.
 */
class LegacyChatWebhookCopyTests {
    private static final String GOOGLE = "https://chat.googleapis.com/v1/spaces/AAA/messages?key=k&token=t"
    private static final String SLACK = "https://hooks.slack.com/services/T-EXAMPLE/B-EXAMPLE/placeholder-not-a-real-secret"
    private static int dbSeq = 0
    private Connection conn

    @BeforeEach
    void open() {
        conn = DriverManager.getConnection("jdbc:h2:mem:legacy_chat_copy_${dbSeq++};DB_CLOSE_DELAY=-1".toString(), "sa", "")
        sql("CREATE TABLE TENANT_CHAT_SPACE (CHAT_SPACE_ID VARCHAR(40) PRIMARY KEY, COMPANY_USER_GROUP_ID VARCHAR(40), " +
                "WEBHOOK_URL VARCHAR(4000), CHAT_PROVIDER_ENUM_ID VARCHAR(40), GOOGLE_CHAT_WEBHOOK_URL VARCHAR(4000))")
        row("OLD_ONLY", "TEN_A", null, null, GOOGLE)
        row("OLD_EMPTY_NEW", "TEN_A", "", null, GOOGLE)
        row("UNREADABLE", "TEN_B", null, null, "j8Fq1nZk3xQ==ciphertext-not-a-url")
        row("MIGRATED", "TEN_B", SLACK, "CHAT_PROV_SLACK", GOOGLE)
        row("NOTHING", "TEN_B", null, null, null)
    }

    @AfterEach
    void close() { conn?.close() }

    @Test
    void aDryRunCountsPerTenantChangesNothingAndNamesNoUrl() {
        Map out = LegacyChatWebhookCopy.apply(conn, true)
        assertEquals(2, out.copied)
        assertEquals(1, out.emptied)
        String words = (out.messages as List).join(" ")
        assertTrue(words.contains("Would copy") && words.contains("TEN_A 2"), words)
        assertTrue(words.contains("would empty 1 unreadable"), words)
        assertFalse(words.contains("https://") || words.contains("ciphertext"), "a URL never reaches the ledger: " + words)
        assertNull(value("OLD_ONLY", "WEBHOOK_URL"), "a dry run writes nothing")
        assertEquals("j8Fq1nZk3xQ==ciphertext-not-a-url", value("UNREADABLE", "GOOGLE_CHAT_WEBHOOK_URL"))
    }

    @Test
    void copiesAReadableOldOnlyWebhookEmptiesAnUnreadableOneAndLeavesTheRest() {
        Map out = LegacyChatWebhookCopy.apply(conn, false)
        assertEquals([2, 1], [out.copied, out.emptied])
        assertTrue((out.messages as List).join(" ").contains("Copied"), out.messages as String)
        ["OLD_ONLY", "OLD_EMPTY_NEW"].each {
            assertEquals(GOOGLE, value(it, "WEBHOOK_URL"), it)
            assertEquals("CHAT_PROV_GOOGLE", value(it, "CHAT_PROVIDER_ENUM_ID"), "every pre-Slack space is Google Chat: ${it}")
        }
        assertNull(value("UNREADABLE", "GOOGLE_CHAT_WEBHOOK_URL"), "it would never post, and it would hold the drop gate shut")
        assertNull(value("UNREADABLE", "WEBHOOK_URL"), "never copied into the column sends read")
        assertEquals(SLACK, value("MIGRATED", "WEBHOOK_URL"), "a space with its own webhook keeps it")
        assertEquals("CHAT_PROV_SLACK", value("MIGRATED", "CHAT_PROVIDER_ENUM_ID"))
        assertEquals(0L, count("SELECT COUNT(*) FROM TENANT_CHAT_SPACE WHERE GOOGLE_CHAT_WEBHOOK_URL IS NOT NULL " +
                "AND GOOGLE_CHAT_WEBHOOK_URL <> '' AND (WEBHOOK_URL IS NULL OR WEBHOOK_URL = '')"),
                "ORPHAN_SCHEMA_DROPS's gate opens: no space's only webhook is left in the old column")

        Map again = LegacyChatWebhookCopy.apply(conn, false)
        assertEquals([0, 0], [again.copied, again.emptied], "a second run changes nothing")
    }

    @Test
    void aDatabaseWithoutTheOldColumnHasNothingToDo() {
        sql("ALTER TABLE TENANT_CHAT_SPACE DROP COLUMN GOOGLE_CHAT_WEBHOOK_URL")
        Map out = LegacyChatWebhookCopy.apply(conn, false)
        assertEquals([0, 0], [out.copied, out.emptied])
        assertTrue((out.messages as List).join(" ").contains("no old webhook column"), out.messages as String)
    }

    private void row(String id, String tenant, String webhookUrl, String provider, String old) {
        conn.prepareStatement("INSERT INTO TENANT_CHAT_SPACE VALUES (?, ?, ?, ?, ?)").withCloseable { ps ->
            [id, tenant, webhookUrl, provider, old].eachWithIndex { Object v, int i -> ps.setString(i + 1, v as String) }
            ps.executeUpdate()
        }
    }

    private String value(String id, String column) {
        return conn.prepareStatement("SELECT ${column} FROM TENANT_CHAT_SPACE WHERE CHAT_SPACE_ID = ?".toString()).withCloseable { ps ->
            ps.setString(1, id)
            def rs = ps.executeQuery()
            rs.next() ? rs.getString(1) : null
        }
    }

    private long count(String query) {
        return conn.createStatement().withCloseable { st -> def rs = st.executeQuery(query); rs.next() ? rs.getLong(1) : 0L }
    }

    private void sql(String statement) { conn.createStatement().withCloseable { it.execute(statement) } }
}
