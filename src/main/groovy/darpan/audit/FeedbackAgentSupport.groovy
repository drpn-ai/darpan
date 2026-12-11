package darpan.audit

import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.notification.TenantNotificationSupport
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

/**
 * DAR-BE-467. Core's side of the feedback agent: a note saved from a finding's feedback bubble (FeedbackSupport.send) is
 * handed to darpan-agent's triage#Feedback, which reads it once and leaves its read on the note (agentSort, agentCauseId,
 * agentSummary, agentDraft, agentTicketId). The agent never answers the sender and never changes the brain: its draft waits
 * for Darpan staff (`darpan-admin feedback`, then `feedback reply`), and a change it asks for is a BrainChangeTicket.
 *
 * <p>Hand-offs: async right after the send, and an hourly sweep (process#PendingFeedback) for any recent note the agent has
 * not read (the agent was off, the tenant's day was spent, a note sent before this release). A try first claims the note
 * (its row read for update, agentTriedStamp set), so the two never read one note at once; a claim is given up after CLAIM_HOLD_MS.
 * With no darpan-agent nothing is handed off. Every read and write names the tenant. The agent runs as the system tenant
 * on its thread; a new transaction carries it (TenantAccessSupport.runRequireNew, DAR-BE-470).</p>
 */
class FeedbackAgentSupport {
    private static final Logger logger = LoggerFactory.getLogger(FeedbackAgentSupport.class)
    private static final String WHY = "feedback agent: explicit companyUserGroupId condition applied"

    /** Optional (darpan-agent). Core never imports it. */
    static final String SERVICE = "agent.AgentWriterServices.triage#Feedback"
    static final String ENTITY = FeedbackSupport.ENTITY
    static final List<String> SORTS = ["EXISTING_CAUSE", "NEW_CAUSE", "PRODUCT_BUG", "DISPLAY", "QUESTION", "NOT_ACTIONABLE"].asImmutable()
    /** A claim this old was abandoned (a crashed worker, a cut-off request): the note may be claimed again. */
    static final long CLAIM_HOLD_MS = 60L * 60L * 1000L
    /** At most this many notes a sweep, this many of one tenant, read from at most SWEEP_READ_MAX candidates. */
    static final int SWEEP_MAX = 25
    static final int SWEEP_PER_TENANT = 5
    static final int SWEEP_READ_MAX = 500
    /** A note younger than this is the send's own hand-off's; the sweep leaves it. */
    static final long SWEEP_GRACE_MS = 10L * 60L * 1000L
    private static final long DAY_MILLIS = 24L * 3600_000L
    private static final int TX_SECONDS = 60

    private static final Closure DEFAULT_DISPATCH = { def ec, Map params ->
        ec.service.async().name(SERVICE).parameters(params).call()
    }
    /** How a note is handed to the agent; tests record it instead. */
    static Closure dispatcher = DEFAULT_DISPATCH
    /** Whether darpan-agent's service is there; tests say. */
    static Closure<Boolean> agentPresent = { def ec -> ec.service.isServiceDefined(SERVICE) }
    private static final Closure<Boolean> DEFAULT_PRESENT = agentPresent

    /** Tests: the hand-off back to what production uses. */
    static void resetForTests() {
        dispatcher = DEFAULT_DISPATCH
        agentPresent = DEFAULT_PRESENT
    }

    // ---------------------------------------------------------------- hand-offs

    /** After a note is saved: to the agent, async. No tenant or note, or no darpan-agent: nothing. Never throws. */
    static void afterSend(def ec, String tenantId, String feedbackId) {
        if (!tenantId?.trim() || !feedbackId?.trim()) return
        try {
            if (!agentPresent.call(ec)) return
            dispatcher.call(ec, [companyUserGroupId: tenantId.trim(), feedbackId: feedbackId.trim()])
        } catch (Throwable t) {
            logger.warn("Feedback {} of {} not handed to the agent: {}", feedbackId, tenantId, t.message ?: t.class.simpleName)
        }
    }

