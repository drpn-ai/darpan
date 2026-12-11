package darpan.agent.pipeline

import darpan.common.DarpanEntityConstants
import darpan.common.ThrowableSupport
import darpan.common.Digests
import darpan.agent.AgentCallMarker
import darpan.config.TenantConfigVersionSupport
import darpan.facade.auth.CliAuthSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import java.sql.Timestamp


/**
 * DAR-BE-159. An agent proposal from draft to live config, with no model in the loop: create (the agent's only write: a
 * DRAFT row, provenance, plan), plan (the change checked by the real save inside a transaction that is rolled back, and a
 * planHash over the change and the config it was planned against), apply (a person, write access, provenance PASS, the
 * same planHash, then a config version before and after the save), reject, and revert (a new planned proposal that puts
 * the moved lever back). Every read and write is the active tenant's; another tenant's proposal reads as not found.
 */
class AuditChangePlanner {

    static final String ENTITY = "darpan.agent.AuditChangeProposal"
    static final String CHANGE_SOURCE = "AGENT_APPLY"
    static final List<String> OPEN = ["DRAFT", "PLANNED", "STALE", "INVALID"].asImmutable()
    static final String STALE_MESSAGE = "The config changed since this was planned. Plan it again."
    private static final int VALIDATE_TIMEOUT_SECONDS = 120
    static final String EDITOR_MESSAGE = "An editor must plan and approve this change."
    /** text-intermediate columns (statusMessage, reasonText, blockedIds, targetJson) hold 1023 characters (R24). */
    private static final int INTERMEDIATE = 1023
    private static final String WHY = "agent proposal: tenant compared on the row"

    /** What the change would close and open, from landed data only; writes nothing (AuditChangeBacktest). */
    private static final Closure DEFAULT_BACKTEST = { def ec, String tenantId, String kind, Map target, Map merged, Map current ->
        AuditChangeBacktest.run(ec, tenantId, kind, target, merged, current)
    }
    static Closure backtest = DEFAULT_BACKTEST

    /** Test seam: puts the real backtest back after a test swapped it. Idempotent; never throws. */
    static void resetForTests() { backtest = DEFAULT_BACKTEST }

    // ---------------------------------------------------------------- create

    /** The agent's draft, provenance-checked and planned. Null (with an error, nothing written) when it is off-contract. */
    static Map create(def ec, String conversationId, String kind, Map target, Map after, String reasonText, Object evidence) {
        return createAgent(ec, conversationId, kind, target, after, reasonText, evidence, false)
    }

    /**
     * DAR-OPS-034 (A7 fix round 1): the in-run triage's entry. As create, but the row always stays DRAFT for an editor to
     * plan: a person signed in when the run's triage runs (the Run button's async worker is logged in as them) lends it no
     * write access, so the validating save (planRow, validateBySave) never runs here.
     */
    static Map createDraft(def ec, String conversationId, String kind, Map target, Map after, String reasonText, Object evidence) {
        return createAgent(ec, conversationId, kind, target, after, reasonText, evidence, true)
    }

