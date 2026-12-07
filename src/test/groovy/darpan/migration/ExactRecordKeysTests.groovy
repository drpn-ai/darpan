package darpan.migration

import org.junit.jupiter.api.Test
import org.moqui.impl.entity.EntityDbMeta
import org.moqui.util.MNode
import groovy.xml.XmlSlurper

import java.sql.Connection
import java.sql.DriverManager

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-402 without Moqui: the framework seam text-medium-exact needs (a type that names its own collation gets no second
 * one), the migration's statement and its nothing-to-do answer off MySQL, and the guard that its list and the entity model
 * name the same two columns. The MySQL behaviour (fresh tables, the conversion inside a transaction, the keys splitting) is
 * ExactRecordKeysMoquiMysqlTests.
 */
class ExactRecordKeysTests {

    static final MNode MYSQL8 = new MNode("database", ["character-set": "utf8", collate: "utf8_general_ci"])

    @Test
    void aPlainTextColumnGetsTheDatabaseCollationAndAnExactTypeKeepsItsOwn() {
        assertEquals(" CHARACTER SET utf8 COLLATE utf8_general_ci", EntityDbMeta.columnCharsetClause(MYSQL8, "VARCHAR(255)", "java.lang.String"))
        assertEquals(" CHARACTER SET utf8 COLLATE utf8_general_ci", EntityDbMeta.columnCharsetClause(MYSQL8, "VARCHAR(255)", "String"))
        assertEquals("", EntityDbMeta.columnCharsetClause(MYSQL8, mysql8ExactSqlType(), "java.lang.String"),
                "two COLLATE clauses on one column: MySQL refuses the CREATE TABLE")
        assertEquals("", EntityDbMeta.columnCharsetClause(MYSQL8, "varchar(255) collate utf8mb4_bin", "java.lang.String"), "any case")
        assertEquals("", EntityDbMeta.columnCharsetClause(MYSQL8, "DATETIME(3)", "java.sql.Timestamp"), "not a text column")
        assertEquals("", EntityDbMeta.columnCharsetClause(new MNode("database", [:]), "VARCHAR(255)", "java.lang.String"), "H2 names none")
    }

    @Test
    void theStatementKeepsTheColumnsTypeAndNullabilityAndNamesItsLock() {
        assertEquals("ALTER TABLE AUDIT_FINDING MODIFY COLUMN RECORD_KEY varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin " +
                "NOT NULL, ALGORITHM=COPY, LOCK=SHARED",
                ExactRecordKeys.alterSql("AUDIT_FINDING", "RECORD_KEY", [columnType: "varchar(255)", nullable: "NO"]))
        assertTrue(ExactRecordKeys.alterSql("T", "C", [columnType: "varchar(100)", nullable: "YES"]).contains("varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,"))
    }

    @Test
    void offMysqlThereIsNothingToDo() {
        Connection conn = DriverManager.getConnection("jdbc:h2:mem:exact_record_keys;DB_CLOSE_DELAY=-1", "sa", "")
        try {
            conn.createStatement().withCloseable { it.execute("CREATE TABLE AUDIT_FINDING (RECORD_KEY VARCHAR(255) NOT NULL)") }
            Map out = ExactRecordKeys.apply(conn, ExactRecordKeys.TARGETS, false)
            assertEquals([messages: ["H2 compares these columns exactly already; nothing to do."], converted: 0], out)
        } finally {
            conn.close()
        }
    }

    @Test
    void theListAndTheEntityModelNameTheSameTwoColumns() {
        assertEquals(["AUDIT_FINDING.RECORD_KEY", "SYNC_PULSE_PRESENT_KEY.RECORD_KEY"], ExactRecordKeys.TARGETS.collect { "${it.table}.${it.column}".toString() })
        Map<String, String> exact = [:]
        new File("entity").listFiles().findAll { it.name.endsWith("Entities.xml") }.each { File f ->
            new XmlSlurper().parse(f).entity.each { e ->
                e.field.findAll { it.@type.text() == "text-medium-exact" }.each { fld ->
                    exact.put(e.@'entity-name'.text() as String, fld.@name.text() as String)
                }
            }
        }
        // A field first made text-medium-exact (its entity new in that change) is created binary on every database, so no
        // old table holds it as utf8_general_ci and it needs no TARGETS entry. Only a field whose type CHANGED to exact on an
        // existing table belongs in TARGETS; adding one here is a claim that its table never existed before.
        Map<String, String> bornExact = [RunRecordAcknowledgement: "recordKey"] // DAR-BE-450, cb195ce1: new entity
        assertEquals([AuditFinding: "recordKey", SyncPulsePresentKey: "recordKey"] + bornExact, exact,
                "a text-medium-exact field an old database still has as utf8_general_ci needs an ExactRecordKeys.TARGETS entry")
    }

    /** The sql-type darpan's MoquiConf.xml gives text-medium-exact on mysql8. */
    private static String mysql8ExactSqlType() {
        def conf = new XmlSlurper().parse(new File("MoquiConf.xml"))
        def type = conf.'database-list'.database.find { it.@name == "mysql8" }.'database-type'.find { it.@type == "text-medium-exact" }
        String sqlType = type.@'sql-type'.text()
        assertEquals("VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin", sqlType)
        return sqlType
    }
}
