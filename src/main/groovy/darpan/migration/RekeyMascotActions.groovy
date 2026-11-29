package darpan.migration

import java.sql.Connection
import java.sql.PreparedStatement

/**
 * DAR-UI-167. Mascot control entries (AppContentEntry MASCOT_ACTION, source SEED) were keyed by the control's visible name
 * ("stop run"); since this release they are keyed by a stable id ("stop-run") and answer the control by its data-testid.
 * The seed load inserts each id row and leaves the name row behind, retired (its seed mark is not CURRENT, so it is no
 * longer served): an admin's edit on it would be lost. The registered migration REKEY_MASCOT_ACTIONS (migrate#RekeyMascotActions)
 * carries each edit to its id row, once, under these rules:
 * <ol>
 *   <li>only after the release with the ids has loaded: the name row's mark is stale and the id row is a SEED row with the
 *       CURRENT mark; otherwise the pair waits;</li>
 *   <li>an edit (title, body, aliases, hidden) moves to the id row with who changed it and when; the name row is deleted
 *       after, so a run cut off between the two leaves both rows edited the same, which the next run finishes;</li>
 *   <li>words are never overwritten: when both rows carry different edits, both are kept and listed for a person to settle in
 *       the admin app;</li>
 *   <li>an unedited name row is deleted (it is retired and says nothing the id row does not).</li>
 * </ol>
 * KEYS is frozen: the ids shipped and never change (darpan-ui mascotActionIds.json guards them). Pattern rows
 * ({@code pattern:...}) and admin rows ({@code admin:...}) keep their keys. A dry run names each pair it finds and what it
 * would do, then counts. Idempotent: a carried pair has no name row next time. No schema change.
 */
class RekeyMascotActions {

    static final String KIND = "MASCOT_ACTION"
    static final String TABLE = "APP_CONTENT_ENTRY"

