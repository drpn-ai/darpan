package darpan.security

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * P0 #4 — fail-mode ratchet for bare {@code .disableAuthz(} calls in production Groovy.
 *
 * <p>Scans every {@code .groovy} file under
 * {@code runtime/component/darpan/src/main/groovy/darpan/} and counts occurrences of the
 * literal string {@code .disableAuthz(}, excluding the two allowlisted files that are
 * <em>permitted</em> to contain bare calls:</p>
 * <ul>
 *   <li>{@code TenantScopedFinder.groovy} — the new canonical finder; its internal calls are
 *       intentional and form the migration target.</li>
 *   <li>{@code TenantAccessSupport.groovy} — low-level authz helper; its calls are
 *       framework-level and already reviewed.</li>
 * </ul>
 *
 * <p><strong>Step 5 (complete) — explicit allowlist of kept-bare sites:</strong></p>
 * <ul>
 *   <li>{@code facade/common/FacadeSupport.groovy:32} — test-stub guard pattern;
 *       {@code findGlobalUnscoped} would bypass the {@code metaClass.respondsTo} guard
 *       needed for lightweight test stubs. KEPT BARE (entity read, guarded).</li>
 *   <li>{@code facade/reconciliation/ReconciliationOutputSupport.groovy:140} — complex
 *       pre-built finder with a {@code condition("in", pathCandidates)} list; caller does
 *       the ownership check after. KEPT BARE (entity read, guarded by caller).</li>
 *   <li>{@code facade/reconciliation/AutomationSaveSupport.groovy:216} — service call
 *       {@code ec.service.sync()...disableAuthz().call()}; not an entity read. KEPT BARE.</li>
 *   <li>{@code facade/reconciliation/ReconciliationSavedRunSupport.groovy:806} — service call.
 *       KEPT BARE.</li>
 *   <li>{@code facade/reconciliation/ReconciliationSavedRunSupport.groovy:839} — service call.
 *       KEPT BARE.</li>
 *   <li>{@code facade/reconciliation/runSavedRunDiff.groovy:110} — service call. KEPT BARE.</li>
 *   <li>{@code reconciliation/automation/AutomationExecutionSupport.groovy:597,755,763,775} —
 *       service calls guarded by {@code metaClass.respondsTo}. KEPT BARE (4 sites).</li>
 *   <li>{@code reconciliation/automation/SftpAutomationSupport.groovy:400} — service call
 *       guarded by {@code metaClass.respondsTo}. KEPT BARE.</li>
 *   <li>{@code reconciliation/notification/TenantNotificationSupport.groovy:104} — service call.
 *       KEPT BARE.</li>
 *   <li>{@code migration/AutomationFilterCopySupport.groovy} — DAR-BE-338 one-time cross-tenant migration write; creates
 *       {@code ReconciliationAutomationSourceFilter} rows via {@code ec.service.sync()...call()}. Its reads route through
 *       {@code TenantScopedFinder.findGlobalUnscoped} with the automation's own companyUserGroupId. KEPT BARE.</li>
 * </ul>
 *
 * <p><strong>Ratchet rule (step 5 — fail-mode):</strong> the count MUST equal {@code BASELINE}
 * exactly. Any new bare call outside the allowlist fails the build; any unexplained removal
 * also fails (forces a conscious BASELINE update when an allowlisted site is finally
 * migrated).</p>
 */
class DisableAuthzRatchetTest {

    /**
     * Frozen allowlist floor as of P0 #4 step 5 (2026-06-27): all entity reads migrated to
     * {@link darpan.facade.common.TenantScopedFinder}. Lowered 12 -> 11 by DAR-295 (Phase 3), which
     * collapsed the two per-system ensureVirtual{HotWax,Shopify}OrdersRemote builders in
     * ReconciliationSavedRunSupport into one registry-driven ensureVirtualApiOrdersRemote (net -1 bare
     * service call). Raised 11 -> 12 by the exclusion-filter backfill (Task 13,
     * {@code AutomationFacadeSupport.backfillAutomationExcludeFilters}): one new bare service-call
     * write (create a filter row for a pre-existing automation) that has no
     * {@code TenantScopedFinder} write equivalent; its own reads use
     * {@code findGlobalUnscoped} instead and add nothing. Raised 12 -> 15 by the migration
     * supervisor (2026-08-20, {@code migration/MigrationSupervisorSupport}): three new bare
     * service-call sites — the registered-migration invocation and two {@code record#MigrationRun}
     * ledger writes — none of which has a {@code TenantScopedFinder} equivalent, since that finder
     * wraps reads only. All five entity reads in that class use {@code findGlobalUnscoped}.
     * Remaining calls are service calls
     * (guarded {@code metaClass.respondsTo} patterns) or the two entity-read sites that cannot
     * safely use {@code findGlobalUnscoped} without breaking test-stub compatibility
     * ({@code FacadeSupport:32}, {@code ReconciliationOutputSupport:140}). See class Javadoc
     * for the full per-site breakdown.
     *
     * <p>Lowered 15 -&gt; 14 (2026-08-26) by the reconciliation-pipeline unification, step 3
     * ({@code 2026-08-26-reconciliation-pipeline-unification-design}). Bringing the missing-diff
     * verification pass to the scheduled path needed an authz-relaxed lookup dispatch; rather than
     * add a fourth copy of the guarded {@code metaClass.respondsTo} pattern to
     * {@code AutomationExecutionSupport}, the two byte-identical existing copies
     * ({@code callRuleSetCompareScope}, {@code callExecuteAutomationService}) and the new caller were
     * collapsed onto one audited {@code dispatchInternalService} seam — net -1 site, and one place to
     * audit instead of three.</p>
     */
    // 15 since DAR-BE-116: AutomationExecutionSupport.startParallelSourceExtract's worker mirrors the run thread's authz
    // state (disables only when the caller already has it disabled), so side 2 reads the connector registry as side 1 does.
    // 16 since DAR-BE-303: EmailCopy.unguarded: anonymous reads of EmailCopyBlock config rows and the validated subject write
    // (an anonymous password-reset send has no authz on them); one site, restored in finally, no tenant data touched.
    // 15 since DAR-BE-318 3b-2c: the exclusion-filter backfill's create write went with the retired automation filter table.
    // 17 since DAR-BE-334: two authz lifts with no finder equivalent, each restored in finally. QuerySourceScope.withTenant
    // runs a query's read as its owner inside the owner's own tenant (checked first), so the existing tenant-checked readers
    // need no per-entity grant; QueryMigration's one-time copy of every tenant's old scripts runs with no user.
    // 18 since DAR-BE-338: AUTOMATION_FILTER_COPY's create write (migration/AutomationFilterCopySupport) rebuilds each automation's
    // own filter rows from its run, cross-tenant, pinned to the automation's tenant; TenantScopedFinder wraps reads only. KEPT BARE.
    // 33 since DAR-BE-374 (ID index; shipped in 3.5.0 with this ratchet red, re-baselined after review in 3.5.3): 15 sites in
    // darpan/idindex, none tenant-blind. Tenant reads filter on companyUserGroupId explicitly (the tenant filter is skipped
    // with authz off): IdIndexSearch.liveDeps byIdNorm and byRecord (2), IdIndexDatasetHook's cursor read (1). Product
    // configuration, not tenant data: IdIndexCatalog's IdIndexSource/IdIndexField reads and field checks (4). Writes keyed by the
    // tenant's own rows: IdIndexCatalog.markForReindex (1), IdIndexRunHook's connection read by its primary key (1),
    // IdIndexDatasetHook and IdIndexer restoring authz in finally around the indexing write (2). The nightly
    // maintain_IdIndex_nightly job, cross-tenant by design with no user: IdIndexMaintain's source and cursor reads (2) and the
    // sweep's select and delete of rows past darpan.idindex.months (2). KEPT BARE.
    // 34 since DAR-BE-320: AuditSharedReadSupport.inNewTransaction, the shared morning read's own bookkeeping row written by
    // a scheduled run with no user; its reads go through TenantScopedFinder with the row's tenant checked. Restored in finally.
    // 35 since DAR-BE-444 (d): AuditHandOffSupport.write, the audit run's own hand-off rows (AuditHandOff) written by a scheduled
    // run with no user, as AuditSharedReadSupport's; its reads go through TenantScopedFinder.findGlobalUnscoped with an explicit
    // companyUserGroupId condition. Restored in finally.
    // 36 since DAR-BE-035: DataDefinedExtract's connection-fields service call (a system's own component refreshes an expiring
    // sign-in, a Darpan-app Shopify install's one-hour token, before the read signs). A service call, not an entity read; the
    // configId it passes is the config this read already checked for the run's tenant (canTenantUseConfig), and a scheduled
    // run has no user. The lift is that one call's (ServiceCallSync.disableAuthz). KEPT BARE.
    static final int BASELINE = 36

    /**
     * Allowlisted files matched by their path <em>relative to srcRoot</em>
     * (e.g. {@code facade/common/TenantScopedFinder.groovy}) so that a same-named file in
     * another package cannot accidentally inherit the exemption.
     */
    private static final List<String> ALLOWLISTED_FILES = [
            "facade/common/TenantScopedFinder.groovy",
            "facade/common/TenantAccessSupport.groovy",
    ]

    @Test
    void bareDisableAuthzCountIsWithinRatchetBaseline() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        Path srcRoot = backendRoot.resolve("runtime/component/darpan/src/main/groovy/darpan")

        assertTrue(Files.exists(srcRoot),
                "Could not locate darpan src root at ${srcRoot}; check resolveBackendRoot()")

        int count = 0
        List<String> violations = []

        Files.walk(srcRoot)
                .filter { Path p -> p.toString().endsWith(".groovy") }
                .filter { Path p -> !ALLOWLISTED_FILES.contains(srcRoot.relativize(p).toString()) }
                .forEach { Path p ->
                    String content = p.toFile().text
                    int fileCount = content.count(".disableAuthz(")
                    if (fileCount > 0) {
                        count += fileCount
                        violations << "${srcRoot.relativize(p)} (${fileCount})"
                    }
                }

        assertTrue(count == BASELINE,
                "Bare .disableAuthz( count ${count} does not match ratchet BASELINE ${BASELINE}. " +
                "If count > BASELINE: a new unscoped call was added outside the allowlist — route it through TenantScopedFinder. " +
                "If count < BASELINE: an allowlisted site was migrated — lower BASELINE to match. " +
                "Sites: ${violations}")
    }

    /**
     * DAR-BE-328. {@code setAnonymousAuthorizedAll} lifts authorization for the anonymous user on the whole thread, so a
     * new call in production Groovy is a bypass like a bare disableAuthz. The one site is SyncPulseSupport, the pulse's
     * own frame on RunAdmission's pool (an anonymous login, an artifact authorized for all, both undone in finally).
     * Same fail-mode rule: the count must equal the baseline exactly.
     */
    static final int ANONYMOUS_AUTHORIZED_ALL_BASELINE = 1

    @Test
    void setAnonymousAuthorizedAllCountIsWithinRatchetBaseline() {
        Path srcRoot = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component/darpan/src/main/groovy/darpan")
        assertTrue(Files.exists(srcRoot), "Could not locate darpan src root at ${srcRoot}; check resolveBackendRoot()")

        int count = 0
        List<String> sites = []
        Files.walk(srcRoot).filter { Path p -> p.toString().endsWith(".groovy") }.forEach { Path p ->
            int n = p.toFile().text.count("setAnonymousAuthorizedAll(")
            if (n > 0) {
                count += n
                sites << "${srcRoot.relativize(p)} (${n})".toString()
            }
        }
        assertTrue(count == ANONYMOUS_AUTHORIZED_ALL_BASELINE,
                "setAnonymousAuthorizedAll( count ${count} does not match BASELINE ${ANONYMOUS_AUTHORIZED_ALL_BASELINE}. " +
                "If count > BASELINE: a new authorization lift was added; use the pulse frame or a scoped finder. " +
                "If count < BASELINE: a site was removed; lower BASELINE. Sites: ${sites}")
    }

    /**
     * DAR-BE-075. The test above only ever watched darpan's Groovy, so a bypass written in service XML
     * ({@code <set from="ec.entity.find(..).disableAuthz()..">} or {@code <service-call disable-authz="true">})
     * or in any other Darpan component grew unseen — and moving Groovy into XML actions (DAR-BE-074) would
     * have hidden the sites it moved. Same fail-mode rule: each count must equal its baseline exactly.
     * Counts are frozen at 2026-10-19; none is a known leak — the point is that growth is now visible. darpan-agent was
     * added by DAR-BE-263 (2026-11-13), moqui-gql (its own repo) by DAR-BE-267 (2026-11-13). moqui-sftp (third-party
     * upstream) stays outside the gate.
     */
    static final Map<String, Integer> COMPONENT_BASELINES = [
            // 66 again since DAR-BE-338: save#Automation and delete#Automation clear the automation's own filter rows again.
            // 65 since DAR-OPS-029 S22: save#Automation's saved-run guard reuses the automation row it already read.
            // 64 since DAR-OPS-029 S99-079: save#RuleSet deleted (its anyRuleSet existence read went with it).
            // 54 since DAR-OPS-029 S99-019/S99-040: the automation row's 10 source and execution reads (list, get, save, pause,
            // resume, run#Automation) moved to AutomationRowSupport, tenant-scoped through TenantScopedFinder.
            // 46 since DAR-OPS-029 S99-042: the eight lifecycle switches' row reads moved to TenantAccessSupport.ownedRowForWrite.
            "darpan service+screen XML .disableAuthz("            : 45, // DAR-BE-279/280: 3 tenant-blind finds -> TenantScopedFinder; DAR-BE-479: migrate#ChatSpaceWebhookUrls reads by SQL (LegacyChatWebhookCopy), -1
            // 35 again since DAR-BE-338: save#Automation creates the automation's own filter rows again.
            // 36 since DAR-BE-374 (re-baselined in 3.5.3): IdIndexFacadeServices save#TenantIdIndexField stores the tenant's own
            // field after requireActiveTenantWriteAccess, companyUserGroupId set to the active tenant.
            "darpan service+screen XML disable-authz=\"true\""    : 36,
            // DAR-BE-318: script/rules/RulesTenantGuard.xml, the moqui-rules write guard the rules.* EECAs run. Its one
            // unfiltered read (rulesGuardFind) loads the row written, or a row it names, by primary key to check its owner.
            // 2 since DAR-OPS-029 S35: script/rules/RuleChildTenantStamp.xml (stampFind), run by entity/RuleChildTenant.eecas.xml,
            // reads a rule-set child's parent by primary key to copy its tenant; filtered, a caller of another or no tenant
            // would leave the child blank and invisible to every tenant.
            "darpan script XML .disableAuthz("                    : 2,
            // 5 since DAR-BE-420: delete#HotWaxOmsRestSourceConfig's hard delete (run with authz disabled) is gone; it bins.
            "darpan-hotwax Groovy .disableAuthz("                 : 5,
            "darpan-hotwax service+screen XML .disableAuthz("     : 0,
            "darpan-hotwax service+screen XML disable-authz=\"true\"": 0,
            // 1 since DAR-BE-420: ShopifyInstallSupport.withAuthzLifted (DAR-BE-275), the one helper for writing a ShopifyAuthConfig
            // row with no session (the install callback after state + HMAC; a token refresh in a scheduled run). The second site,
            // delete#ShopifyAuthConfig's hard delete, is gone: a delete bins the row (ConnectionBin, owner-pinned update).
            "shopify-darpan Groovy .disableAuthz("                : 1,
            "shopify-darpan service+screen XML .disableAuthz("    : 0,
            "shopify-darpan service+screen XML disable-authz=\"true\"": 0,
            // 5 since DAR-BE-111: extractNetSuiteOrders asks lookup#HotWaxOmsOrderStatuses for each page's HotWax status. A
            // service-call bypass, tenant-pinned by the query row's own companyUserGroupId (the trusted run owner, checked by
            // the lookup's config gate); a scheduled extract may run with no signed-in user to authorize it.
            // 6 since DAR-BE-245 (baselined by DAR-BE-263): the same lookup again, asking where ship groups ship from for
            // orders with 2+ completed groups; the same tenant pin (the query row's companyUserGroupId).
            // 7 since DAR-BE-320: an audit's read by change asks read#HotWaxOmsChangedOrderIds for the orders HotWax changed
            // since its start; the same tenant pin (the query row's companyUserGroupId) as the two lookups above.
            "netsuite-darpan Groovy .disableAuthz("               : 7,
            "netsuite-darpan service+screen XML .disableAuthz("   : 0,
            "netsuite-darpan service+screen XML disable-authz=\"true\"": 0,
            "database-darpan Groovy .disableAuthz("               : 10,
            "database-darpan service+screen XML .disableAuthz("   : 0,
            "database-darpan service+screen XML disable-authz=\"true\"": 0,
            // DAR-BE-263: darpan-agent joined the gate at 0 in every scope (its Groovy reads go through TenantScopedFinder
            // and its service XML carries no bypass), so its first bypass is a conscious baseline change.
            "darpan-agent Groovy .disableAuthz("                  : 0,
            "darpan-agent service+screen XML .disableAuthz("      : 0,
            "darpan-agent service+screen XML disable-authz=\"true\"": 0,
            // DAR-BE-267: moqui-gql joined at its counts that day. Groovy 4 (GqlEngine): three caller-profile lookups
            // (GqlCallerProfileMember/GqlCallerProfile, global governor config) and the query-shape check in the query
            // log writer. XML 4: resolve#ApiKey's lookup by digest and its lastUsedDate write (anonymous realm), and
            // GqlMonitorServices' two cross-caller reads of the query log and its stats bins.
            "moqui-gql Groovy .disableAuthz("                     : 4,
            "moqui-gql service+screen XML .disableAuthz("         : 4,
            "moqui-gql service+screen XML disable-authz=\"true\"": 0,
    ]

    @Test
    void everyComponentAndXmlBypassCountIsWithinItsRatchetBaseline() {
        Path componentRoot = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component")
        Map<String, Integer> counts = [:]
        Map<String, List<String>> sites = [:]

        ["darpan", "darpan-hotwax", "shopify-darpan", "netsuite-darpan", "database-darpan", "darpan-agent", "moqui-gql"].each { String component ->
            Path root = componentRoot.resolve(component)
            assertTrue(Files.exists(root), "Could not locate component ${component} at ${root}")
            if (component != "darpan") {
                tally(counts, sites, componentRoot, "${component} Groovy .disableAuthz(", [root.resolve("src/main/groovy")], ".groovy", ".disableAuthz(")
            }
            List<Path> xmlDirs = [root.resolve("service"), root.resolve("screen")]
            tally(counts, sites, componentRoot, "${component} service+screen XML .disableAuthz(", xmlDirs, ".xml", ".disableAuthz(")
            tally(counts, sites, componentRoot, "${component} service+screen XML disable-authz=\"true\"", xmlDirs, ".xml", 'disable-authz="true"')
            if (component == "darpan") {
                tally(counts, sites, componentRoot, "darpan script XML .disableAuthz(", [root.resolve("script")], ".xml", ".disableAuthz(")
            }
        }

        assertTrue(counts.keySet() == COMPONENT_BASELINES.keySet(),
                "ratchet scopes drifted from the baselines: counted ${counts.keySet()}, baselined ${COMPONENT_BASELINES.keySet()}")
        List<String> mismatches = COMPONENT_BASELINES.findAll { String scope, Integer baseline -> counts[scope] != baseline }
                .collect { String scope, Integer baseline -> "${scope}: ${counts[scope]} vs baseline ${baseline} — sites: ${sites[scope]}".toString() }
        assertTrue(mismatches.isEmpty(),
                "Authz-bypass count changed. If it grew: a new bypass was added — route reads through TenantScopedFinder " +
                "(findGlobalUnscoped with a reason, or a tenant-scoped finder) and justify any service-call bypass. " +
                "If it shrank: a bypass was removed — lower that baseline to match.\n  " + mismatches.join("\n  "))
    }

    private static void tally(Map<String, Integer> counts, Map<String, List<String>> sites, Path labelRoot, String scope,
                              List<Path> dirs, String extension, String needle) {
        int total = 0
        List<String> found = []
        dirs.findAll { Files.exists(it) }.each { Path dir ->
            Files.walk(dir).filter { Path p -> p.toString().endsWith(extension) }.forEach { Path p ->
                int n = p.toFile().text.count(needle)
                if (n > 0) {
                    total += n
                    found << "${labelRoot.relativize(p)} (${n})".toString()
                }
            }
        }
        counts[scope] = total
        sites[scope] = found
    }
}