    /**
     * The hourly sweep: notes sent within audit.feedback.shownDays (and at least SWEEP_GRACE_MS ago) that the agent has not read
     * and no try holds, of tenants with the agent switched on, oldest first, at most SWEEP_PER_TENANT a tenant and SWEEP_MAX in
     * all, each handed off async. Answers how many. A tenant with many waiting notes cannot keep another's from being reached.
     */
    static int sweep(def ec) {
        try {
            if (!agentPresent.call(ec)) return 0
            long now = ec.user.nowTimestamp.time
            Set<String> on = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.auth.TenantSetting", "feedback agent sweep: the tenants with the agent on")
                    .condition("agentEnabled", "Y").selectField("companyUserGroupId").useCache(false).list()
                    .collect { it.companyUserGroupId as String } as Set<String>
            if (!on) return 0
            int shownDays = darpan.config.DarpanSettings.intValue(FeedbackSupport.SHOWN_DAYS_SETTING)
            def cf = ec.entity.conditionFactory
            List rows = TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, "feedback agent sweep: every tenant's unread notes, each handed off with its own tenant")
                    .condition("companyUserGroupId", EntityCondition.IN, on)
                    .condition("agentStamp", EntityCondition.IS_NULL, null)
                    .condition("sentStamp", EntityCondition.GREATER_THAN_EQUAL_TO, new Timestamp(now - shownDays * DAY_MILLIS))
                    .condition("sentStamp", EntityCondition.LESS_THAN_EQUAL_TO, new Timestamp(now - SWEEP_GRACE_MS))
                    .condition(cf.makeCondition([cf.makeCondition("agentTriedStamp", EntityCondition.IS_NULL, null),
                                                 cf.makeCondition("agentTriedStamp", EntityCondition.LESS_THAN, new Timestamp(now - CLAIM_HOLD_MS))],
                            EntityCondition.OR))
                    .selectField("feedbackId").selectField("companyUserGroupId")
                    .orderBy(["sentStamp", "feedbackId"]).limit(SWEEP_READ_MAX).useCache(false).list()
            Map<String, Integer> perTenant = [:]
            int n = 0
            for (def r : rows) {
                if (n >= SWEEP_MAX) break
                String tenant = r.companyUserGroupId as String
                int taken = perTenant.get(tenant) ?: 0
                if (taken >= SWEEP_PER_TENANT) continue
                try {
                    dispatcher.call(ec, [companyUserGroupId: tenant, feedbackId: r.feedbackId as String])
                    perTenant.put(tenant, taken + 1)
                    n++
                } catch (Throwable t) {
                    logger.warn("Feedback {} of {} not handed to the agent by the sweep: {}", r.feedbackId, tenant, t.class.simpleName)
                }
            }
            if (n) logger.info("Feedback sweep handed {} note(s) to the agent", n)
            return n
        } catch (Throwable t) {
            logger.warn("Feedback sweep failed: {}", t.message ?: t.class.simpleName)
            return 0
        }
    }

    // ---------------------------------------------------------------- the agent's reads and writes (its thread, its tenant)

    /**
     * Claims the tenant's note for one try and answers what the agent reads, or null: not the tenant's, already read, or held
     * by another try (agentTriedStamp within CLAIM_HOLD_MS). The row is read for update, so of two tries only one gets the note.
     * Facts: [feedbackId, note, statementCode, statementText, findingId, headline, recordKey, findingState, causeId, causeLabel,
     * diagnosis]; the finding's own fields are empty when retention purged it (the note's snapshots stay).
     */
    static Map claim(def ec, String tenantId, String feedbackId) {
        if (!tenantId || !feedbackId) return null
        Timestamp now = ec.user.nowTimestamp
        boolean claimed = false
        // The note's row read for update (with the tenant: list, not one, so the condition beside the primary key is kept):
        // of two tries the second waits on the lock, then sees the first's agentTriedStamp and gets nothing.
        ec.transaction.runUseOrBegin(TX_SECONDS, "Could not claim feedback ${feedbackId} for the agent".toString()) {
            def locked = TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, "feedback agent claim: the note's row read for update; its agentTriedStamp decides the one winner")
                    .condition("companyUserGroupId", tenantId).condition("feedbackId", feedbackId)
                    .useCache(false).forUpdate(true).list().find()
            if (locked == null || locked.agentStamp != null) return
            Timestamp tried = locked.agentTriedStamp as Timestamp
            if (tried != null && tried.time >= now.time - CLAIM_HOLD_MS) return
            locked.set("agentTriedStamp", now)
            locked.update()
            claimed = true
        }
        if (!claimed) return null
        def row = row(ec, tenantId, feedbackId)
        if (row == null) return null
        Map statement = FeedbackSupport.statementOf(ec, tenantId, row.statementId as String)
        def finding = row.findingId ? TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", row.findingId, tenantId, WHY) : null
        String causeId = finding?.conclusionEnumId as String
        def cause = causeId ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", causeId).useCache(true).one() : null
        return [feedbackId   : row.feedbackId, note: row.note, statementCode: statement?.statementCode, statementText: statement?.statementText,
                findingId    : row.findingId, headline: (finding?.headline ?: row.headline), recordKey: row.recordKey,
                findingState : finding?.stateEnumId, causeId: causeId, causeLabel: cause?.description ?: causeId,
                diagnosis    : finding?.diagnosisText]
    }

    /**
     * Gives a claim back when the try did not reach the model (day spent, no key, ...): the note stays unread and the sweep
     * tries it again once CLAIM_HOLD_MS has passed from now, so a note that keeps failing waits its hour like any other.
     */
    static void release(def ec, String tenantId, String feedbackId, String skipped) {
        write(ec, tenantId, feedbackId, [agentTriedStamp: ec.user.nowTimestamp, agentSkipped: skipped])
    }

    /**
     * The agent's read on the note: sort, causeId, summary, draft, ticketId, or (no usable read after a model call) skipped
     * alone. Stamps agentStamp either way, so the note is not sent again. Then one card to Darpan's feedback space.
     */
    static void record(def ec, String tenantId, String feedbackId, Map read) {
        Map fields = [agentSort    : read.sort, agentCauseId: read.causeId, agentSummary: read.summary, agentDraft: read.draft,
                      agentTicketId: read.ticketId, agentSkipped: read.skipped, agentStamp: ec.user.nowTimestamp]
        if (!write(ec, tenantId, feedbackId, fields)) return
        def row = row(ec, tenantId, feedbackId)
        if (row == null) return
        Map facts = [tenantId: tenantId, findingId: row.findingId]
        FeedbackSupport.deliverCard(ec, "agent card", facts) { -> cardText(ec, tenantId, row, read) }
    }

    private static boolean write(def ec, String tenantId, String feedbackId, Map fields) {
        try {
            int n = 0
            ec.transaction.runUseOrBegin(TX_SECONDS, "Could not record the agent's read of feedback ${feedbackId}".toString()) {
                n = TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, WHY)
                        .condition("companyUserGroupId", tenantId).condition("feedbackId", feedbackId).updateAll(fields) as int
            }
            return n == 1
        } catch (Exception e) {
            logger.error("Feedback {} of {}: the agent's read was not recorded ({})", feedbackId, tenantId, e.class.simpleName)
            ec.message.clearErrors()
            return false
        }
    }

    /** The tenant's note; list, not one: Moqui drops a condition beside the full primary key on one(). */
    private static def row(def ec, String tenantId, String feedbackId) {
        return TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, WHY).condition("companyUserGroupId", tenantId)
                .condition("feedbackId", feedbackId).useCache(false).list().find()
    }

    /** Trusted lines first (tenant, note id, the read), the link, then the model's words, each neutral and on its own line. */
    static String cardText(def ec, String tenantId, def row, Map read) {
        def group = TenantScopedFinder.findGlobalUnscoped(ec, "moqui.security.UserGroup", WHY).condition("userGroupId", tenantId).useCache(false).one()
        Map statement = FeedbackSupport.statementOf(ec, tenantId, row.statementId as String)
        def audit = statement?.auditId ? TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.Audit", "auditId", statement.auditId, tenantId, WHY) : null
        String link = FeedbackSupport.findingUrl(TenantNotificationSupport.resolveAppBaseUrl(ec), audit?.auditCode as String,
                row.findingId as String, tenantId)
        return cardLines([tenantName: group?.description ?: tenantId, feedbackId: row.feedbackId, statementCode: statement?.statementCode,
                          recordKey : row.recordKey, link: link] + read)
    }

    /** The agent card's text from plain values. Pure. */
    static String cardLines(Map c) {
        Closure<String> n = { Object v -> FeedbackSupport.neutral(v) }
        List<String> lines = ["Darpan read feedback ${n(c.feedbackId)} from ${n(c.tenantName)}".toString(),
                              "Statement: ${n(c.statementCode)} · Record: ${n(c.recordKey)}".toString()]
        if (c.sort) {
            lines << "Read: ${n(c.sort)}${c.causeId ? ' ' + n(c.causeId) : ''}".toString()
            if (c.summary) lines << "Summary: ${n(c.summary)}".toString()
            if (c.ticketId) lines << "Ticket: ${n(c.ticketId)}".toString()
            lines << "Draft answer waiting: darpan-admin feedback, then feedback reply ${n(c.feedbackId)}".toString()
        } else {
            lines << "Not read: ${n(c.skipped ?: 'NO_ANSWER')}; answer it by hand".toString()
        }
        if (c.link) lines << (c.link as String)
        return lines.join("\n")
    }
}
