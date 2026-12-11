package darpan.admin.system

import groovy.transform.CompileStatic

import java.sql.Blob
import java.sql.Clob
import java.sql.Connection
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * DAR-ADMIN-017. The admin app's read-only SQL runner (admin.SystemAdminServices.get#SqlQueryResult): the Moqui tools
 * app's SqlRunner screen, closed since DAR-BE-264, made safe for a super admin on prod. Three layers keep it read-only,
 * because a keyword check alone is never enough:
 * <ol>
 *   <li>{@link #statementRefusal}: one statement, starting SELECT/WITH/SHOW/EXPLAIN/DESCRIBE, with no forbidden word and
 *       no secret column name anywhere in the text. No SQL parser: the whole text is scanned, string literals included, so
 *       there is no quoting rule to fool (backslash modes), and a block comment is refused outright, since MySQL runs the
 *       inside of /*! ... *&#47;. A literal that holds a forbidden word or a ';' is refused too; rewrite it (CHAR(59),
 *       LIKE '%upd%te%').</li>
 *   <li>{@link #run}: autocommit off, a READ ONLY transaction (on MySQL a transaction-scoped START TRANSACTION READ ONLY,
 *       never a session setting, so the server itself refuses a write), and always rolled back. On MySQL a DDL statement
 *       commits on its own and slips out of that transaction, which is why layer 1 exists.</li>
 *   <li>The connection is the app's own (Aditi 2026-12-11: no separate SELECT-only DB user), taken fresh from the pool by
 *       SystemAdminSupport so a caller's transaction is never touched, and handed back with autocommit on.</li>
 * </ol>
 * That connection is the database owner, so the runner is kept inside the app's schema twice: layer 1 refuses MySQL's own
 * schemas ({@link #OTHER_SCHEMAS}, and mysql by name) and every SHOW but tables, columns and indexes, and on MySQL
 * {@link #run} refuses any other schema the server lists. Any database but MySQL (or H2 in development) is refused.
 * Tables holding password hashes, login keys or token hashes are refused by name ({@link #SECRET_TABLES}); their columns
 * are refused by name too and masked by name in a result, as a second net. Fields marked encrypt="true" are ciphertext
 * in the database already, and the runner never decrypts.
 */
@CompileStatic
class SqlReadOnlyRunner {
    static final int DEFAULT_MAX_ROWS = 500
    static final int MAX_ROWS_CAP = 5000
    static final int TIMEOUT_SECONDS = 30
    static final int MAX_SQL_CHARS = 20_000
    static final int MAX_CELL_CHARS = 2000
    static final String MASK = "••••"

    static final List<String> LEADING = ["SELECT", "WITH", "SHOW", "EXPLAIN", "DESCRIBE", "DESC"].asImmutable()

    /** Words a read never needs. Matched as whole words, and as the tail after any digit in one (50000SLEEP, 1e5GET_LOCK). */
    static final List<String> FORBIDDEN = ["INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "DROP", "ALTER", "CREATE",
            "TRUNCATE", "RENAME", "GRANT", "REVOKE", "CALL", "EXEC", "EXECUTE", "PREPARE", "DEALLOCATE", "HANDLER", "LOAD",
            "LOCK", "UNLOCK", "INTO", "OUTFILE", "DUMPFILE", "LOAD_FILE", "SHUTDOWN", "KILL", "FLUSH", "PURGE", "OPTIMIZE",
            "REPAIR", "INSTALL", "UNINSTALL", "COMMIT", "ROLLBACK", "SAVEPOINT", "XA", "GET_LOCK", "RELEASE_LOCK",
            // The app's own connection (2026-12-11): sleeps and waits hold it, named locks outlive the statement, another
            // session's plan is another session's data, SET/USE change the connection itself.
            "SLEEP", "BENCHMARK", "IS_FREE_LOCK", "IS_USED_LOCK", "RELEASE_ALL_LOCKS", "SOURCE_POS_WAIT", "MASTER_POS_WAIT",
            "WAIT_FOR_EXECUTED_GTID_SET", "WAIT_UNTIL_SQL_THREAD_AFTER_GTIDS", "CONNECTION", "PROCEDURE", "SET", "USE",
            // H2 (development): its read-only flag is the driver's, not the server's, so its file and link functions go by name.
            // A sequence step and another session's cancel are not undone by the rollback.
            "FILE_READ", "FILE_WRITE", "CSVREAD", "CSVWRITE", "LINK_SCHEMA", "CANCEL_SESSION", "ABORT_SESSION", "NEXTVAL",
            "CURRVAL"].asImmutable()
    /** MySQL's own schemas: grants, other sessions' statements, server state. mysql itself is in {@link #SECRET_NAMES}. */
    static final List<String> OTHER_SCHEMAS = ["INFORMATION_SCHEMA", "PERFORMANCE_SCHEMA", "SYS"].asImmutable()
    /** What SHOW may name: the app's tables, their columns and their indexes. Server-wide SHOWs are refused. */
    private static final Pattern ALLOWED_SHOW = Pattern.compile('(?i)^\\s*SHOW\\s+(FULL\\s+)?(TABLES|COLUMNS|FIELDS|INDEX|INDEXES|KEYS)\\b')
    private static final Pattern FOR_SHARE = Pattern.compile('(?i)\\bFOR\\s+SHARE\\b')
    private static final Pattern NEXT_VALUE = Pattern.compile('(?i)\\bNEXT\\s+VALUE\\b')

    /**
     * H2's READ ONLY is the driver's, not the server's, so H2 is read only where Moqui runs for development or tests
     * (instance_purpose dev or test); anywhere else it is refused like any other database. Tests without Moqui widen it.
     */
    private static final Closure<Boolean> DEFAULT_H2_ALLOWED = { -> System.getProperty("instance_purpose") in ["dev", "test"] }
    static Closure<Boolean> h2Allowed = DEFAULT_H2_ALLOWED

    static void resetForTests() { h2Allowed = DEFAULT_H2_ALLOWED }

    /**
     * Tables holding an unencrypted password hash, salt, login key, token hash or OAuth state (database names). A column
     * can be read without naming it (a UNION takes the first branch's labels, a derived-table column list renames it, a
     * whole-row expression carries it), but never without naming its table, so these are refused whole: people are read
     * with `darpan-admin users` / `user`. SqlReadOnlyRunnerTests.everySecretTableIsRefused scans every entity definition
     * and fails when a new one is missing here. The read-only DB user gets no grant on them either.
     */
    static final Set<String> SECRET_TABLES = (["USER_ACCOUNT", "USER_LOGIN_KEY", "USER_PASSWORD_HISTORY", "PASSWORD_RESET_CODE",
            "CLI_DEVICE_CODE", "CLI_SESSION", "SLACK_O_AUTH_STATE", "TWO_FACTOR_RECOVERY_CODE", "SIGN_IN_CHALLENGE",
            "PASSKEY_SIGN_IN_CHALLENGE", "GQL_API_KEY", "SHOPIFY_INSTALL_STATE",
            // DRP-222: a known browser's device token hash (DAR-BE-459), and the in-run triage's data hash (DAR-OPS-034),
            // which fingerprints a record's values.
            "KNOWN_DEVICE", "RUN_TRIAGE"] as Set<String>).asImmutable()

    /** Secret tables, the secret columns themselves, and MySQL's own account table and hash column. */
    static final Set<String> SECRET_NAMES = ((SECRET_TABLES + ["CURRENT_PASSWORD", "RESET_PASSWORD", "PASSWORD_SALT",
            "PASSWORD_HINT", "LOGIN_KEY", "LOGIN_KEY_HASH", "ISSUED_LOGIN_KEY_HASH", "TOKEN_HASH", "KEY_HASH", "DEVICE_CODE_HASH",
            "CODE_HASH", "CODE_SALT", "STATE_TOKEN", "DEVICE_TOKEN_HASH", "MYSQL", "AUTHENTICATION_STRING"]) as Set<String>).asImmutable()
    /** Masked when they come back as a column (PASSWORD is UserPasswordHistory's hash; elsewhere it is ciphertext). */
    private static final Set<String> MASKED_COLUMNS = ((SECRET_NAMES + ["PASSWORD"]) as Set<String>).asImmutable()

    private static final Pattern WORD = Pattern.compile('[A-Za-z0-9_$]+')
    private static final Pattern FIRST_WORD = Pattern.compile('^\\s*([A-Za-z]+)')

    /** Null when the statement may run, else why not (one sentence, no code prefix). */
    static String statementRefusal(String sql) {
        if (sql == null || !sql.trim()) return "The statement is empty."
        if (sql.length() > MAX_SQL_CHARS) return "The statement is longer than 20,000 characters."
        if (sql.contains(";")) return "One statement only: remove every ';' (in a literal, use CHAR(59))."
        // MySQL runs the inside of /*! ... */ and MariaDB of /*M! ... */, so no block comment at all.
        if (sql.contains("/*")) return "No /* */ comments: MySQL runs some of them."
        Matcher first = FIRST_WORD.matcher(sql)
        String leading = first.find() ? first.group(1).toUpperCase() : ""
        if (!(leading in LEADING)) return "The statement must start with SELECT, WITH, SHOW, EXPLAIN or DESCRIBE."
        if (leading == "SHOW" && !ALLOWED_SHOW.matcher(sql).find()) return "SHOW reads only TABLES, COLUMNS or INDEX here."
        if (sql.contains("@")) return "No @ variables: a read here sets and reads nothing on the connection."
        Set<String> words = wordsOf(sql)
        List<String> forbidden = FORBIDDEN.findAll { it in words }
        if (FOR_SHARE.matcher(sql).find()) forbidden.add("FOR SHARE")
        if (NEXT_VALUE.matcher(sql).find()) forbidden.add("NEXT VALUE")
        if (forbidden) return "A read never needs ${forbidden.join(', ')}.".toString()
        List<String> secrets = SECRET_NAMES.findAll { it in words }.sort()
        if (secrets) return "It names a secret column or table (${secrets.join(', ')}).".toString()
        List<String> schemas = OTHER_SCHEMAS.findAll { it in words }
        if (schemas) return "Only the app's own schema: not ${schemas.join(', ')}.".toString()
        return null
    }

    static int clampMaxRows(Integer maxRows) {
        if (maxRows == null) return DEFAULT_MAX_ROWS
        return Math.max(1, Math.min(MAX_ROWS_CAP, maxRows))
    }

    /**
     * Runs one already-checked statement in a READ ONLY transaction and rolls it back. The caller owns the connection (and
     * closes it); it comes back with autocommit on, read-only off and no transaction open. On MySQL the READ ONLY is the
     * transaction's (START TRANSACTION READ ONLY), never the session's, so a pooled connection never goes back read-only. Returns [columns, rows, rowCount, truncated, maskedColumns,
     * elapsedMs], or [errorCode: SQL_REFUSED|SQL_TIMEOUT|SQL_FAILED, errorMessage, elapsedMs].
     */
    static Map<String, Object> run(Connection con, String sql, int maxRows, int timeoutSeconds) {
        long started = System.currentTimeMillis()
        Statement st = null
        String product = con.getMetaData().getDatabaseProductName() ?: "an unknown database"
        boolean mysql = product.toLowerCase().contains("mysql") || product.toLowerCase().contains("mariadb")
        // Only where the READ ONLY is the server's (MySQL) or the file functions are refused by name (H2, development).
        if (!mysql && !(product.toLowerCase().contains("h2") && h2Allowed.call())) {
            return failure("SQL_REFUSED", "The runner reads MySQL (and H2 in development) only, not ${product}.".toString(), started)
        }
        try {
            con.setAutoCommit(false)
            if (mysql) {
                Statement begin = con.createStatement()
                try { begin.execute("START TRANSACTION READ ONLY") } finally { begin.close() }
            } else {
                con.setReadOnly(true)
            }
            String other = mysql ? otherSchemaNamed(con, sql) : null
            if (other) return failure("SQL_REFUSED", "Only the app's own schema: not ${other}.".toString(), started)
            st = con.createStatement()
            st.setQueryTimeout(timeoutSeconds)
            st.setMaxRows(maxRows + 1)
            if (!st.execute(sql)) return failure("SQL_FAILED", "The statement returned no rows.", started)
            return read(st.getResultSet(), maxRows, started)
        } catch (SQLTimeoutException e) {
            return failure("SQL_TIMEOUT", "Stopped after ${timeoutSeconds} seconds.".toString(), started)
        } catch (SQLException e) {
            if (e.getSQLState() == "57014") return failure("SQL_TIMEOUT", "Stopped after ${timeoutSeconds} seconds.".toString(), started)
            return failure("SQL_FAILED", e.getMessage() ?: e.toString(), started)
        } finally {
            if (st != null) try { st.close() } catch (SQLException ignored) { /* closing */ }
            try { con.rollback() } catch (SQLException ignored) { /* nothing to roll back */ }
            try { con.setAutoCommit(true) } catch (SQLException ignored) { /* the pool resets it */ }
            if (!mysql) try { con.setReadOnly(false) } catch (SQLException ignored) { /* the pool resets it */ }
        }
    }

    /**
     * The first other schema on the server that the statement names, or null. The server's own list, not a fixed one: the
     * connection is the database owner and sees every schema, so any name but the app's is refused (as a whole word, or
     * anywhere in the statement when the name holds other characters). No current schema lists every schema.
     */
    private static String otherSchemaNamed(Connection con, String sql) {
        Set<String> words = wordsOf(sql)
        String upper = sql.toUpperCase()
        Statement s = con.createStatement()
        try {
            ResultSet rs = s.executeQuery("SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME <> COALESCE(DATABASE(), '')")
            while (rs.next()) {
                String name = rs.getString(1)
                String key = name?.toUpperCase()
                if (!key) continue
                if (key ==~ /[A-Z_$][A-Z0-9_$]*/ ? words.contains(key) : upper.contains(key)) return name
            }
            return null
        } finally {
            s.close()
        }
    }

    /**
     * Every word, and every tail of a word that starts after a digit: MySQL may read 50000SLEEP or 1e5GET_LOCK as a number
     * then a name. A column such as X1SET is refused along with it; read such a column with SELECT *.
     */
    private static Set<String> wordsOf(String sql) {
        Set<String> words = new LinkedHashSet<>()
        Matcher m = WORD.matcher(sql)
        while (m.find()) {
            String word = m.group().toUpperCase()
            words.add(word)
            for (int i = 1; i < word.length(); i++) {
                if (Character.isDigit(word.charAt(i - 1)) && !Character.isDigit(word.charAt(i))) words.add(word.substring(i))
            }
        }
        return words
    }

    private static Map<String, Object> read(ResultSet rs, int maxRows, long started) {
        try {
            ResultSetMetaData md = rs.getMetaData()
            int count = md.getColumnCount()
            List<String> columns = []
            List<Boolean> masked = []
            for (int i = 1; i <= count; i++) {
                columns.add(md.getColumnLabel(i))
                masked.add(md.getColumnName(i)?.toUpperCase() in MASKED_COLUMNS || md.getColumnLabel(i)?.toUpperCase() in MASKED_COLUMNS)
            }
            List<List<Object>> rows = []
            boolean truncated = false
            while (rs.next()) {
                if (rows.size() >= maxRows) { truncated = true; break }
                List<Object> row = new ArrayList<>(count)
                for (int i = 1; i <= count; i++) row.add(masked[i - 1] ? (Object) MASK : cell(rs.getObject(i)))
                rows.add(row)
            }
            List<String> maskedColumns = []
            for (int i = 0; i < count; i++) if (masked[i]) maskedColumns.add(columns[i])
            return [columns: columns, rows: rows, rowCount: rows.size(), truncated: truncated, maskedColumns: maskedColumns,
                    elapsedMs: System.currentTimeMillis() - started] as Map<String, Object>
        } finally {
            rs.close()
        }
    }

    /** A cell as JSON can carry it: text cut at MAX_CELL_CHARS, binary as its size, dates as text. */
    static Object cell(Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean) return value
        if (value instanceof byte[]) return "[binary ${((byte[]) value).length} bytes]".toString()
        if (value instanceof Blob) return "[binary ${((Blob) value).length()} bytes]".toString()
        if (value instanceof Clob) {
            Clob clob = (Clob) value
            return cut(clob.getSubString(1L, (int) Math.min(clob.length(), (long) MAX_CELL_CHARS + 1)))
        }
        if (value instanceof LocalDateTime) return Timestamp.valueOf((LocalDateTime) value).toString()
        return cut(value.toString())
    }

    private static String cut(String text) {
        return text.length() > MAX_CELL_CHARS ? text.substring(0, MAX_CELL_CHARS) + "…" : text
    }

    private static Map<String, Object> failure(String code, String message, long started) {
        return [errorCode: code, errorMessage: message, elapsedMs: System.currentTimeMillis() - started] as Map<String, Object>
    }
}
