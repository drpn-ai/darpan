package darpan.agent.pipeline

import darpan.config.DarpanSettings
import groovy.transform.CompileStatic

/**
 * DAR-OPS-034: what a self-starting loop (a LOOP-scope CLI key) may apply on its own. Everything else stays a PLANNED
 * proposal that Aditi answers by email. Pure: the caller supplies the proposal facts, its backtest and today's count.
 * Spec: docs/superpowers/specs/2026-12-07-agent-loops-design.md, section 6.
 */
@CompileStatic
class LoopApplyPolicy {
    static final String ENABLED = 'darpan.loop.apply.enabled'
    static final String KINDS = 'darpan.loop.apply.kinds'
    static final String MAX_RECAUSED = 'darpan.loop.apply.maxRecaused'
    static final String DAILY_CAP = 'darpan.loop.apply.dailyCap'
    static final String TENANTS = 'darpan.loop.apply.tenants'

    /** Kinds that change only display text: no finding moves, so the recaused rules do not apply. */
    private static final Set<String> DISPLAY_KINDS = ['FIX_TEXT', 'REASON_PRIORITY'] as Set<String>
    /** Backtest limits under which the moved count is not known. */
    private static final Set<String> UNCOMPUTED = ['OPENED_NOT_COMPUTED', 'WIDENING_NOT_COMPUTED'] as Set<String>

    static final class Settings {
        final boolean enabled
        final Set<String> kinds
        final int maxRecaused
        final int dailyCap
        final Set<String> tenants
        Settings(boolean enabled, Set<String> kinds, int maxRecaused, int dailyCap, Set<String> tenants) {
            this.enabled = enabled; this.kinds = kinds; this.maxRecaused = maxRecaused; this.dailyCap = dailyCap; this.tenants = tenants
        }
    }

    static Settings current() {
        return new Settings(DarpanSettings.booleanValue(ENABLED), listOf(DarpanSettings.stringValue(KINDS)),
                DarpanSettings.intValue(MAX_RECAUSED), DarpanSettings.intValue(DAILY_CAP), listOf(DarpanSettings.stringValue(TENANTS)))
    }

    /**
     * Null when the loop may apply this proposal now; otherwise why not, starting "LOOP_POLICY:".
     * p: kind, tenantId, provenanceStatus, addedCodes (cause codes the change adds to the tree), isRevert (undo of an automatic
     * change: a loop's or a fold), revertsPerson (a revert of a change a person applied).
     */
    static String refusal(Map p, Map backtest, int appliedToday, Set<String> establishedCodes, Settings s) {
        if (!s.enabled) return no("loops may not apply changes on this instance")
        if (!s.tenants.contains(p.tenantId as String)) return no("this tenant is not enabled for loop changes")
        // Final review B: a loop never undoes a person's edit without a yes; Aditi reverts it in the app.
        if (p.revertsPerson) return no("a loop never undoes a person's change; revert it in the app")
        // The undo must always work: a revert of a LOOP change skips the kind, size and daily-cap rules.
        if (p.isRevert) return null
        String kind = p.kind as String
        if (!s.kinds.contains(kind)) return no("${kind} needs Aditi's yes")
        if (p.provenanceStatus != 'PASS') return no("a value did not come from the finding or the config")
        if (appliedToday >= s.dailyCap) return no("today's ${s.dailyCap} loop changes for this tenant are used")
        Set<String> added = (p.addedCodes ?: []) as Set<String>
        Set<String> unknown = added - establishedCodes
        if (!unknown.isEmpty()) return no("a new cause (${unknown.sort().join(', ')}) needs Aditi's yes")
        if (DISPLAY_KINDS.contains(kind)) return null
        if (!backtest?.supported) return no("the preview cannot count the findings this moves (${backtest?.reason ?: 'no backtest'})")
        List limits = (List) (backtest.limits ?: [])
        if (UNCOMPUTED.contains(backtest.reason as String) || limits.any { UNCOMPUTED.contains(it as String) }) {
            return no("the preview cannot count the findings this opens")
        }
        if (backtest.closed) return no("this closes findings, which needs Aditi's yes")
        if (backtest.opened) return no("this opens findings, which needs Aditi's yes")
        // A run in no audit has no findings (the backtest names no statement): the records whose cause changes are what moves.
        boolean noAudit = backtest.statements instanceof List && ((List) backtest.statements).isEmpty()
        String moves = noAudit ? "record" : "finding"
        int recaused = ((List) ((noAudit ? backtest.recausedRecords : backtest.recaused) ?: [])).size()
        if (recaused == 0) return no("the preview moves no ${moves}")
        if (recaused > s.maxRecaused) return no("it moves ${recaused} ${moves}s, over ${s.maxRecaused}")
        return null
    }

    private static String no(String why) { return "LOOP_POLICY: ${why}".toString() }

    private static Set<String> listOf(String csv) {
        return ((csv ?: '').split(',') as List<String>).collect { it.trim() }.findAll { it } as Set<String>
    }
}
