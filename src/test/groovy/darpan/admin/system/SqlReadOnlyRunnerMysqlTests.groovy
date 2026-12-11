package darpan.admin.system

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

import java.sql.Connection
import java.sql.DriverManager

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-ADMIN-017 on real MySQL (opt-in: `./gradlew :runtime:component:darpan:mysqlTest`, DARPAN_TEST_DB_* as in
 * MysqlLoginTestSupport). The runner now uses the app's own pooled connection, so on MySQL it must hold a transaction-scoped
 * READ ONLY (never a session one), roll back, and hand the connection back ready for an ordinary write. H2 has no
 * START TRANSACTION READ ONLY, so only MySQL proves the server refuses the write. Plain JDBC, no Moqui.
 */
@Tag("mysql")
class SqlReadOnlyRunnerMysqlTests {

    static final String TABLE = "SQL_RO_RUNNER_MYSQL_TEST"
    Connection conn

    private static String env(String name, String fallback) {
        String value = System.getenv(name)
        return (value == null || value.isEmpty()) ? fallback : value
    }

    private static Connection open() {
        String url = "jdbc:mysql://${env('DARPAN_TEST_DB_HOST', '127.0.0.1')}:${env('DARPAN_TEST_DB_PORT', '3306')}/" +
                "${env('DARPAN_TEST_DB_NAME', 'darpan_test')}?useSSL=false&allowPublicKeyRetrieval=true"
        // Fallback is the local test-fixture credential MysqlLoginTestSupport uses, not a deployed secret.
        return DriverManager.getConnection(url, env('DARPAN_TEST_DB_USER', 'darpan_test'), env('DARPAN_TEST_DB_PASSWORD', 'Darpan_Test@2026'))
    }

    @BeforeEach
    void connect() {
        conn = open()
        conn.createStatement().execute("DROP TABLE IF EXISTS ${TABLE}")
        conn.createStatement().execute("CREATE TABLE ${TABLE} (ID INT PRIMARY KEY, NAME VARCHAR(40))")
        conn.createStatement().execute("INSERT INTO ${TABLE} VALUES (1, 'one')")
    }

    @AfterEach
    void drop() {
        conn?.createStatement()?.execute("DROP TABLE IF EXISTS ${TABLE}")
        conn?.close()
    }

    @Test
    @DisplayName("a write that got past the statement check is refused by MySQL inside the READ ONLY transaction")
    void theServerRefusesAWriteInsideTheRun() {
        Map out = SqlReadOnlyRunner.run(conn, "INSERT INTO ${TABLE} VALUES (2, 'two')".toString(), 500, 30)
        assertEquals("SQL_FAILED", out.errorCode, "${out}")
        assertTrue((out.errorMessage as String).toUpperCase().contains("READ ONLY"), out.errorMessage as String)
        assertEquals(1, count(open()), "nothing was written")
    }

    @Test
    @DisplayName("the connection goes back to the pool as it came: autocommit on, session not read-only, no open transaction")
    void theConnectionComesBackClean() {
        Map out = SqlReadOnlyRunner.run(conn, "SELECT ID, NAME FROM ${TABLE}".toString(), 500, 30)
        assertNull(out.errorCode, "${out}")
        assertEquals([[1, "one"]], out.rows)

        assertTrue(conn.autoCommit)
        assertFalse(conn.readOnly)
        def rs = conn.createStatement().executeQuery("SELECT @@session.transaction_read_only")
        rs.next()
        assertEquals(0, rs.getInt(1), "the READ ONLY was the transaction's, never the session's")

        conn.createStatement().execute("INSERT INTO ${TABLE} VALUES (3, 'app write')")
        assertEquals(2, count(open()), "the app's next write on the same connection is committed and seen by another connection")
    }

    @Test
    @DisplayName("another schema on the server is refused by the server's own list, even past the statement check")
    void anotherSchemaOnTheServerIsRefused() {
        // information_schema is on every server and is not the app's schema; run() is called directly, past the word check.
        Map out = SqlReadOnlyRunner.run(conn, "SELECT COUNT(*) FROM information_schema.TABLES", 500, 30)
        assertEquals("SQL_REFUSED", out.errorCode, "${out}")
        assertTrue((out.errorMessage as String).toLowerCase().contains("information_schema"), out.errorMessage as String)
        Map own = SqlReadOnlyRunner.run(conn, "SELECT COUNT(*) AS N FROM ${TABLE}".toString(), 500, 30)
        assertNull(own.errorCode, "the app's own schema still reads: ${own}")
    }

    private static int count(Connection other) {
        try {
            def rs = other.createStatement().executeQuery("SELECT COUNT(*) FROM ${TABLE}")
            rs.next()
            return rs.getInt(1)
        } finally {
            other.close()
        }
    }
}