    private static Map createAgent(def ec, String conversationId, String kind, Map target, Map after, String reasonText, Object evidence,
                                   boolean draftOnly) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        def conversation = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.agent.AgentConversation", "conversationId",
                conversationId, tenantId, WHY)
        if (conversation == null) { ec.message.addError("Conversation ${conversationId} was not found.".toString()); return null }
        return createCore(ec, tenantId, conversationId, conversation.userId as String, kind, target, after, reasonText,
                evidence == null ? null : JsonOutput.toJson(evidence), humanTexts(ec, tenantId, conversationId), openContext(ec, tenantId, conversation),
                draftOnly)
    }

    /**
     * DAR-CLI-008: a proposal a person makes through their own AI and the CLI, with no agent conversation. The person's own
     * words (as they said them) and the finding they name stand in for the conversation's USER messages and opened finding,
     * so provenance runs unchanged; a value neither vouches for is returned as unconfirmedIds and must be named back at apply.
     */
    static Map createForPerson(def ec, String kind, Map target, Map after, String reasonText, String personWords, String findingId, Object evidence) {
        if (refusedInAgentLoop(ec)) return null
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        String words = personWords?.trim()
        if (!words) { ec.message.addError("Say what the person said: their own words are what a proposal's values are checked against."); return null }
        if (words.length() > INTERMEDIATE) { ec.message.addError("The person's words are longer than ${INTERMEDIATE} characters; quote the part that matters.".toString()); return null }
        Map context = [:]
        if (findingId) {
            context = openContextForFinding(ec, tenantId, findingId)
            if (!context) { ec.message.addError("Finding ${findingId} was not found.".toString()); return null }
        }
        // DAR-OPS-034: a self-starting loop proposes through the same path; its origin is LOOP, and apply holds it to LoopApplyPolicy.
        Map evidenceMap = [origin: CliAuthSupport.isLoopCliSession(ec) ? "LOOP" : "PERSON", personWords: words, findingId: findingId, evidence: evidence]
        // Aditi 2026-11-26: the person's words vouch for nothing (the same AI writes the values and the words); they are kept
        // as the record of why. Only the named finding and the config vouch, so every new value is shown and named back.
        Map out = createCore(ec, tenantId, null, ec.user.userId as String, kind, target, after, reasonText, JsonOutput.toJson(evidenceMap), [], context)
        if (out == null) return null
        List<String> unconfirmed = ((out.blockedIds ?: []) as List).collect { it as String }
        out.unconfirmedIds = unconfirmed
        // blockedIds is cut to its column ("+N more"); the whole list is what the person must see and name back.
        if (unconfirmed) {
            def row = proposalFor(ec, out.proposalId as String)
            evidenceMap.unconfirmedIds = unconfirmed
            row.set("evidenceJson", JsonOutput.toJson(evidenceMap))
            row.update()
        }
        return out
    }

    /** A person-origin row's whole unconfirmed list (kept in its evidence); otherwise the stored blocked list. */
    private static List<String> unconfirmedOf(def row) {
        if (row.conversationId == null && row.evidenceJson) {
            Object listed = parse(row.evidenceJson).unconfirmedIds
            if (listed instanceof List) return ((List) listed).collect { it as String }
        }
        return row.blockedIds ? ((List) new JsonSlurper().parseText(row.blockedIds as String)).collect { it as String } : []
    }

    private static Map createCore(def ec, String tenantId, String conversationId, String proposedFor, String kind, Map target, Map after,
                                  String reasonText, String evidenceJson, List<String> humanTexts, Map openContext, boolean draftOnly = false) {
        try {
            AgentProvenance.validateShape(kind, after)
            AuditChangeLevers.validateTarget(kind, target)
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return null
        }
        String targetJson = JsonOutput.toJson(target)
        if (targetJson.length() > INTERMEDIATE) { ec.message.addError("The target is longer than ${INTERMEDIATE} characters.".toString()); return null }
        if (reasonText != null && reasonText.length() > INTERMEDIATE) { ec.message.addError("The reason is longer than ${INTERMEDIATE} characters; say it shorter.".toString()); return null }
        def row = ec.entity.makeValue(ENTITY)
        row.setAll([proposalId: TenantScopedFinder.mintId(ec, ENTITY, "proposalId"), companyUserGroupId: tenantId,
                    conversationId: conversationId, kind: kind, targetJson: targetJson, afterJson: JsonOutput.toJson(after),
                    evidenceJson: evidenceJson, reasonText: reasonText, status: "DRAFT", proposedForUserId: proposedFor])
        row.create()

        Map current = AuditChangeLevers.current(ec, kind, target)
        // R44: an exclusion that names no field excludes by the run side's primary id expression. The resolved expression
        // is stored in afterJson, so the backtest, the plan and the person all see it before apply.
        boolean noPrimaryId = false
        if (kind == "EXCLUSION_FILTER" && current != null && after.get("fieldExpression") == null) {
            String primary = AuditChangeLevers.primaryIdExpressionOf(current, target.fileSide as String)
            if (primary) {
                after = new LinkedHashMap(after)
                after.put("fieldExpression", primary)
                row.afterJson = JsonOutput.toJson(after)
            } else {
                noPrimaryId = true
            }
        }
        Map provenance = AgentProvenance.check(kind, after, humanTexts, openContext, AuditChangeLevers.configValues(kind, current))
        row.setAll([provenanceStatus: provenance.status, blockedIds: fittedList((List<String>) provenance.blockedIds)])
        // R27: only an editor's session runs the validating save. Since DAR-BE-292 only editors reach the agent
        // (send#AgentTurn refuses everyone else), so the DRAFT branch below is a guard for an in-JVM caller, not a path.
        if (noPrimaryId) {
            ec.message.clearErrors()
            row.setAll([status: "INVALID", statusMessage: AuditChangeLevers.NO_PRIMARY_ID_MESSAGE, planHash: null])
            row.update()
            return [proposalId: row.proposalId, status: row.status, statusMessage: row.statusMessage, provenanceStatus: row.provenanceStatus,
                    blockedIds: provenance.blockedIds, backtest: null]
        }
        Map planned = current == null ? invalid(ec, row) :
                (!draftOnly && TenantAccessSupport.hasActiveTenantWriteAccessLive(ec) ? planRow(ec, row, current) : draftForEditor(ec, row, current))
        return [proposalId: row.proposalId, status: row.status, statusMessage: row.statusMessage, provenanceStatus: row.provenanceStatus,
                blockedIds: provenance.blockedIds, backtest: planned.backtest]
    }

    /** Merged and backtested, not checked by a save: the row stays DRAFT until an editor plans it. */
    private static Map draftForEditor(def ec, def row, Map current) {
        Map merged
        try {
            merged = mergedFor(row, current)
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return invalid(ec, row)
        }
        if (unsafeTree(ec, row)) return unsafe(row)
        Map tested = backtestOf(ec, row, merged, current)
        row.setAll([backtestJson: JsonOutput.toJson(tested), status: "DRAFT", statusMessage: EDITOR_MESSAGE])
        row.update()
        return [status: "DRAFT", statusMessage: EDITOR_MESSAGE, backtest: tested]
    }

    // ---------------------------------------------------------------- plan

    static Map plan(def ec, String proposalId) {
        // Planning is allowed inside the agent loop (it changes no config); only an editor's session runs the validating save.
        def row = rowForAction(ec, proposalId, "Your active tenant only has view access; an editor must plan this change.", false)
        if (row == null) return null
        if (!(row.status in OPEN)) { ec.message.addError("Proposal ${proposalId} is ${row.status}; it cannot be planned again.".toString()); return null }
        Map current = AuditChangeLevers.current(ec, row.kind as String, parse(row.targetJson))
        return current == null ? invalid(ec, row) : planRow(ec, row, current)
    }

    /** Merge, check by saving and rolling back, backtest and hash; the row ends PLANNED or INVALID. Never leaves an error. */
    private static Map planRow(def ec, def row, Map current) {
        String kind = row.kind as String
        Map merged
        try {
            merged = mergedFor(row, current)
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return invalid(ec, row)
        }
        if (unsafeTree(ec, row)) return unsafe(row)
        String refused = validateBySave(ec, kind, merged)
        if (refused) {
            ec.message.addError(refused)
            return invalid(ec, row)
        }
        Map tested = backtestOf(ec, row, merged, current)
        String hash = planHash(row.proposalId as String, merged, current)
        row.setAll([beforeJson: JsonOutput.toJson(current), backtestJson: JsonOutput.toJson(tested), planHash: hash, status: "PLANNED",
                    statusMessage: null])
        row.update()
        return [planHash: hash, before: current, after: merged, backtest: tested, status: "PLANNED"]
    }

    /**
     * Runs the lever's save in its own transaction and rolls it back, so the existing validators decide and nothing
     * persists; the config-change tracker marks a tenant pending only after a commit, so a rollback marks nothing.
     * Answers the refusal in words, or null when the save would succeed.
     */
    private static String validateBySave(def ec, String kind, Map merged) {
        String refused = null
        try {
            TenantAccessSupport.runRequireNew(ec, VALIDATE_TIMEOUT_SECONDS, "Agent proposal check") {
                try {
                    AuditChangeLevers.save(ec, kind, merged)
                    if (ec.message.hasError()) refused = ec.message.errorsString?.trim()
                } finally {
                    ec.transaction.rollback("Agent proposal check: validate only, nothing is kept", null)
                }
            }
        } catch (Throwable t) {
            refused = refused ?: ThrowableSupport.rootMessage(t)
        }
        if (ec.message.hasError()) refused = refused ?: ec.message.errorsString?.trim()
        ec.message.clearErrors()
        return refused
    }

    // ---------------------------------------------------------------- apply

    /** A person applies a planned, provenance-PASS proposal whose plan still matches the config. Null (with an error) when refused. */
    static Map apply(def ec, String proposalId, String expectedHash, List<String> confirmedIds = null) {
        def row = lockedForApply(ec, rowForAction(ec, proposalId, "Your active tenant only has view access, so it cannot apply a change."))
        if (row == null) return null
        if (row.status != "PLANNED") { ec.message.addError("Proposal ${proposalId} is ${row.status}; only a planned proposal can be applied.".toString()); return null }
        boolean confirmed = false
        if (row.provenanceStatus == "BLOCKED") {
            List<String> blocked = unconfirmedOf(row)
            // DAR-CLI-008: a person-origin proposal (no conversation) applies once the person names back exactly the values
            // provenance could not trace; an agent's proposal is still confirmed only in its conversation.
            if (row.conversationId == null) {
                if (confirmedIds == null || (confirmedIds.collect { it as String } as Set) != (blocked as Set)) {
                    ec.message.addError("Proposal ${proposalId} has values that did not come from the person, the finding or the config: ${blocked}. Show them to the person, then name them with confirmedIds.".toString())
                    return null
                }
                confirmed = true
            } else {
                ec.message.addError("Proposal ${proposalId} is BLOCKED: ${blocked} did not come from you, the finding or the config. Confirm them in the conversation first.".toString())
                return null
            }
        } else if (row.provenanceStatus != "PASS" && row.provenanceStatus != "CONFIRMED") {
            ec.message.addError("Proposal ${proposalId} has no provenance result; plan it again.".toString())
            return null
        }
        String kind = row.kind as String
        String tenantId = row.companyUserGroupId as String
        // R29: the hash cannot see a HIDE or BRAIN row (the tree state holds neither), so this is checked again here.
        if (unsafeTree(ec, row)) return unsafe(row)
        Map current = AuditChangeLevers.current(ec, kind, parse(row.targetJson))
        Map merged = null
        if (current != null) {
            try { merged = mergedFor(row, current) } catch (IllegalArgumentException ignored) { merged = null }
        }
        // The hash must be the one the plan stored (what the person saw) and still match the config now.
        if (merged == null || expectedHash == null || expectedHash != row.planHash ||
                planHash(row.proposalId as String, merged, current) != expectedHash) {
            ec.message.clearErrors()
            row.setAll([status: "STALE", statusMessage: STALE_MESSAGE])
            row.update()
            return [status: "STALE", statusMessage: STALE_MESSAGE]
        }
        if (kind == "EXCLUSION_FILTER") {
            Map<String, List<String>> drifted = AuditChangeLevers.automationDrift(ec, current)
            if (drifted) {
                String fields = drifted.collect { String id, List<String> f -> "${id}: ${f.join(', ')}".toString() }.join("; ")
                ec.message.addError("AUTOMATION_DRIFT: ${drifted.keySet().join(', ')}. Syncing would also change ${fields}; sync or edit the routine first.".toString())
                return null
            }
        }
        String approver = TenantAccessSupport.currentUserId(ec)
        Map loopApply = null
        if (CliAuthSupport.isLoopCliSession(ec)) {
            loopApply = loopCheck(ec, row, tenantId)
            if (loopApply.refusal) { ec.message.addError(loopApply.refusal as String); return null }
        }
        String reason = "Agent proposal ${row.proposalId} for ${row.proposedForUserId}, approved by ${approver}".toString()
        Map before = TenantConfigVersionSupport.snapshot(ec, tenantId, reason, CHANGE_SOURCE, approver)
        if (before == null || ec.message.hasError()) return null
        AuditChangeLevers.save(ec, kind, merged)
        if (ec.message.hasError()) return null
        Map after = TenantConfigVersionSupport.snapshot(ec, tenantId, reason, CHANGE_SOURCE, approver)
        if (after == null || ec.message.hasError()) return null
        row.setAll([status: "APPLIED", statusMessage: null, approvedByUserId: approver, approvedDate: ec.user.nowTimestamp,
                    beforeVersionId: before.version?.id, appliedVersionId: after.version?.id])
        if (confirmed) row.set("provenanceStatus", "CONFIRMED")
        // DAR-OPS-034: a loop's apply is stamped on the row; the daily cap counts these stamps (and folds), and only a loop's
        // undo of an automatic (non-undo) change, a loop's or a fold, is exempt from the policy.
        // Written on every apply, so a value a proposer put in its own evidence never stands.
        Map stamped = row.evidenceJson ? parse(row.evidenceJson) : [:]
        row.set("evidenceJson", JsonOutput.toJson(stamped + [appliedByLoop: loopApply != null, loopUndo: loopApply?.undo == true]))
        row.update()
        if (row.revertOfProposalId) {
            def original = TenantScopedFinder.findOneOwnedByTenant(ec, ENTITY, "proposalId", row.revertOfProposalId, tenantId, WHY)
            if (original != null) { original.set("status", "REVERTED"); original.update() }
        }
        noteInConversation(ec, row)
        return [status: "APPLIED", appliedVersionId: row.appliedVersionId]
    }

    // ---------------------------------------------------------------- reject and revert

    static Map reject(def ec, String proposalId, String reason) {
        def row = rowForAction(ec, proposalId, "Your active tenant only has view access, so it cannot reject a change.")
        if (row == null) return null
        if (!(row.status in OPEN)) { ec.message.addError("Proposal ${proposalId} is ${row.status}; it cannot be rejected.".toString()); return null }
        row.setAll([status: "REJECTED", statusMessage: reason?.trim()?.take(INTERMEDIATE) ?: null])
        row.update()
        noteInConversation(ec, row)
        return [status: "REJECTED"]
    }

    /** An operator message naming the proposal and its status, so the next turn continues from it. No model call. */
    private static void noteInConversation(def ec, def row) {
        if (!row.conversationId) return
        String tenantId = row.companyUserGroupId as String
        long last = ec.entity.find("darpan.agent.AgentMessage").condition("companyUserGroupId", tenantId)
                .condition("conversationId", row.conversationId).useCache(false).list().collect { (it.sequenceNum ?: 0) as long }.max() ?: 0L
        String text = "Proposal ${row.proposalId} is now ${row.status}.".toString()
        def msg = ec.entity.makeValue("darpan.agent.AgentMessage")
        msg.setAll([messageId: TenantScopedFinder.mintId(ec, "darpan.agent.AgentMessage", "messageId"), conversationId: row.conversationId,
                    companyUserGroupId: tenantId, sequenceNum: last + 1L, kind: "OPERATOR",
                    contentJson: JsonOutput.toJson([[type: "text", text: text]])])
        msg.create()
    }

    /** A new planned proposal that puts back what an applied one moved; its values came from config, so provenance is PASS. */
    static Map revert(def ec, String proposalId) {
        def row = rowForAction(ec, proposalId, "Your active tenant only has view access, so it cannot revert a change.")
        if (row == null) return null
        if (row.status != "APPLIED") { ec.message.addError("Proposal ${proposalId} is ${row.status}; only an applied proposal can be reverted.".toString()); return null }
        String tenantId = row.companyUserGroupId as String
        boolean open = ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("revertOfProposalId", row.proposalId)
                .condition("status", "in", OPEN + ["APPLIED"]).useCache(false).count() > 0
        if (open) { ec.message.addError("Proposal ${proposalId} already has a revert; plan, apply or reject that one.".toString()); return null }
        String kind = row.kind as String
        Map after = parse(row.afterJson)
        Map before = parse(row.beforeJson)
        Map current = AuditChangeLevers.current(ec, kind, parse(row.targetJson))
        if (current == null) return null
        // R55: a revert puts back what the proposal moved only while that part still reads as the proposal left it; a
        // later change to it (another proposal, a hand edit) would be silently undone too, so it is refused instead.
        String changed = leverChangedSinceApply(row, kind, before, after, current)
        if (changed) { ec.message.addError(changed); return null }
        Map lever = AuditChangeLevers.leverOf(kind, before, after)
        def revert = ec.entity.makeValue(ENTITY)
        revert.setAll([proposalId: TenantScopedFinder.mintId(ec, ENTITY, "proposalId"), companyUserGroupId: tenantId,
                       conversationId: row.conversationId, kind: kind, targetJson: row.targetJson, afterJson: JsonOutput.toJson(lever),
                       reasonText: "Revert of proposal ${row.proposalId}".toString(), provenanceStatus: "PASS", blockedIds: "[]",
                       status: "DRAFT", proposedForUserId: TenantAccessSupport.currentUserId(ec), revertOfProposalId: row.proposalId,
                       evidenceJson: CliAuthSupport.isLoopCliSession(ec) ? JsonOutput.toJson([origin: "LOOP"]) : null])
        revert.create()
        Map planned = planRow(ec, revert, current)
        noteInConversation(ec, revert)
        return [newProposalId: revert.proposalId, status: revert.status, statusMessage: revert.statusMessage, planHash: planned.planHash]
    }

    /** The STALE refusal of a revert whose lever changed after the apply it undoes; it starts with this constant. */
    static final String REVERT_STALE_PREFIX = "STALE: "

    /**
     * R55. The lever as the applied proposal left it (its change merged over the config it was planned against) against the
     * lever now, both canonical (keys sorted, as the planHash compares). Null when they match; otherwise the refusal.
     */
    private static String leverChangedSinceApply(def row, String kind, Map before, Map after, Map current) {
        Map applied
        try {
            applied = mergedFor(row, before)
        } catch (IllegalArgumentException e) {
            applied = null
        }
        // DAR-OPS-034 (A8): a whole tree is compared without the keys the tree state does not read (TreeFold's fold).
        Map was = applied == null ? null : AuditChangeLevers.comparableLever(kind, AuditChangeLevers.leverOf(kind, applied, after))
        Map now = AuditChangeLevers.comparableLever(kind, AuditChangeLevers.leverOf(kind, current, after))
        if (was != null && JsonOutput.toJson(TenantConfigVersionSupport.canonical(was)) == JsonOutput.toJson(TenantConfigVersionSupport.canonical(now))) return null
        return "${REVERT_STALE_PREFIX}${leverName(kind)} changed after proposal ${row.proposalId} was applied; revert the newer change first.".toString()
    }

    private static String leverName(String kind) {
        switch (kind) {
            case "EXCLUSION_FILTER": return "the run's exclusion filter"
            case "STATEMENT_NARROWING": return "the statement's link to the check"
            case "EXPECTED_CAUSES": return "the run's expected causes"
            case "AUDIT_SETTINGS": return "the audit's schedule"
            case "ADD_STATEMENT": return "the audit's statements"
            case "ADD_CHECK": return "the audit's checks"
            case "STATEMENT_EDIT": return "the statement's wording, on/off, level or hints"
            case "REASON_PRIORITY": return "the reason's level"
            case "FIX_TEXT": return "the conclusion's fix text"
            default: return "the run's conclusion rows"
        }
    }

    // ---------------------------------------------------------------- view (DAR-CLI-008)

    /** A proposal as the person reviews it: what changes (before/after), its effect on the last run (backtest), the values
     *  still to confirm and the planHash an apply must name. withState false leaves out before/after (lists). */
    static Map view(def row, boolean withState = true) {
        boolean person = row.conversationId == null
        Map evidence = row.evidenceJson ? parse(row.evidenceJson) : [:]
        List<String> blocked = row.provenanceStatus == "BLOCKED" ? unconfirmedOf(row) : []
        Map out = [proposalId: row.proposalId, kind: row.kind, status: row.status, statusMessage: row.statusMessage,
                   origin: originOf(row, evidence), provenanceStatus: row.provenanceStatus,
                   unconfirmedIds: blocked,
                   target: parse(row.targetJson), reasonText: row.reasonText, planHash: row.planHash,
                   backtest: row.backtestJson ? parse(row.backtestJson) : null, appliedVersionId: row.appliedVersionId,
                   revertOfProposalId: row.revertOfProposalId, updated: row.lastUpdatedStamp?.toString()]
        // DAR-OPS-034 (B6): the in-run triage's mark, so a loop finds its proposals without reading the reason. Believed only on
        // a conversation with no person: the run triage mints that one; a chat agent's evidence is its own and cannot set it.
        if (!person && row.proposedForUserId == null && evidence.runTriage == true) out.runTriage = true
        if (withState) {
            out.before = row.beforeJson ? parse(row.beforeJson) : null
            out.after = parse(row.afterJson)
            if (person && evidence.personWords) out.personWords = evidence.personWords
        }
        return out.findAll { it.value != null }
    }

    // ---------------------------------------------------------------- DAR-OPS-034: a self-starting loop

    /**
     * AGENT for a conversation's proposal (its evidence is the agent's own, so its origin key is not believed); otherwise LOOP
     * when the server wrote origin LOOP (createForPerson, a loop's revert), FOLD when it wrote origin FOLD (TreeFold, DAR-OPS-034
     * A8: a fold and its next-run revert), else PERSON.
     */
    private static String originOf(def row, Map evidence) {
        if (row.conversationId != null) return "AGENT"
        return evidence?.origin in ["LOOP", TreeFold.ORIGIN] ? evidence.origin as String : "PERSON"
    }

    /**
     * [refusal: why a LOOP session may not apply this planned row now (LoopApplyPolicy) or null, undo: whether it is a loop's
     * undo of an automatic change]. Locks the tenant's row first, so two loop applies in one tenant are counted one after the
     * other.
     *
     * <p>Final review B (Aditi's ruling 2026-12-08): an automatic change is one a loop applied or a fold (origin FOLD, the
     * server's own); its undo is exempt, unless it is itself an undo (a redo is a change like any other). A revert of anything
     * else is a person's change, and a loop never undoes a person's edit without a yes: refused (revertsPerson).</p>
     */
    private static Map loopCheck(def ec, def row, String tenantId) {
        ec.entity.find("moqui.security.UserGroup").condition("userGroupId", tenantId).forUpdate(true).useCache(false).one()
        def original = row.revertOfProposalId == null ? null
                : TenantScopedFinder.findOneOwnedByTenant(ec, ENTITY, "proposalId", row.revertOfProposalId, tenantId, WHY)
        boolean automatic = original != null && automatic(original)
        boolean undo = automatic && original.revertOfProposalId == null
        Map after = parse(row.afterJson)
        Map p = [kind: row.kind, tenantId: tenantId, provenanceStatus: row.provenanceStatus,
                 addedCodes: row.kind == "CONCLUSION_ROWS" ? ((after.rows ?: []) as List<Map>).collect { it.conclusionCode as String }.findAll { it } : [],
                 isRevert: undo, revertsPerson: row.revertOfProposalId != null && !automatic]
        Map backtest = row.backtestJson ? parse(row.backtestJson) : null
        String refusal = LoopApplyPolicy.refusal(p, backtest, loopAppliedToday(ec, tenantId), establishedCodes(ec, tenantId), LoopApplyPolicy.current())
        return [refusal: refusal, undo: undo]
    }

    private static Map loopStamp(def row) { return row.evidenceJson ? parse(row.evidenceJson) : [:] }

    /** A change no person applied: a loop's (stamped by apply) or a fold's (origin FOLD, written by the server, never an agent's). */
    private static boolean automatic(def row) {
        Map stamp = loopStamp(row)
        return stamp.appliedByLoop == true || originOf(row, stamp) == TreeFold.ORIGIN
    }

    /**
     * Automatic tree changes in this tenant since the start of the UTC day, counting any undone since: the changes loops
     * applied (by any loop user) and the folds applied (final review minor 1, caps combine: one daily budget per tenant).
     * Undos are not counted: a loop's undo (loopUndo) and a fold's next-run revert (a FOLD row that reverts another).
     */
    private static int loopAppliedToday(def ec, String tenantId) {
        long now = System.currentTimeMillis()
        Timestamp dayStart = new Timestamp(now - Math.floorMod(now, 86_400_000L))
        return ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("status", "in", ["APPLIED", "REVERTED"])
                .condition("approvedDate", ">=", dayStart).useCache(false).list()
                .count { Map stamp = loopStamp(it)
                    (stamp.appliedByLoop == true && stamp.loopUndo != true) ||
                            (originOf(it, stamp) == TreeFold.ORIGIN && it.revertOfProposalId == null) } as int
    }

    /** The cause codes this tenant's run trees already use: a loop maps findings onto these, never onto a new cause. */
    private static Set<String> establishedCodes(def ec, String tenantId) {
        List scopeIds = ec.entity.find("darpan.rule.RuleSetCompareScope").condition("companyUserGroupId", tenantId)
                .useCache(false).list()*.compareScopeId
        if (!scopeIds) return [] as Set<String>
        return ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", "in", scopeIds).useCache(false).list()
                *.conclusionEnumId.collect { it as String } as Set<String>
    }

    // ---------------------------------------------------------------- provenance inputs (R21)

    /** The human's own words: text of the conversation's USER messages; tool results inside them are never text. */
    private static List<String> humanTexts(def ec, String tenantId, String conversationId) {
        List<String> out = []
        ec.entity.find("darpan.agent.AgentMessage").condition("companyUserGroupId", tenantId).condition("conversationId", conversationId)
                .condition("kind", "USER").orderBy("sequenceNum").useCache(false).list().each { msg ->
            String raw = msg.contentJson as String
            if (!raw) return
            Object parsed
            try { parsed = new JsonSlurper().parseText(raw) } catch (Exception ignored) { out.add(raw); return }
            textsOf(parsed, out)
        }
        return out
    }

    private static void textsOf(Object node, List<String> out) {
        if (node instanceof String) { out.add((String) node); return }
        if (node instanceof List) { ((List) node).each { textsOf(it, out) }; return }
        if (node instanceof Map) {
            Map m = (Map) node
            Object type = m.get("type")
            if ((type == null || type == "text") && m.get("text") instanceof String) out.add((String) m.get("text"))
        }
    }

    /** The opened finding's (or, DAR-UI-176, the opened run record's) structured fields only, never its records or record data. */
    private static Map openContext(def ec, String tenantId, def conversation) {
        String findingId = conversation?.findingId as String
        if (findingId) return openContextForFinding(ec, tenantId, findingId)
        return conversation?.recordKey ? openContextForRunRecord(ec, tenantId, conversation) : [:]
    }

    /**
     * DAR-UI-176. The record a run results page had open: its key and its run, when the conversation's run result is the
     * tenant's own and of that saved run (the turn checked it; a row changed since reads as nothing open). Empty otherwise.
     */
    private static Map openContextForRunRecord(def ec, String tenantId, def conversation) {
        String runResultId = conversation.runResultId as String
        def result = runResultId ? TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                "reconciliationRunResultId", runResultId, tenantId, WHY) : null
        if (result == null || result.savedRunId != conversation.savedRunId) return [:]
        return [savedRunId: conversation.savedRunId, recordKey: conversation.recordKey]
    }

    /** One finding's structured fields only, never its records or record data. Empty when it is not the tenant's. */
    private static Map openContextForFinding(def ec, String tenantId, String findingId) {
        def f = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY)
        if (f == null) return [:]
        def statement = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditStatement", "statementId", f.statementId, tenantId, WHY)
        def check = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditCheck", "checkId", f.checkId, tenantId, WHY)
        return [findingId: f.findingId, recordKey: f.recordKey, statementCode: statement?.statementCode, checkCode: check?.checkCode,
                conclusionCode: f.conclusionEnumId].findAll { it.value != null }
    }

    // ---------------------------------------------------------------- helpers

    /** sha256 of the proposal id, the merged state as JSON with sorted keys, and the sha256 of the current state's JSON. */
    static String planHash(String proposalId, Map merged, Map current) {
        String text = proposalId + "\n" + JsonOutput.toJson(TenantConfigVersionSupport.canonical(merged)) + "\n" +
                Digests.sha256Hex(JsonOutput.toJson(TenantConfigVersionSupport.canonical(current)))
        return Digests.sha256Hex(text)
    }

    /** An agent proposal merges its validated R18 after; a revert restores the lever it carries. */
    private static Map mergedFor(def row, Map current) {
        String kind = row.kind as String
        Map after = parse(row.afterJson)
        return row.revertOfProposalId ? AuditChangeLevers.restore(kind, current, after) : AuditChangeLevers.merge(kind, current, after)
    }

    /**
     * The backtest never fails a plan or a draft: whatever it throws, or any error it leaves on ec.message, is recorded as
     * BACKTEST_FAILED and cleared; errors already on ec.message before it ran are kept.
     */
    private static Map backtestOf(def ec, def row, Map merged, Map current) {
        List<String> prior = ec.message.hasError() ? new ArrayList<String>(ec.message.errors) : []
        ec.message.clearErrors()
        // R44: an exclusion's backtest names the field it excludes by (possibly the defaulted primary id), so the person sees it.
        // R51: and the values this proposal adds to that field's exclusions, not the whole merged list.
        Map shown = [:]
        if (row.kind == "EXCLUSION_FILTER") {
            Map after = parse(row.afterJson)
            shown.excludesBy = after.fieldExpression
            if (!row.revertOfProposalId) shown.adds = AuditChangeLevers.exclusionAdds(current, after).values
        }
        try {
            Map tested = (Map) backtest.call(ec, row.companyUserGroupId as String, row.kind as String, parse(row.targetJson), merged, current)
            if (ec.message.hasError()) return backtestFailed(ec.message.errors[0] as String) + shown
            return tested == null ? null : tested + shown
        } catch (Exception e) {
            return backtestFailed(ThrowableSupport.rootMessage(e) ?: e.class.simpleName) + shown
        } finally {
            ec.message.clearErrors()
            prior.each { ec.message.addError(it) }
        }
    }

    private static Map backtestFailed(String why) {
        return [supported: false, reason: "BACKTEST_FAILED", detail: why?.take(255), basisExecutionId: null, closed: [], opened: [],
                unchanged: 0, limits: []]
    }

    /**
     * R29: FIX_TEXT and CONCLUSION_ROWS are refused while the run's tree holds a row the tree save cannot keep. A whole tree
     * (DAR-OPS-034 A8: a fold and its revert) names every node's outcome and engine, so the save keeps them and it is not refused.
     */
    private static boolean unsafeTree(def ec, def row) {
        return (row.kind in ["FIX_TEXT", "CONCLUSION_ROWS"]) && !AuditChangeLevers.isWholeTree(row.kind as String, parse(row.afterJson)) &&
                AuditChangeLevers.treeHasUnsavableRows(ec, parse(row.targetJson).savedRunId as String)
    }

    private static Map unsafe(def row) {
        row.setAll([status: "INVALID", statusMessage: AuditChangeLevers.UNSAFE_TREE_MESSAGE, planHash: null])
        row.update()
        return [status: "INVALID", statusMessage: AuditChangeLevers.UNSAFE_TREE_MESSAGE]
    }

    private static Map invalid(def ec, def row) {
        String why = ec.message.errorsString?.trim() ?: "The change cannot be planned."
        ec.message.clearErrors()
        row.setAll([status: "INVALID", statusMessage: why.take(INTERMEDIATE), planHash: null])
        row.update()
        return [status: "INVALID", statusMessage: why]
    }

    /** Defence in depth (R28): an agent tool call never approves, rejects or reverts, whatever the tool allow-list says. */
    private static boolean refusedInAgentLoop(def ec) {
        if (!AgentCallMarker.inAgentLoop()) return false
        ec.message.addError(AgentCallMarker.REFUSAL)
        return true
    }

    /** The blocked ids as a JSON list that fits its column: as many as fit, then "+N more". The service answers them all. */
    private static String fittedList(List<String> ids) {
        List<String> kept = new ArrayList<String>(ids ?: [])
        String json = JsonOutput.toJson(kept)
        while (json.length() > INTERMEDIATE && kept) {
            kept.remove(kept.size() - 1)
            json = JsonOutput.toJson(kept + ["+${ids.size() - kept.size()} more".toString()])
        }
        return json
    }

    /**
     * The active tenant's proposal for an action on it, or null with the refusal on ec.message: inside the agent loop
     * (refuseInLoop, R28), without write access (viewOnlyMessage), or not the tenant's (not found).
     */
    private static def rowForAction(def ec, String proposalId, String viewOnlyMessage, boolean refuseInLoop = true) {
        if (refuseInLoop && refusedInAgentLoop(ec)) return null
        if (!TenantAccessSupport.requireActiveTenantWriteAccess(ec, viewOnlyMessage)) return null
        return proposalFor(ec, proposalId)
    }

    /**
     * S99-034: apply#AuditChange is remote (the app and the CLI), so the proposal is re-read FOR UPDATE: a second apply
     * waits for the first to commit, then sees APPLIED and is refused, instead of both passing the PLANNED and hash checks.
     * The row was already found as the active tenant's by rowForAction.
     */
    private static def lockedForApply(def ec, def row) {
        if (row == null) return null
        return TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, WHY).condition("proposalId", row.proposalId)
                .forUpdate(true).useCache(false).one()
    }

    private static def proposalFor(def ec, String proposalId) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        def row = TenantScopedFinder.findOneOwnedByTenant(ec, ENTITY, "proposalId", proposalId, tenantId, WHY)
        if (row == null) ec.message.addError("Proposal ${proposalId} was not found.".toString())
        return row
    }

    private static Map parse(Object json) {
        if (!json) return null
        Object v = new JsonSlurper().parseText(json as String)
        return v instanceof Map ? (Map) v : [list: v]
    }

}
