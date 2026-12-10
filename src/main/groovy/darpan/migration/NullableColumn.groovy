package darpan.migration

import darpan.audit.AcknowledgementNoteMigration

import java.sql.Connection

/**
 * Lets an existing column hold no value. Moqui creates new columns but never relaxes an existing one, so a database made
 * before an entity dropped not-null keeps NOT NULL until a registered migration runs this. Schema only, no row changes.
 * Idempotent: a nullable column is left alone. The statement and its MySQL lessons (MODIFY restates a sized type; DDL runs
 * outside the caller's XA transaction, so that transaction is suspended around it) are AcknowledgementNoteMigration's.
 */
class NullableColumn {

    /** [changed, statement, message, error]. */
    static Map allowNull(def ec, String entityName, String fieldName, boolean dryRun) {
        def ed = ec.entity.getEntityDefinition(entityName)
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection conn = ec.entity.getConnection(ec.entity.getEntityGroupName(entityName))
            try {
                return AcknowledgementNoteMigration.allowNull(conn, ed.getFullTableName() as String, ed.getColumnName(fieldName) as String, dryRun)
            } finally {
                conn.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
