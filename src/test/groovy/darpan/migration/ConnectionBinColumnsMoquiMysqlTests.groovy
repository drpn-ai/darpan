package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import darpan.facade.common.ConnectionBin
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext
import org.moqui.impl.entity.EntityFacadeImpl

import java.nio.file.Paths
import java.sql.Connection

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse

/**
 * DAR-BE-420: the bin's two columns (isArchived, archivedDate) arrive on an existing MySQL database through Moqui's
 * add-missing, nullable, on every connection entity, and a row written before them reads as live (not binned) with no
 * archivedDate, so retention's CONNECTION_BIN purge can never select it. Each connector's commit adds its entity here.
 */
@Tag("mysql")
class ConnectionBinColumnsMoquiMysqlTests {
    /** MySQL enforces the foreign key to USER_GROUP, so the old rows belong to a real tenant group made here. */
    static final String TENANT = "BIN_COLS_TENANT"
    /** Entity, primary key field, a row's other required fields. */
    static final List<List> CONNECTIONS = [
            ["darpan.reconciliation.NsAuthConfig", "nsAuthConfigId", [description: "pre-bin", companyUserGroupId: TENANT]],
            ["darpan.reconciliation.SftpServer", "sftpServerId", [description: "pre-bin", companyUserGroupId: TENANT,
                    host: "sftp.example.test", username: "pre-bin"]],
            ["darpan.shopify.ShopifyAuthConfig", "shopifyAuthConfigId", [description: "pre-bin", companyUserGroupId: TENANT,
                    shopApiUrl: "https://pre-bin.myshopify.com", apiVersion: "2026-01"]],
            ["darpan.hotwax.HotWaxOmsRestSourceConfig", "omsRestSourceConfigId", [description: "pre-bin", companyUserGroupId: TENANT,
                    baseUrl: "https://pre-bin.hotwax.io"]],
            ["darpan.database.DatabaseSourceConfig", "databaseSourceConfigId", [description: "pre-bin", companyUserGroupId: TENANT,
                    host: "db.example.test", databaseName: "orders", username: "pre-bin"]],
    ].asImmutable()

    static ExecutionContext ec

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "connection-bin-columns")
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: TENANT, description: "connection bin columns proof"]).createOrUpdate()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @AfterAll
    static void teardown() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try { ec.entity.find("moqui.security.UserGroup").condition("userGroupId", TENANT).deleteAll() }
        finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void anOldTableGetsBothColumnsNullableAndItsRowsReadAsLive() {
        CONNECTIONS.each { List c ->
            String entity = c[0] as String
            def ed = ((EntityFacadeImpl) ec.entity).getEntityDefinition(entity)
            String table = ed.getFullTableName()
            ec.entity.find(entity).disableAuthz().count()   // the table exists, as on every live database
            withConnection(entity) { Connection con ->
                ["isArchived", "archivedDate"].each { String f ->
                    if (columnNullable(con, table, ed.getColumnName(f)) != null) con.createStatement().execute("ALTER TABLE ${table} DROP COLUMN ${ed.getColumnName(f)}")
                }
                con.createStatement().execute("DELETE FROM ${table} WHERE ${ed.getColumnName(c[1] as String)} = 'BIN_COLS_OLD'")
                con.createStatement().execute("INSERT INTO ${table} (${ed.getColumnName(c[1] as String)}, " +
                        "${((Map) c[2]).keySet().collect { ed.getColumnName(it as String) }.join(', ')}) VALUES ('BIN_COLS_OLD', " +
                        "${((Map) c[2]).values().collect { "'${it}'" }.join(', ')})")
            }

            try {
                // Add-missing as a deploy runs it: at startup (the test datasource leaves runtime add-missing off).
                def meta = ((EntityFacadeImpl) ec.entity).getEntityDbMeta()
                meta.forceCheckTableRuntime(ed)   // forgets this table was checked
                meta.checkTableStartup(ed)

                withConnection(entity) { Connection con ->
                    assertEquals("YES", columnNullable(con, table, ed.getColumnName("isArchived")), "${entity}.isArchived")
                    assertEquals("YES", columnNullable(con, table, ed.getColumnName("archivedDate")), "${entity}.archivedDate")
                }
                def old = ec.entity.find(entity).condition(c[1] as String, "BIN_COLS_OLD").disableAuthz().useCache(false).one()
                assertFalse(ConnectionBin.isBinned(old), "${entity}: a row from before the bin is live")
                assertEquals(null, old.archivedDate, "${entity}: no archivedDate, so retention can never take it")
            } finally {
                withConnection(entity) { Connection con ->
                    con.createStatement().execute("DELETE FROM ${table} WHERE ${ed.getColumnName(c[1] as String)} = 'BIN_COLS_OLD'")
                }
            }
        }
    }

    private static String columnNullable(Connection c, String table, String column) {
        def ps = c.prepareStatement("""SELECT IS_NULLABLE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?""")
        ps.setString(1, table)
        ps.setString(2, column)
        def rs = ps.executeQuery()
        return rs.next() ? rs.getString(1) : null
    }

    /** A connection outside any transaction (DDL and information_schema reads). */
    private static void withConnection(String entity, Closure work) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection c = ec.entity.getConnection(ec.entity.getEntityGroupName(entity))
            try { work.call(c) } finally { c.close() }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
