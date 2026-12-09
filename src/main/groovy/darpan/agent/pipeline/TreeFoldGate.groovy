package darpan.agent.pipeline

import darpan.config.DarpanSettings
import darpan.reconciliation.conclusion.ConclusionConditionSupport

/**
 * DAR-OPS-034 (A8). Whether a fold may apply with no yes (Aditi 2026-12-08: "if a borrow happens more than 3 times..
 * automatically add it to the tree and reorganize the tree if needed"). The safety is one invariant the server checks, never
 * the model's judgment: the fold moves reasoning from borrowing into the run's tree, and no row's answer changes. Pure: the
 * caller (TreeFold) supplies the backtest of the candidate tree, the live and candidate trees (get#RunConclusions nodes), the
 * code's borrow count on the run, today's folds and the last refusal. Spec: docs/superpowers/specs/2026-12-07-agent-loops-design.md,
 * section 6a, "Folding borrows into the tree, automatically".
 *
 * <p>Two kinds of refusal. A held one (off, not past 3 borrows, refused or reverted lately, a daily cap) waits and is not
 * recorded. A broken one fails the invariant on the run's last result; TreeFold records it, and the same code on the same run
 * is not tried again for retryAfterDays.</p>
 *
 * <p>A folded node (one of the code, added or changed) writes no words and nothing that runs (fix round 1, Aditi's rule that no
 * borrow or fold wording reaches a tenant): it sets its conditions, cause, bucket and outcome; any engine, suggested filter,
 * owner or question is refused unless the node already had it. Its fix is copied verbatim (from a node of the code in the
 * tree, or a fix the tenant wrote for the code on any run), or blank; each condition's label is its own field, operator and
 * values (checkLabelOf), or copied from the same condition in the tree. Refused rather than stripped: the tree the backtest
 * checked is the tree that is saved, and a draft carrying words is a draft to look at, not to clean up.</p>
 */
class TreeFoldGate {
    static final String ENABLED = 'darpan.fold.enabled'
    static final String MAX_PER_RUN_PER_DAY = 'darpan.fold.maxPerRunPerDay'
    static final String MAX_PER_TENANT_PER_DAY = 'darpan.fold.maxPerTenantPerDay'
    static final String RETRY_AFTER_DAYS = 'darpan.fold.retryAfterDays'
    /** A code is folded only once the run has borrowed it more than this many times in all. */
    static final int BORROWS_BEFORE_FOLD = 3
    /** The next run's ceiling on rows the tree concludes with the folded code, whatever was folded. */
    static final int NEXT_RUN_CEILING = 50
    static final String HIDE = "HIDE"
    static final String EXPECTED = "EXPECTED"
    private static final long DAY_MILLIS = 86_400_000L

    static final class Settings {
        final boolean enabled
        final int maxPerRunPerDay
        final int maxPerTenantPerDay
        final int retryAfterDays
        Settings(boolean enabled, int maxPerRunPerDay, int maxPerTenantPerDay, int retryAfterDays) {
            this.enabled = enabled; this.maxPerRunPerDay = maxPerRunPerDay; this.maxPerTenantPerDay = maxPerTenantPerDay
            this.retryAfterDays = retryAfterDays
        }
    }

    static Settings current() {
        return new Settings(DarpanSettings.booleanValue(ENABLED), DarpanSettings.intValue(MAX_PER_RUN_PER_DAY),
                DarpanSettings.intValue(MAX_PER_TENANT_PER_DAY), DarpanSettings.intValue(RETRY_AFTER_DAYS))
    }

    /** Why a fold does not apply: a code (OFF, RECAUSED, ...), the words, and whether it only waits (held, not recorded). */
    static final class Refusal {
        final String code
        final String why
        final boolean held
        Refusal(String code, String why, boolean held) { this.code = code; this.why = why; this.held = held }
        @Override String toString() { return "FOLD_REFUSED ${code}: ${why}".toString() }
        /** What a tenant may read of it (the refused fold's statusMessage): the code alone; the words stay in evidenceJson. */
        String stored() { return "fold refused: ${code}".toString() }
    }

    /**
     * Null when the fold may apply now; otherwise why not. facts: savedRunId, code, backtest (AuditChangeBacktest
     * CONCLUSION_ROWS of the candidate), before and after (trees), knownFixes (the fixes the tenant wrote for the code),
     * borrowCount, foldsTodayRun, foldsTodayTenant, lastRefusedAt (epoch millis of this code's last refusal or revert on the
     * run, or null), now.
     */
    static Refusal refusal(Map facts, Settings s) {
        return held(facts, s) ?: broken(facts)
    }