    /** The name key each id replaced (DAR-UI-167, darpan-ui 1:1 with MASCOT_ACTIONS at the re-key). */
    static final Map<String, String> KEYS = [
            '+ add tenant': 'add-tenant',
            'add a condition': 'add-a-condition',
            'add a config': 'add-a-config',
            'add a line': 'add-a-line',
            'add a passkey': 'add-a-passkey',
            'add check': 'add-check',
            'add child conclusion': 'add-child-conclusion',
            'add column': 'add-column',
            'add conclusion': 'add-conclusion',
            'add conclusion code': 'add-conclusion-code',
            'add condition': 'add-condition',
            'add data': 'add-data',
            'add exception': 'add-exception',
            'add field row': 'add-field-row',
            'add filter': 'add-filter',
            'add finding': 'add-finding',
            'add match rule': 'add-match-rule',
            'add next question': 'add-next-question',
            'add passkey': 'add-passkey',
            'add peak period': 'add-peak-period',
            'add pre-action': 'add-pre-action',
            'add question': 'add-question',
            'add recovery email': 'add-recovery-email',
            'add rule': 'add-rule',
            'add space': 'add-space',
            'add statement': 'add-statement',
            'add sync pair': 'add-sync-pair',
            'add this exception': 'add-this-exception',
            'add this filter': 'add-this-filter',
            'add this finding': 'add-this-finding',
            'after each run': 'after-each-run',
            'another account': 'another-account',
            'approve change': 'approve-change',
            'approve cli sign-in': 'approve-cli-sign-in',
            'ask for a query': 'ask-for-a-query',
            'ask why': 'ask-why',
            'audit settings': 'audit-settings',
            'automation is paused': 'automation-is-paused',
            'automation is running': 'automation-is-running',
            'back to audit settings': 'back-to-audit-settings',
            'back to automations': 'back-to-automations',
            'back to home': 'back-to-home',
            'back to hotwax settings': 'back-to-hotwax-settings',
            'back to netsuite settings': 'back-to-netsuite-settings',
            'back to peak periods': 'back-to-peak-periods',
            'back to pulses': 'back-to-pulses',
            'back to queries': 'back-to-queries',
            'back to run': 'back-to-run',
            'back to run editor': 'back-to-run-editor',
            'back to runs': 'back-to-runs',
            'back to shopify settings': 'back-to-shopify-settings',
            'back to sync pulse': 'back-to-sync-pulse',
            'back to tenant settings': 'back-to-tenant-settings',
            'back to the audit': 'back-to-the-audit',
            'back to the run': 'back-to-the-run',
            'cancel changes': 'cancel-changes',
            'cancel run': 'cancel-run',
            'change notifications': 'change-notifications',
            'change password': 'change-password',
            'change recovery email': 'change-recovery-email',
            'change tenant timezone': 'change-tenant-timezone',
            'change this exception': 'change-this-exception',
            'change this filter': 'change-this-filter',
            'change timezone': 'change-timezone',
            'clear peak hours': 'clear-peak-hours',
            'clear record search': 'clear-record-search',
            'close diagnostics': 'close-diagnostics',
            'close question editor': 'close-question-editor',
            'closed findings too': 'closed-findings-too',
            'collapse rule selector': 'collapse-rule-selector',
            'collapse run steps': 'collapse-run-steps',
            'config history': 'config-history',
            'confirm delete': 'confirm-delete',
            'continue with this code': 'continue-with-this-code',
            'create audit': 'create-audit',
            'create new schema': 'create-new-schema',
            'daily schedule': 'daily-schedule',
            'delete automation': 'delete-automation',
            'delete conclusion': 'delete-conclusion',
            'delete filter': 'delete-filter',
            'delete hotwax source': 'delete-hotwax-source',
            'delete netsuite auth profile': 'delete-netsuite-auth-profile',
            'delete peak period': 'delete-peak-period',
            'delete pre-action': 'delete-pre-action',
            'delete query': 'delete-query',
            'delete question': 'delete-question',
            'delete rule': 'delete-rule',
            'delete run': 'delete-run',
            'delete run time': 'delete-run-time',
            'delete schema': 'delete-schema',
            'delete shopify config': 'delete-shopify-config',
            'delete sync pair': 'delete-sync-pair',
            'deny cli sign-in': 'deny-cli-sign-in',
            'disconnect slack': 'disconnect-slack',
            'done with this line': 'done-with-this-line',
            'download saved result': 'download-saved-result',
            'download schema json': 'download-schema-json',
            'edit acknowledgement': 'edit-acknowledgement',
            'edit automation': 'edit-automation',
            'edit conclusions': 'edit-conclusions',
            'edit filters': 'edit-filters',
            'edit hotwax auth': 'edit-hotwax-auth',
            'edit netsuite auth': 'edit-netsuite-auth',
            'edit rules': 'edit-rules',
            'edit run setup': 'edit-run-setup',
            'edit shopify config': 'edit-shopify-config',
            'exclude these values': 'exclude-these-values',
            'excludes values': 'excludes-values',
            'expand rule selector': 'expand-rule-selector',
            'expand run steps': 'expand-run-steps',
            'explain to the agent': 'explain-to-the-agent',
            'export finding': 'export-finding',
            'export findings': 'export-findings',
            'export report': 'export-report',
            'forgot password?': 'forgot-password',
            'hide client id': 'hide-client-id',
            'hide evidence': 'hide-evidence',
            'hide preview': 'hide-preview',
            'hourly summary': 'hourly-summary',
            'import netsuite checks': 'import-netsuite-checks',
            'keep a version now': 'keep-a-version-now',
            'keep as is': 'keep-as-is',
            'keep flagging': 'keep-flagging',
            'keep running': 'keep-running',
            'keep them': 'keep-them',
            'loading…': 'loading',
            'manage passkeys': 'manage-passkeys',
            'more...': 'load-more',
            'move another run': 'move-another-run',
            'move conclusion down': 'move-conclusion-down',
            'move conclusion up': 'move-conclusion-up',
            'new app': 'new-app',
            'new codes': 'new-codes',
            'new conclusion': 'new-conclusion',
            'new conclusion code': 'new-conclusion-code',
            'new query': 'new-query',
            'new statement': 'new-statement',
            'next ›': 'next-warning',
            'not now': 'not-now',
            'notify me': 'notify-me',
            'on schedule': 'on-schedule',
            'on schedule: scheduling needs tenant admin': 'on-schedule-scheduling-needs-tenant-admin',
            'on schedule: set up a schedule first': 'on-schedule-set-up-a-schedule-first',
            'only these values': 'only-these-values',
            'open conclusion unexplained': 'open-conclusion-unexplained',
            'open config history': 'open-config-history',
            'open full config dashboard': 'open-full-config-dashboard',
            'open notifications': 'open-notifications',
            'open peak periods': 'open-peak-periods',
            'open queries': 'open-queries',
            'open run': 'open-run',
            'open sync pulse': 'open-sync-pulse',
            'peak period on': 'peak-period-on',
            'pre actions': 'pre-actions',
            'preview in darpan': 'preview-in-darpan',
            'preview send': 'preview-send',
            'put back my version': 'put-back-my-version',
            'raw record ›': 'raw-record',
            're-check all findings': 're-check-all-findings',
            'read as json': 'read-as-json',
            'reconnect slack': 'reconnect-slack',
            'reject change': 'reject-change',
            'remove field row': 'remove-field-row',
            'rename display name': 'rename-display-name',
            'replace slack token': 'replace-slack-token',
            'resolve finding': 'resolve-finding',
            'retry from last read': 'retry-from-last-read',
            'retry loading schema': 'retry-loading-schema',
            'retrying…': 'retrying',
            'revert change': 'revert-change',
            'run audit': 'run-audit',
            'run automation now': 'run-automation-now',
            'run chart': 'run-chart',
            'run connection diagnostics': 'run-connection-diagnostics',
            'run ruleset': 'run-ruleset',
            'run settings': 'run-settings',
            'running…': 'running',
            'save check': 'save-check',
            'save conclusions': 'save-conclusions',
            'save filter': 'save-filter',
            'save peak period': 'save-peak-period',
            'save query': 'save-query',
            'save question': 'save-question',
            'save refined fields': 'save-refined-fields',
            'save rule': 'save-rule',
            'save run time': 'save-run-time',
            'save sync pair': 'save-sync-pair',
            'send a new code': 'send-a-new-code',
            'send now': 'send-now',
            'send to agent': 'send-to-agent',
            'set up': 'set-up',
            'set up conclusions': 'set-up-conclusions',
            'set up peak periods': 'set-up-peak-periods',
            'set up sync pulse': 'set-up-sync-pulse',
            'show a field': 'show-a-field',
            'show client id': 'show-client-id',
            'show evidence': 'show-evidence',
            'show next month': 'show-next-month',
            'show previous month': 'show-previous-month',
            'show this field': 'show-this-field',
            'sign in': 'sign-in',
            'sign in with your passkey': 'sign-in-with-your-passkey',
            'sign in with your password': 'sign-in-with-your-password',
            'start allowance only': 'start-allowance-only',
            'stop editing': 'stop-editing',
            'stop flagging in rules board ›': 'stop-flagging-in-rules-board',
            'stop run': 'stop-run',
            'stopping run…': 'stopping-run',
            'switch tenant': 'switch-tenant',
            'sync now': 'sync-now',
            'sync pulse on': 'sync-pulse-on',
            'syncing…': 'syncing',
            'turn off': 'turn-off',
            'use a passkey': 'use-a-passkey',
            'use a passkey or security key': 'use-a-passkey-or-security-key',
            'use a recovery code': 'use-a-recovery-code',
            'use password instead': 'use-password-instead',
            'use the app code': 'use-the-app-code',
            'view auth info for source 1': 'view-auth-info-for-source-1',
            'view auth info for source 2': 'view-auth-info-for-source-2',
            'view previous runs': 'view-previous-runs'
    ].asImmutable()

