package darpan.facade.reconciliation

import org.moqui.context.ExecutionContext

/**
 * DAR-OPS-029 S99-041: the source checks create#RuleSetRun and save#RuleSetRun share (they had drifted; OC235 settled
 * them). Each check runs for file1 then file2 before the next check, the order both services always used, so the
 * errors of a request that breaks several rules come out the same from both.
 *
 * Both read the service's own trimmed values by name from its context: runNameValue and, for N = 1 and 2,
 * fileNSystemEnumIdValue, fileNSourceTypeEnumIdValue, fileNUsesApiSource, fileNUsesConnectorSource,
 * fileNSystemMessageRemoteIdValue, fileNSourceConfigIdValue, fileNSourceConfigTypeValue, fileNPrimaryIdExpressionValue,
 * fileNPrimaryIdExpressionsValue; and after the lookups fileNSystem, fileNFileType, fileNFileTypeEnumIdValue,
 * fileNSourceType and fileNSystemMessageRemote. A one-system run (scope EVALUATE) has no second side, so nothing that
 * only a second side needs is asked of it.
 */
class RuleSetRunSourceChecks {
    static final String SECOND_SYSTEM_REQUIRED =
            "A comparison run needs a second system. Choose single-sided if this run has one source."

    /** The checks on what was sent, before anything is looked up. Every compared side needs a key, a connector's too. */
    static void addRequestErrors(ExecutionContext ec, Map ctx, boolean oneSystem) {
        List<Integer> compared = oneSystem ? [1] : [1, 2]
        error(ec, !ctx.runNameValue, "runName is required")
        error(ec, !v(ctx, 1, "SystemEnumIdValue"), "file1SystemEnumId is required")
        error(ec, !oneSystem && !v(ctx, 2, "SystemEnumIdValue"), SECOND_SYSTEM_REQUIRED)
        compared.each { int n ->
            error(ec, !v(ctx, n, "PrimaryIdExpressionValue") && keys(ctx, n).isEmpty(), "file${n}PrimaryIdExpression is required")
        }
        [1, 2].each { int n ->
            error(ec, keys(ctx, n).size() > 5, "file${n}PrimaryIdExpressions defines ${keys(ctx, n).size()} fields; the maximum is 5")
        }
        // Two sides may share a system provided they are different sources (two OFBiz instances are both DATABASE); same
        // system AND same source is a self-comparison. create#CsvRun keeps the stricter rule: uploads carry no source config.
        def system1 = v(ctx, 1, "SystemEnumIdValue")
        error(ec, system1 && system1 == v(ctx, 2, "SystemEnumIdValue")
                && (v(ctx, 1, "SourceConfigIdValue") ?: "") == (v(ctx, 2, "SourceConfigIdValue") ?: ""),
                "file1 and file2 are the same source — use a different system or a different source config")
        [1, 2].each { int n ->
            error(ec, v(ctx, n, "SourceTypeEnumIdValue") && !v(ctx, n, "UsesConnectorSource"),
                    "file${n}SourceTypeEnumId '${v(ctx, n, "SourceTypeEnumIdValue")}' is not supported")
        }
        // A config id is an endpoint too (a NetSuite SuiteQL query, an OMS GraphQL config).
        compared.each { int n ->
            error(ec, v(ctx, n, "UsesApiSource") && !v(ctx, n, "SystemMessageRemoteIdValue") && !v(ctx, n, "SourceConfigIdValue"),
                    "file${n} API source requires an endpoint")
        }
        // A database source has no HTTP endpoint: it is located by its sourceConfigId (the DatabaseSourceQuery id).
        [1, 2].each { int n ->
            error(ec, v(ctx, n, "SourceTypeEnumIdValue") == ReconciliationSavedRunSupport.SOURCE_TYPE_DB && !v(ctx, n, "SourceConfigIdValue"),
                    "file${n} database source requires sourceConfigId (the DatabaseSourceQuery id)")
        }
    }

    /** The checks on what the lookups found; {@code verb} is "creating" or "saving". */
    static void addLookupErrors(ExecutionContext ec, Map ctx, boolean oneSystem, String verb) {
        List<Integer> compared = oneSystem ? [1] : [1, 2]
        compared.each { int n ->
            error(ec, v(ctx, n, "System") == null, "file${n}SystemEnumId '${v(ctx, n, "SystemEnumIdValue")}' is not valid")
        }
        compared.each { int n ->
            error(ec, !v(ctx, n, "UsesConnectorSource") && v(ctx, n, "FileType") == null,
                    "file${n}FileTypeEnumId '${v(ctx, n, "FileTypeEnumIdValue")}' is not valid")
        }
        [1, 2].each { int n ->
            error(ec, v(ctx, n, "UsesConnectorSource") && v(ctx, n, "SourceType") == null,
                    "file${n}SourceTypeEnumId '${v(ctx, n, "SourceTypeEnumIdValue")}' is not valid. Load Darpan upgrade data before ${verb} API- or database-backed runs.")
        }
        [1, 2].each { int n ->
            def remoteId = v(ctx, n, "SystemMessageRemoteIdValue")
            error(ec, remoteId && v(ctx, n, "SystemMessageRemote") == null && !ReconciliationSavedRunSupport.isVirtualApiOrdersRemote(
                    v(ctx, n, "SystemEnumIdValue"), remoteId, v(ctx, n, "SourceConfigTypeValue")),
                    "file${n}SystemMessageRemoteId '${remoteId}' was not found")
        }
    }

    private static def v(Map ctx, int n, String name) {
        return ctx.get("file${n}${name}".toString())
    }

    private static List keys(Map ctx, int n) {
        return (v(ctx, n, "PrimaryIdExpressionsValue") ?: []) as List
    }

    private static void error(ExecutionContext ec, boolean failed, Object message) {
        if (failed) ec.message.addError(message.toString())
    }
}