    /** The checks that need no backtest: TreeFold asks these first and again under the tenant lock. */
    static Refusal held(Map facts, Settings s) {
        if (!s.enabled) return wait("OFF", "folds are off on this instance")
        int borrows = (facts.borrowCount ?: 0) as int
        if (borrows <= BORROWS_BEFORE_FOLD) {
            return wait("NOT_PAST_THREE", "${borrows} row(s) took ${facts.code} from a linked record's known cause, not more than ${BORROWS_BEFORE_FOLD}")
        }
        Long last = facts.lastRefusedAt as Long
        long now = (facts.now ?: System.currentTimeMillis()) as long
        if (last != null && now - last < s.retryAfterDays * DAY_MILLIS) {
            return wait("REFUSED_LATELY", "a fold of ${facts.code} on this run was refused less than ${s.retryAfterDays} days ago")
        }
        if (((facts.foldsTodayRun ?: 0) as int) >= s.maxPerRunPerDay) return wait("RUN_CAP", "today's ${s.maxPerRunPerDay} fold(s) for this run are used")
        if (((facts.foldsTodayTenant ?: 0) as int) >= s.maxPerTenantPerDay) return wait("TENANT_CAP", "today's ${s.maxPerTenantPerDay} folds for this tenant are used")
        return null
    }

    /** The invariant on the run's last result: null when the fold moves the code from borrowing into the tree and nothing else. */
    static Refusal broken(Map facts) {
        String code = facts.code as String
        List<Map> before = (List<Map>) (facts.before ?: [])
        List<Map> after = (List<Map>) (facts.after ?: [])

        // HIDE rows left the result document, so nothing at or ahead of the last HIDE node may change, none may be added, and
        // nothing may hang under one (A1b's rule, checked here on the trees themselves).
        int lastHide = before.findLastIndexOf { outcomeOf(it) == HIDE }
        List<Map> placedBefore = placed(before), placedAfter = placed(after)
        for (int i = 0; i <= lastHide; i++) {
            if (i >= after.size() || placedAfter[i] != placedBefore[i]) {
                return no("AT_OR_AHEAD_OF_HIDE", "nothing at or ahead of a HIDE node may be edited or moved")
            }
        }
        for (int i = lastHide + 1; i < after.size(); i++) {
            if (outcomeOf(after[i]) == HIDE) return no("HIDE_ADDED", "a fold adds no HIDE node")
        }
        Map<String, Map> afterByKey = after.collectEntries { [(keyOf(it)): it] }
        for (int i = lastHide + 1; i < after.size(); i++) {
            if (underHide(after[i], afterByKey)) return no("UNDER_HIDE", "a fold puts no node under a HIDE node")
        }

        // Only nodes of the folded code may be added or changed; every other node stays as it is (it may move), none goes.
        Map<String, Map> beforeByKey = before.collectEntries { [(keyOf(it)): it] }
        for (Map was : before) {
            Map now = afterByKey[keyOf(was)]
            if (was.conclusion == code) {
                if (now != null && now.conclusion == code) continue
                return no("OTHER_NODE_CHANGED", "a node of ${code} may be widened, not removed")
            }
            if (now == null || shape(now, false) != shape(was, false)) {
                return no("OTHER_NODE_CHANGED", "a fold changes only nodes of ${code}; ${was.conclusion} (${keyOf(was)}) changed or went")
            }
        }
        List<Map> folded = after.findAll { Map n ->
            if (n.conclusion != code) {
                if (!beforeByKey.containsKey(keyOf(n))) return true   // a new node of another code: refused below
                return false
            }
            Map was = beforeByKey[keyOf(n)]
            return was == null || shape(was, false) != shape(n, false)
        }
        if (folded.any { it.conclusion != code }) return no("OTHER_NODE_CHANGED", "a fold adds nodes of ${code} only")
        if (!folded) return no("NOTHING_FOLDED", "no node of ${code} is added or widened")
        // The rows keep the answer the borrow gave them: expected only when the run already expected the code.
        String borrowed = before.any { it.conclusion == code && outcomeOf(it) == EXPECTED } ? EXPECTED : null
        if (folded.any { outcomeOf(it) != borrowed }) {
            return no("OUTCOME_CHANGES", "a node of ${code} takes ${borrowed ?: 'no'} outcome, as the linked record's cause gave it")
        }
        Refusal words = wordsOf(folded, beforeByKey, before, code, (Collection) facts.knownFixes)
        if (words != null) return words

        Map backtest = (Map) (facts.backtest ?: [:])
        if (backtest.supported != true) return no("BACKTEST_UNSUPPORTED", "the last result cannot check it (${backtest.reason ?: 'no backtest'})")
        if (backtest.recausedRecords) return no("RECAUSED", "${((List) backtest.recausedRecords).size()} row(s) would take another cause")
        if (backtest.closed || backtest.opened) return no("FINDINGS_MOVE", "a finding would close or open")
        if (countOf(backtest.borrowsBefore, code) <= 0) return no("NOT_ON_LAST_RESULT", "no row of the last result took ${code} from a linked record, so there is nothing to test the fold on")
        int still = countOf(backtest.borrowsAfter, code)
        if (still > 0) return no("ROWS_LEFT_UNFOLDED", "${still} row(s) would still take ${code} from a linked record")
        Refusal unused = unusedValue(folded, beforeByKey, code, (List<Map>) ((Map) (backtest.borrowedSides ?: [:])).get(code))
        if (unused != null) return unused
        // The next run is held to nextRunCap(folded); past the ceiling the same rows would revert the fold the day after.
        int rows = TreeFoldGate.folded(backtest, code)   // qualified: the local list "folded" would be called instead
        if (overCap(rows, rows)) {
            return no("WOULD_REVERT", "the last result has ${rows} rows of ${code}, over the next run's cap of ${nextRunCap(rows)}")
        }
        return null
    }

