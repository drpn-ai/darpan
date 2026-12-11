package darpan.admin.system

import groovy.transform.CompileDynamic

import java.sql.Connection
import java.util.concurrent.ThreadPoolExecutor

/**
 * DAR-ADMIN-017. The Moqui side of admin.SystemAdminServices: the connection the SQL runner reads on (with its test seam)
 * and the server facts the closed Moqui tools app's System dashboard used to show. The guards themselves are in
 * {@link SqlReadOnlyRunner}, which needs no Moqui.
 */
@CompileDynamic
class SystemAdminSupport {
    /** The app's own entity group: the runner reads where the app's tables are. */
    static final String APP_GROUP_ENTITY = "darpan.admin.AdminAuditLog"

    /** Test seam: a connection to use instead of one from the app's pool. Null in production. */
    static Closure<Connection> sqlConnection = null

    static void resetForTests() { sqlConnection = null }

    /**
     * Runs a checked statement on the app's own datasource (Aditi 2026-12-11: no separate SELECT-only DB user). The
     * connection comes straight from the pool, never through ec.entity.getConnection, which hands back a transaction's
     * stashed connection: the runner's READ ONLY and rollback must never touch a caller's work. A caller's transaction is
     * suspended around it, so the pool cannot enlist the connection in it either.
     */
    static Map query(def ec, String sql, int maxRows) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection con = sqlConnection != null ? sqlConnection.call()
                    : ec.entity.getDatasourceFactory(ec.entity.getEntityGroupName(APP_GROUP_ENTITY)).getDataSource().getConnection()
            try {
                return SqlReadOnlyRunner.run(con, sql, maxRows, SqlReadOnlyRunner.TIMEOUT_SECONDS)
            } finally {
                con.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }

    static Map serverInfo(def ec) {
        def factory = ec.factory
        Map statusMap = factory.getStatusMap(true)
        List dataSources = []
        for (Object ds in (statusMap.DataSources ?: [])) {
            dataSources.add(ds instanceof Map ? new LinkedHashMap((Map) ds) + [detail: withoutUrlQuery(((Map) ds).get("detail"))] : ds)
        }
        statusMap.DataSources = dataSources
        return [
            moquiVersion         : statusMap.MoquiFramework,
            versionMap           : factory.versionMap ?: [:],
            components           : factory.getComponentInfoList().collect { [name: it.name, version: it.version, location: it.location] }
                                           .sort { it.name },
            statusMap            : statusMap,
            workerPool           : pool(factory.workerPool),
            jobWorkerPool        : pool(ec.service.jobWorkerPool),
        ]
    }

    /** A JDBC URL's query string can carry a password; the server facts never show it. */
    static Map withoutUrlQuery(Object detail) {
        if (!(detail instanceof Map)) return null
        Map out = new LinkedHashMap()
        for (Map.Entry entry in ((Map) detail).entrySet()) {
            Object v = entry.value
            out.put(entry.key, (entry.key in ["uri", "url"] && v) ? v.toString().replaceFirst('\\?.*$', '') : v)
        }
        return out
    }

    private static Map pool(ThreadPoolExecutor executor) {
        if (executor == null) return null
        return [poolSize: executor.poolSize, activeCount: executor.activeCount, maxPoolSize: executor.maximumPoolSize,
                queueSize: executor.queue.size()]
    }
}