    /** What an admin's edit writes on a SEED row; HIDDEN counts when it is Y. */
    static final List<String> EDIT_COLUMNS = ["TITLE", "BODY", "ALIASES", "HIDDEN"].asImmutable()
    /** Carried with the edit when this database has them. */
    static final List<String> CHANGED_COLUMNS = ["LAST_CHANGED_BY_USER_ID", "LAST_CHANGED_DATE"].asImmutable()

    /** The registered migration, on its own connection with the caller's transaction suspended (as RetiredSeedRows). */
    static Map run(def ec, boolean dryRun) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection conn = ec.entity.getConnection(ec.entity.getEntityGroupName(RetiredSeedRows.GROUP_ENTITY))
            try {
                return apply(conn, KEYS, dryRun)
            } finally {
                conn.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }

    /** [messages, errors, carried, deleted, bothEdited (labels for a person), waiting]. */
    static Map apply(Connection conn, Map<String, String> keys, boolean dryRun) {
        List<String> messages = []
        List<String> bothEdited = []
        int carried = 0, deleted = 0, waiting = 0, absent = 0
        String table = OrphanSchemaDrops.storedName(conn, TABLE, null)
        if (table == null) {
            return [messages: ["${TABLE}: not in this database; nothing to do.".toString()], errors: [], carried: 0, deleted: 0, bothEdited: [], waiting: 0]
        }
        String current = RetiredSeedRows.currentSeedMark(conn)
        String would = dryRun ? "would " : ""
        keys.each { String oldKey, String newKey ->
            Map<String, Object> old = RetiredSeedRows.readRow(conn, table, [CONTENT_KIND: KIND, CONTENT_KEY: oldKey])
            if (old == null) { absent++; return }
            String label = "${KIND} '${oldKey}' -> '${newKey}'"
            if (old.SOURCE != "SEED") { messages << "${label}: kept, not a seed row (source ${old.SOURCE}).".toString(); waiting++; return }
            Map<String, Object> neu = RetiredSeedRows.readRow(conn, table, [CONTENT_KIND: KIND, CONTENT_KEY: newKey])
            if (current == null || old.SEED_MARK == current || neu == null || neu.SOURCE != "SEED" || neu.SEED_MARK != current) {
                messages << "${label}: waits, the release with the new keys has not loaded here (seed ${current ?: 'none recorded'}).".toString()
                waiting++
                return
            }
            Map<String, Object> oldEdit = edits(old), newEdit = edits(neu)
            if (oldEdit && newEdit && oldEdit != newEdit) {
                messages << "${label}: kept both, each edited (old: ${describe(oldEdit)}; new: ${describe(newEdit)}); settle it in the admin app.".toString()
                bothEdited << label
                return
            }
            if (oldEdit && !newEdit) {
                if (!dryRun) update(conn, table, newKey, old)
                carried++
                messages << "${label}: ${would}carry ${describe(oldEdit)}, then ${would}delete the old row.".toString()
            } else {
                messages << "${label}: ${would}delete the old row (${oldEdit ? 'its edit is already on the new row' : 'unedited'}).".toString()
            }
            if (!dryRun) RetiredSeedRows.deleteRow(conn, table, [CONTENT_KIND: KIND, CONTENT_KEY: oldKey])
            deleted++
        }
        messages << ("${TABLE} ${KIND}: ${keys.size()} re-keyed name(s): ${carried} ${would}carry an edit, ${deleted} old row(s) ${would}go, " +
                "${bothEdited.size()} edited on both rows (kept, listed), ${waiting} waiting, ${absent} not in this database.").toString()
        return [messages: messages, errors: [], carried: dryRun ? 0 : carried, deleted: dryRun ? 0 : deleted, bothEdited: bothEdited, waiting: waiting]
    }

    /** The edit columns a row carries: non-empty title, body, aliases; hidden only when Y. */
    static Map<String, Object> edits(Map<String, Object> row) {
        Map<String, Object> out = [:]
        for (String col in EDIT_COLUMNS) {
            Object v = row[col]
            if (col == "HIDDEN" ? v == "Y" : (v != null && v.toString())) out[col] = v
        }
        return out
    }

    private static String describe(Map<String, Object> edit) { edit.keySet()*.toLowerCase().join(", ") }

    /** The old row's edit columns (and who and when, where the table has them) onto the new row. */
    private static void update(Connection conn, String table, String newKey, Map<String, Object> old) {
        List<String> cols = EDIT_COLUMNS + CHANGED_COLUMNS.findAll { old.containsKey(it) }
        PreparedStatement ps = conn.prepareStatement("UPDATE ${table} SET ${cols.collect { "${it} = ?" }.join(', ')} WHERE CONTENT_KIND = ? AND CONTENT_KEY = ?".toString())
        try {
            int i = 1
            for (String col in cols) ps.setObject(i++, old[col])
            ps.setString(i++, KIND)
            ps.setString(i, newKey)
            ps.executeUpdate()
        } finally { ps.close() }
    }
}