    /** The checks on what a folded node says: nothing that runs or reads as words, a copied fix, labels of their own shape. */
    private static Refusal wordsOf(List<Map> folded, Map<String, Map> beforeByKey, List<Map> before, String code, Collection knownFixes) {
        Set<String> fixes = (before.findAll { it.conclusion == code }.collect { text(it.fix) } +
                ((knownFixes ?: []) as List).collect { text(it) }).findAll { it } as Set<String>
        Map<Map, Set<String>> labels = [:]
        before.each { Map n ->
            ((n.conditions ?: []) as List<Map>).each { Map c ->
                String label = text(c.checkLabel)
                if (label) labels.computeIfAbsent(conditionShape(c)) { new HashSet<String>() }.add(label)
            }
        }
        for (Map n : folded) {
            Map was = beforeByKey[keyOf(n)]
            if (was?.conclusion != code) was = null
            for (String field : ["engine", "suggestedFilterJson", "owner", "question"]) {
                String value = text(n.get(field))
                if (value && value != text(was?.get(field))) {
                    return no("NOT_ONLY_CONDITIONS", "a folded node sets its conditions, cause, bucket and outcome, not ${field}")
                }
            }
            String fix = text(n.fix)
            if (fix && !fixes.contains(fix)) {
                return no("FIX_NOT_COPIED", "a folded node's fix is copied from a node of ${code} or a fix written for it, or blank")
            }
            for (Map c : ((n.conditions ?: []) as List<Map>)) {
                String label = text(c.checkLabel)
                if (label && label != checkLabelOf(c) && !(labels[conditionShape(c)]?.contains(label))) {
                    return no("CHECK_LABEL_NOT_COPIED", "a folded condition is labelled '${checkLabelOf(c)}' or as the same condition in the tree")
                }
            }
        }
        return null
    }

    /**
     * Fix rounds 2 and 3: a value the fold writes is text the tenant reads (in the label and the tree), so each must be needed.
     * For every operator that carries values, the condition with that one value, read exactly as the tree reads it (its own
     * side, presence, key scope and quantifier, through ConclusionConditionSupport.check), holds for at least one row that
     * borrowed the code on the last result (the backtest's borrowedSides, that row's evidence as the tree read it): an IN
     * value names a borrowed record, an LT threshold lets one under it. A NOT_IN or NOT_STARTS_WITH_ANY value can hold for no
     * such row by its nature (it would leave the row borrowing), so a fold writes none. A condition a person wrote, kept as
     * it was on the same node, is not the fold's. WITHIN_HOURS reads from the instant the row was concluded (its asOf).
     */
    private static Refusal unusedValue(List<Map> folded, Map<String, Map> beforeByKey, String code, List<Map> borrowed) {
        for (Map n : folded) {
            Map was = beforeByKey[keyOf(n)]
            List<Map> kept = was?.conclusion == code ? ((was.conditions ?: []) as List<Map>).collect { conditionShape(it) } : []
            for (Map c : ((n.conditions ?: []) as List<Map>)) {
                String operator = text(c.operator)?.toUpperCase()
                List<String> values = ((c.values ?: []) as List).collect { text(it) }.findAll { it }
                if (!values || !operator) continue
                if (kept.contains(conditionShape(c))) continue
                if (operator in NEGATED_LIST_OPERATORS) return no("UNUSED_VALUE", "a fold writes no ${operator} values")
                Map shaped = (Map) ((List) shape([conditions: [c]], false).conditions)[0]
                String side = shaped.subject as String
                for (String value : values) {
                    Map one = [presence: shaped.presence, keyScope: shaped.keyScope, quantifier: shaped.quantifier,
                               fieldExpression: shaped.field, operator: operator, conditionValues: [value]]
                    // Final review item 7: a row with no asOf vouches for nothing (never read as now), so UNUSED_VALUE fails closed.
                    if (!(borrowed ?: []).any { Map sides -> sides?.get("asOf") instanceof Number &&
                            ConclusionConditionSupport.check(one, (Map) sides.get(side), ((Number) sides.get("asOf")).longValue()).passed == true }) {
                        return no("UNUSED_VALUE", "'${value}' holds for no row that took ${code} from a linked record on the last result")
                    }
                }
            }
        }
        return null
    }

    private static final Set<String> NEGATED_LIST_OPERATORS = ["NOT_IN", "NOT_STARTS_WITH_ANY"] as Set<String>

    /**
     * The label a fold gives a condition it writes: its field, operator and values ("totalPrice LT 0.01"), or for a presence
     * check its side and presence ("FILE_2 MISSING"). Words of the condition's own, never the model's.
     */
    static String checkLabelOf(Map c) {
        String field = text(c?.field)
        if (!field) return "${(text(c?.subject) ?: 'FILE_1').toUpperCase()} ${(text(c?.presence) ?: 'ANY').toUpperCase()}".toString()
        List<String> values = ((c.values ?: []) as List).collect { text(it) }.findAll { it }
        return ([field, text(c.operator)?.toUpperCase()].findAll { it }.join(" ") + (values ? " " + values.join(", ") : "")).toString()
    }

    /** What the next run is held to: the rows the candidate tree concludes with the code on the last result. */
    static int folded(Map backtest, String code) {
        return countOf(backtest?.treeRowsAfter, code)
    }

    /** min(50, max(2 × folded, folded + 5)). */
    static int nextRunCap(int folded) {
        return Math.min(NEXT_RUN_CEILING, Math.max(2 * folded, folded + 5))
    }

    static boolean overCap(int folded, int rows) {
        return rows > nextRunCap(folded)
    }

    /**
     * A tree as compared in place: each node's shape and the position of its parent (keys are left out: the save renumbers
     * them by position, so a tree read back compares equal to the one written).
     */
    static List<Map> placed(List<Map> tree) {
        List<String> keys = (tree ?: []).collect { keyOf(it) }
        return (tree ?: []).collect { Map n ->
            String parent = text(n.parent)
            shape(n, false) + [parentAt: parent == null ? null : keys.indexOf(parent)]
        }
    }

    /**
     * A node as the gate compares it: what decides where a row lands and what it reads. withPlace adds its key and parent;
     * the label is the catalog's and is left out.
     */
    static Map shape(Map n, boolean withPlace) {
        Map out = [conclusion: n.conclusion, bucket: text(n.bucket)?.toUpperCase(), question: text(n.question), fix: text(n.fix),
                   outcome: outcomeOf(n), engine: text(n.engine)?.toUpperCase(), suggestedFilterJson: text(n.suggestedFilterJson),
                   owner: text(n.owner), conditions: ((n.conditions ?: []) as List<Map>).collect { Map c ->
            [subject: (text(c.subject) ?: "FILE_1").toUpperCase(), presence: (text(c.presence) ?: "ANY").toUpperCase(),
             keyScope: (text(c.keyScope) ?: "FULL").toUpperCase(), quantifier: (text(c.quantifier) ?: "ALL").toUpperCase(),
             field: text(c.field), operator: text(c.operator)?.toUpperCase(),
             values: ((c.values ?: []) as List).collect { text(it) }.findAll { it }, checkLabel: text(c.checkLabel)]
        }]
        if (withPlace) out += [key: keyOf(n), parent: text(n.parent)]
        return out
    }

    /** A condition as shape() compares it, without its label. */
    private static Map conditionShape(Map c) {
        Map one = (Map) ((List) shape([conditions: [c]], false).conditions)[0]
        return one.findAll { it.key != "checkLabel" }
    }

    private static boolean underHide(Map n, Map<String, Map> byKey) {
        String parent = text(n.parent)
        Set<String> seen = new HashSet<String>()
        while (parent != null && seen.add(parent)) {
            Map p = byKey[parent]
            if (p == null) return false
            if (outcomeOf(p) == HIDE) return true
            parent = text(p.parent)
        }
        return false
    }

    private static String outcomeOf(Map n) { return text(n?.outcome)?.toUpperCase() }

    private static String keyOf(Map n) { return text(n?.key) }

    private static int countOf(Object counts, String code) {
        return counts instanceof Map ? ((((Map) counts).get(code) ?: 0) as int) : 0
    }

    private static String text(Object v) {
        String s = v?.toString()?.trim()
        return s ? s : null
    }

    private static Refusal wait(String code, String why) { return new Refusal(code, why.toString(), true) }

    private static Refusal no(String code, String why) { return new Refusal(code, why.toString(), false) }
}
