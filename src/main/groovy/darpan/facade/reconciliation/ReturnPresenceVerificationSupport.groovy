package darpan.facade.reconciliation

import darpan.reconciliation.source.KeepArtifacts
import groovy.json.JsonSlurper

import java.time.Instant
import java.util.regex.Pattern

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeInt

/**
 * Return presence GRACE FILTER (DAR-BE-018; 2026-08-17/18 returns-refund-grain-alignment plan, Task 3).
 *
 * SHAPE HISTORY — read before restoring anything this class used to do. Before that plan, Shopify's
 * return-refs extract emitted one record per ORDER (refundIds[]/returnIds[] id-set lists) while OMS
 * reconciliationReturns emitted one record per RETURN, keyed by a Shopify refund OR return id. The two
 * sides sat at different GRAINS, so an ordinary compare_id join between them was meaningless. This
 * class used to bridge that gap itself: it read BOTH full extracts, built a per-order id index
 * (byOrder), matched each OMS return against its own order's refund ids (primary) or return ids
 * (fallback), tracked matchedCount / ordersMatchedForward, and APPENDED its own missing-in-Shopify /
 * missing-in-OMS diff rows on top of whatever the generic ruleset compare produced (which, at
 * mismatched grains, was largely noise).
 *
 * Task 1 of that plan (REVISION 2026-08-18) reshaped the Shopify extractor to one record per EVENT —
 * {@code {refundOrReturnId, refundOrReturnType, orderId, createdAt}} — where refundOrReturnId is a refund id OR a return id (see
 * ShopifyReturnRefsSupport's class doc). OMS externalId now matches refundOrReturnId directly, so BOTH sides sit
 * at the same grain and the ordinary ruleset join (CompareDatasetSupport, keyed on
 * refundOrReturnId <-> externalId) finds real missing-in-OMS / missing-in-Shopify rows correctly and at the
 * right grain, on its own. Task 3 (this class, this revision) therefore RETIRES the id-matching
 * machinery entirely as pure redundancy — the byOrder index, the refund-then-return fallback,
 * matchedCount, ordersMatchedForward — all of it existed only to decide "is this OMS return present in
 * Shopify", which the generic compare now does correctly. That machinery was ALSO already broken by
 * Task 1 before this class was touched: it read refundIds/returnIds/refunds/returns, fields Task 1
 * removed from the Shopify record entirely.
 *
 * PER-ORDER FORWARD-MATCH SUPPRESSION — RETIRED, not narrowed (the judgement call this task exists to
 * make). The old class doc named this a known phase-1 imprecision: an order with more than one return
 * could mask a second missing refund, because the suppression worked per ORDER rather than per EVENT.
 * Fixing it properly, the old doc said, needed either the design's §8 typed-field hedge or "a Shopify
 * Return->Refund link". Task 1 built exactly that link (Return.refunds, consumed by
 * ShopifyReturnRefsSupport's refunded-return narrowing) — but it used the link to stop EMITTING a
 * redundant RETURN row for an already-refunded return, not to re-associate a refund back to its return
 * for matching purposes. The suppression's entire reason to exist was to stop ONE OMS return being
 * double-reported against TWO Shopify ids it might be keyed by (refund id primary, return id fallback)
 * inside a single order-scoped byOrder lookup. With the byOrder lookup gone and refundOrReturnId a single flat
 * join key with no precedence rule (an OMS externalId now matches exactly one Shopify refundOrReturnId, full
 * stop), there is no second id for the same OMS return to be checked against, no per-order grouping to
 * suppress within, and nothing left for this suppression to protect. It is retired as dead weight, not
 * kept — the thing it used to guard against (double-counting one return under two ids) cannot happen
 * once there is only one id.
 *
 * WHAT THIS CLASS DOES NOW: three behaviours a plain present/absent join cannot replicate — two because
 * it has no notion of "how new", and one because it has no notion of WHY a counterpart is absent:
 *
 *   GRACE: a return/refund event that the generic compare reported missing on one side, but whose OWN
 *   createdAt (the Shopify event's createdAt, or the OMS return's entryDate) is younger than
 *   graceHours, is PENDING rather than missing — OMS lags Shopify by roughly 38 minutes (RQ-23), so a
 *   one-sided event inside that lag window is expected, not a defect. Graded against the record's OWN
 *   date, never the order's — a refund on a months-old order can still be minutes old.
 *
 *   WINDOW-START GATE: a missing-in-OMS row (Shopify present, OMS absent) whose event predates the
 *   run's reporting windowStartMillis is never reported at all, pending or otherwise. It is only
 *   present in the extract because ShopifyReturnRefsSupport's own lookback widens its fetch/emit floor
 *   backward from windowStart (see that class's LOOKBACK doc) so a refund the OMS side hasn't caught up
 *   to yet is still visible for forward matching. Reporting a pre-window event missing-in-OMS would
 *   just relocate the false-missing that lookback exists to close, from the OMS side onto the Shopify
 *   side. One-directional by construction: a pre-window OMS return has no equivalent lookback-driven
 *   artifact to correct for, so missing-in-Shopify rows are graded on grace alone.
 *
 *   CANCELLATION-REFUND SUPPRESSION (2026-08-18): a missing-in-OMS row for a Shopify REFUND whose
 *   originating HotWax order is ORDER_CANCELLED is not a gap — OMS books a cancellation, not a return,
 *   so the counterpart can never exist and no amount of waiting will produce one. Unlike the two rules
 *   above, this one cannot be decided from the row itself: the row carries the refund, not the order's
 *   status, so it originally needed a live lookup (injected as cancelledOrderLookup — this class never
 *   dispatches a service itself).
 *
 *   FIELD-FIRST since 2026-08-20: the Shopify return-refs extract now selects Order.cancelledAt — a
 *   scalar on a node it already fetches, so it costs nothing — and stamps it on every event row as
 *   `orderCancelledAt`. A row carrying that KEY is decided inline and never triggers a lookup; only a
 *   row from an older extract (key ABSENT, as distinct from present-and-null) falls back to it. Note
 *   the evidence changed with it: the field reports SHOPIFY's cancellation, and treating that as
 *   implying OMS cancellation is a deliberate product assumption taken 2026-08-20, not a measured
 *   equivalence. The OMS-measured rates it stands on are 16.5% cancelled on the missing-in-OMS side
 *   vs 0.9% on matched controls; if the field's own rates diverge sharply from those, the assumption
 *   is what to re-examine first.
 *
 *   SUPERSEDED-SIBLING SUPPRESSION (2026-08-20): a missing-in-OMS RETURN row whose ORDER already has
 *   a booked OMS return is not a gap either. Shopify keeps every Return object ever created on an
 *   order — including drafts superseded minutes later, before any refund existed — while OMS books
 *   ONE return per settled outcome, keyed on the refund. Live example, order 6950050758787: Shopify
 *   held Returns 27050967171 (16:57), 27051229315 (17:02) and 27051491459 (refunded 17:05); OMS held
 *   exactly one row keyed on refund 954960281731, whose total equalled the refund's two line items.
 *   The refund reconciled; the two unrefunded drafts were reported as gaps.
 *   RETURN ONLY, on the same reasoning as the cancellation rule: a second REFUND on an
 *   already-reconciled order is a real event and stays visible (validated on the live 14 — the rule
 *   suppressed 4 RETURN drafts and correctly left a REFUND sibling reported).
 *   This one reads the OMS EXTRACT, so unlike the rules above it needs that file; absent or
 *   unreadable, the set is empty and the rule simply does not fire.
 *
 *   NOTE: a per-order forward-match behaviour existed here before and was removed in 45c8268 when
 *   this class was reduced to a grace/window filter. This is a deliberate, evidence-led restoration
 *   of a narrower version of it, not an oversight being re-fixed.
 *
 *   Four constraints on the cancellation rule, each load-bearing and each pinned by a test:
 *     (1) DIRECTION — missing-in-OMS only. The same rule applied to missing-in-Shopify explained 1 of
 *         579 rows in the live probe, indistinguishable from control.
 *     (2) REFUND ONLY — a RETURN row is never suppressed, even on a cancelled order. Live data showed
 *         21 REFUND / 0 RETURN on cancelled orders, so a qualifying RETURN means an assumption broke
 *         and must stay visible rather than be explained away.
 *     (3) ANY-RECORD-CANCELLED — an order group with mixed statuses suppresses if ANY record is
 *         cancelled; real groups routinely carry several records.
 *     (4) FAIL CLOSED — a capped, failed, not-ok or throwing lookup suppresses nothing and never fails
 *         the run, so a degraded OMS over-reports rather than silently under-reports. The field path
 *         has no failure mode to fail closed over: a blank/absent value simply suppresses nothing.
 *
 * MECHANISM: this is now a POST-COMPARE FILTER over the diff document the generic ruleset compare
 * already wrote — the same streaming read/rewrite MissingDiffVerificationSupport uses (candidate scan,
 * then a sibling-temp-file rewrite, atomic replace, summary counts adjusted, an audit note appended),
 * but the removal criterion is each row's OWN embedded date against grace/window rather than a live
 * source-of-record lookup. A "missing" ruleset diff row's data column already carries the full record
 * from the side that IS present (CompareDatasetSupport.buildJsonDataDf's struct(col("*")), surfaced
 * through convertMissingDiffToRuleSetDiffDataset) — that embedded record supplies the date this filter
 * grades, with no need to re-read either source extract file directly. There is therefore no more
 * "pure function over two lists" half of this class the way there used to be — the pure unit now is
 * grading one already-written row, not joining two full record sets.
 */
class ReturnPresenceVerificationSupport {
    // OC250 (S99-233): a provider's or an exception's own words go to this log only, never into the stored warnings.
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(ReturnPresenceVerificationSupport)

    static final int DEFAULT_GRACE_HOURS = 3
    static final String DEFAULT_OMS_SIDE_LABEL = "OMS"
    static final String DEFAULT_SHOPIFY_SIDE_LABEL = "Shopify"
    // Mirrors ExchangePairVerificationSupport.AUDIT_NOTE_PREFIX / MissingDiffVerificationSupport
    // .AUDIT_NOTE_PREFIX: the opening phrase of the always-emitted audit sentence, consumed by
    // TenantNotificationSupport.partitionAuditNotes so a returns run's own "show your work" note is
    // classified as a note, not folded into "warnings" (which would misreport an all-clear run as WITH
    // ISSUES). Unchanged across this revision even though everything the sentence describes changed.
    static final String AUDIT_NOTE_PREFIX = "Return presence check: "
    /** Matches lookup#HotWaxOmsOrdersByExternalId's PAIR_LOOKUP_MAX_IDS. Keep the two in sync. */
    static final int ORDER_LOOKUP_CHUNK_SIZE = 100
    /** Orders the cancellation check and the order + line pairing each look up per run (100 per call).
     *  Past it they check this many and name the rest (DAR-BE-180), never none. */
    static final int DEFAULT_MAX_ORDER_LOOKUPS = 1000
    static final String CANCELLED_ORDER_STATUS_ID = "ORDER_CANCELLED"
    /** Order-level cancellation marker stamped on every Shopify event row by ShopifyReturnRefsSupport. */
    static final String ORDER_CANCELLED_AT_FIELD = "orderCancelledAt"
    /** Tri-state on a REFUND row: TRUE shipped, FALSE never shipped, absent/null unknown. */
    static final String REFUND_LINE_EVER_FULFILLED_FIELD = "refundLineEverFulfilled"
    static final String EVENT_TYPE_REFUND = "REFUND"
    static final String EVENT_TYPE_RETURN = "RETURN"
    /** Comma-joined Shopify order line ids on an event row (ShopifyReturnRefsSupport.LINE_IDS_FIELD). */
    static final String LINE_IDS_FIELD = "lineIds"
    /** FALSE on a RETURN row rebuilt from its event because Shopify would not return the order. */
    static final String ORDER_READABLE_FIELD = "orderReadable"
    /** How far before a rebuilt return event an OMS return may have been entered and still pair with it. */
    static final long REBUILT_RETURN_PAIR_LOOKBACK_MILLIS = 30L * 86_400_000L
    /** Streaming scan target — extracts reach GB scale and only this one field is needed. */
    private static final Pattern ORDER_EXTERNAL_ID = Pattern.compile('"orderExternalId"\\s*:\\s*"([^"]+)"')

    // All-digits form: what a JSON epoch-millis integer looks like once ValueSupport.normalize has
    // already turned it into a String (OMS entryDate is serialized this way — see the retired C3 fix
    // this class used to carry, and SourceSystemConnectorSeedDataFields's OMS_RETURNS entryDate pill).
    private static final Pattern ALL_DIGITS_PATTERN = Pattern.compile(/^\d+$/)

    /**
     * args:
     *   diffFile          : File — ruleset diff document (writeDiffDatasetOutput format), required
     *   omsSideLabel      : String — the file1Label/file2Label value the OMS-returns connector resolved to
     *   shopifySideLabel  : String — the file1Label/file2Label value the Shopify-return-refs connector resolved to
     *   file1Label        : String, file2Label : String — as written into the document's metadata
     *   omsSide, shopifySide : FILE_1 / FILE_2, the compare's side of each (R1); when absent, read from the labels
     *   graceHours        : optional, default DEFAULT_GRACE_HOURS
     *   nowMillis         : optional, default now
     *   windowStartMillis : optional — the run's REPORTING window start (see class doc's WINDOW-START
     *                        GATE); a caller that omits it degrades to grace-only behaviour
     *   cancelledOrderLookup : optional Closure<Map> — List<String> orderIds ->
     *                        [ok: Boolean, ordersByExternalId: Map<String, ?>, errors: List<String>],
     *                        matching lookup#HotWaxOmsOrdersByExternalId. Each value is an order GROUP
     *                        (one order Map or a List of them, each with a statusId). Absent disables
     *                        cancellation-refund suppression entirely
     *   maxOrderLookups   : optional cap on candidate orders, default DEFAULT_MAX_ORDER_LOOKUPS
     *   returnLinesLookup : optional Closure<Map> — List<String> orderIds ->
     *                        [ok: Boolean, returnLinesByExternalId: Map<String, List<Map>>, errors: List<String>],
     *                        matching lookup#HotWaxOmsReturnLinesByOrderExternalId. Absent disables
     *                        order + line pairing (see ORDER + LINE PAIRING below)
     *   spentReturnLines  : optional — HotWax return lines (returnId|returnItemSeqId) rebuilt return pairing already spent;
     *                        Pass 1.6 never pairs them again (OC185)
     *
     * returns [performed, rewritten, pendingCount, preWindowSuppressedCount, malformedCount,
     *          removedCount, removedMissingInFile1, removedMissingInFile2, cancelledRefundSuppressedCount,
     *          warnings, auditNote]
     */
    static Map<String, Object> verifyReturnPresenceForRun(Map<String, Object> args) {
        File diffFile = (File) args?.diffFile
        String omsSideLabel = normalize(args?.omsSideLabel) ?: DEFAULT_OMS_SIDE_LABEL
        String shopifySideLabel = normalize(args?.shopifySideLabel) ?: DEFAULT_SHOPIFY_SIDE_LABEL
        String file1Label = normalize(args?.file1Label)
        String file2Label = normalize(args?.file2Label)
        int graceHours = normalizeInt(args?.graceHours, DEFAULT_GRACE_HOURS)
        long nowMillis = (args?.nowMillis instanceof Number)
                ? ((Number) args.nowMillis).longValue()
                : System.currentTimeMillis()
        long graceFloor = nowMillis - graceHours * 3600_000L
        Long windowStartMillis = (args?.windowStartMillis instanceof Number)
                ? ((Number) args.windowStartMillis).longValue()
                : null
        Closure cancelledOrderLookup = (args?.cancelledOrderLookup instanceof Closure) ? (Closure) args.cancelledOrderLookup : null
        Closure returnLinesLookup = (args?.returnLinesLookup instanceof Closure) ? (Closure) args.returnLinesLookup : null
        int maxOrderLookups = normalizeInt(args?.maxOrderLookups, DEFAULT_MAX_ORDER_LOOKUPS)

        // R1: each row's side is the compare's own (forEachMissingRowBySide), matched to the run's OMS and Shopify sides.
        String omsSide = normalize(args?.omsSide) ?: DiffDocumentStreamSupport.sideForLabel(omsSideLabel, file1Label, file2Label)
        String shopifySide = normalize(args?.shopifySide) ?: DiffDocumentStreamSupport.sideForLabel(shopifySideLabel, file1Label, file2Label)

        List<String> warnings = []
        // OC97b: a lookup's own words go to Darpan's alerts room through the caller, never into warnings.
        List<String> failureDetails = []
        Map<String, Object> inert = [performed: false, rewritten: false, pendingCount: 0,
                preWindowSuppressedCount: 0, malformedCount: 0, removedCount: 0,
                removedMissingInFile1: 0, removedMissingInFile2: 0, cancelledRefundSuppressedCount: 0,
                warnings: warnings, auditNote: null, failureDetails: failureDetails] as Map<String, Object>
        if (diffFile == null || !diffFile.isFile()) {
            warnings.add("Return presence check skipped: diff file was not available.")
            return inert
        }
        if (!omsSide || !shopifySide || omsSide == shopifySide) {
            warnings.add("Return presence check skipped: could not tell which side is ${omsSideLabel} and which is ${shopifySideLabel}.".toString())
            return inert
        }

        // Pass 1 — stream the already-written diff document one row at a time (diff files reach GB
        // scale; see MissingDiffVerificationSupport's own OOM-avoidance doc) and grade every candidate
        // missing row (one belonging to the OMS side or the Shopify side of THIS run) against grace and
        // the window-start gate, using that row's own embedded record data — never a fresh join.
        // SUPERSEDED-SIBLING SUPPRESSION (2026-08-20) — see the class doc. Read once, before the
        // streaming pass, so the per-row test is a set membership rather than a file touch.
        Set<String> omsOrderIds = readOmsOrderIds(args?.omsExtractFile as File, warnings)

        JsonSlurper slurper = new JsonSlurper()
        Map<String, Set<String>> removeIdsBySide = [:]
        // orderId -> row ids of the missing-in-OMS REFUND rows grading LEFT in place. Populated in
        // Pass 1, resolved in bulk in Pass 1.5 (CANCELLATION-REFUND SUPPRESSION, see class doc).
        Map<String, Set<String>> candidateRowIdsByOrderId = [:]
        // Missing-in-OMS rows that can only ever pair by order + line, resolved in Pass 1.6.
        List<Map<String, Object>> lineCandidates = []
        int pendingCount = 0
        int preWindowCount = 0
        int cancelledByFieldCount = 0
        int siblingReturnCount = 0
        int cancelledItemCount = 0
        int malformedCount = 0
        DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachMissingRowBySide(diffFile, slurper) { Map row, String side ->
            boolean missingInOms = side == omsSide
            boolean missingInShopify = side == shopifySide
            if (!missingInOms && !missingInShopify) return

            // The row's data column carries the record from the side that IS present — the
            // Shopify event (createdAt) when missing-in-OMS, the OMS return (entryDate) when
            // missing-in-Shopify. See the class doc's MECHANISM section.
            Map data = parseEmbeddedData(slurper, row.get("data"))
            Long ownCreatedMillis = data == null ? null
                    : parseMillisOrNull(missingInOms ? data.get("createdAt") : data.get("entryDate"))
            if (ownCreatedMillis == null) {
                // Cannot grade without a date. Conservative posture (mirrors the rest of this
                // pipeline's M2/lookback bias): never silently suppress a row we cannot prove is
                // young — leave it exactly as the generic compare reported it, but say so.
                malformedCount++
                return
            }

            boolean remove = false
            boolean pending = false
            boolean preWindow = false
            if (missingInOms && windowStartMillis != null && ownCreatedMillis < windowStartMillis) {
                // WINDOW-START GATE: only ever present because of the extractor's lookback; never
                // genuinely missing-in-OMS. Not counted as pending — it is not "recent", it is
                // out-of-scope for this run's reporting window entirely.
                remove = true
                preWindow = true
            } else if (ownCreatedMillis > graceFloor) {
                remove = true
                pending = true
            }
            // CANCELLATION-REFUND SUPPRESSION — FIELD FIRST (2026-08-20). The Shopify return-refs
            // extract now stamps the order's own cancelledAt onto every event row, so for any row
            // carrying that key the answer is already in the row: decide inline, with no lookup,
            // no chunking, no cap and no fail-closed path to get wrong.
            //
            // Only a row from an extract PREDATING the field (key ABSENT, not null) falls through
            // to the Pass 1.5 point lookup — which is exactly why the extract always writes the
            // key, null included. Saved runs replay stored artifacts, so old files keep working.
            //
            // Candidates for that fallback are collected, never looked up inline: the lookup is
            // an HTTP call that must be batched, and this is the streaming pass that must not
            // block on network I/O. Independent of the grading decision above — a row already
            // removed as pending/pre-window needs no second reason to go.
            boolean cancelledByField = false
            if (missingInOms && !remove &&
                    EVENT_TYPE_REFUND.equalsIgnoreCase(normalize(data.get("refundOrReturnType")))) {
                if (data.containsKey(ORDER_CANCELLED_AT_FIELD)) {
                    if (normalize(data.get(ORDER_CANCELLED_AT_FIELD))) {
                        remove = true
                        cancelledByField = true
                    }
                } else if (cancelledOrderLookup != null) {
                    String orderId = normalize(data.get("orderId"))
                    String candidateRowId = DiffDocumentStreamSupport.rowIdOf(row)
                    if (orderId && candidateRowId) {
                        candidateRowIdsByOrderId.computeIfAbsent(orderId) { new LinkedHashSet<String>() }.add(candidateRowId)
                    }
                }
            }
            // SUPERSEDED-SIBLING SUPPRESSION: a missing-in-OMS RETURN row on an order OMS did
            // book a return for. Shopify keeps every Return object a shopper or agent ever
            // created on an order, including drafts that were superseded before any refund; OMS
            // books ONE return per settled outcome, keyed on the refund. So the leftovers are
            // Shopify bookkeeping, not gaps. RETURN ONLY — a second REFUND on an
            // already-reconciled order is a real event and must stay visible.
            // CANCELLED-ITEM SUPPRESSION (2026-08-21). A refund whose lines were never shipped is
            // an item cancellation, and OMS books a cancellation rather than a return — so no
            // counterpart can ever exist. Structural, like the order-level rule, not a
            // correlation: an item that never shipped cannot have been returned.
            //
            // Strictly FALSE, never falsy. The field is tri-state and null means "we could not
            // tell" (a truncated fulfillment view, or a refund whose line list saturated). Reading
            // null as false would suppress on ignorance, which is the one direction that hides
            // real differences.
            boolean cancelledItemSuppressed = false
            if (missingInOms && !remove &&
                    EVENT_TYPE_REFUND.equalsIgnoreCase(normalize(data.get("refundOrReturnType"))) &&
                    Boolean.FALSE == data.get(REFUND_LINE_EVER_FULFILLED_FIELD)) {
                remove = true
                cancelledItemSuppressed = true
            }
            boolean siblingSuppressed = false
            if (missingInOms && !remove && !omsOrderIds.isEmpty() &&
                    EVENT_TYPE_RETURN.equalsIgnoreCase(normalize(data.get("refundOrReturnType")))) {
                String siblingOrderId = normalize(data.get("orderId"))
                if (siblingOrderId && omsOrderIds.contains(siblingOrderId)) {
                    remove = true
                    siblingSuppressed = true
                }
            }
            // ORDER + LINE PAIRING candidates (DAR-BE-085, DAR-BE-086). Two kinds of missing-in-OMS row
            // can never pair by id, because no id both systems hold exists:
            //   UNKEYED_REFUND  — any REFUND carrying its lines; it pairs only with an OMS return the id
            //                     join could not have matched (no numeric Shopify id: AfterShip warranty
            //                     returns, keyed WARRANTY-<uuid>). A Shopify-keyed OMS return on the same
            //                     line belongs to a different refund and must not absorb this one.
            //   REBUILT_RETURN  — a RETURN rebuilt from its event because Shopify would not return the
            //                     order (older than 60 days). Keyed by the event id, so it pairs with any
            //                     OMS return on its lines entered no earlier than the lookback before it.
            // Collected here, resolved in bulk in Pass 1.6: the lookup is an HTTP call.
            if (missingInOms && !remove && returnLinesLookup != null) {
                String type = normalize(data.get("refundOrReturnType"))
                List<String> lineIds = splitLineIds(data.get(LINE_IDS_FIELD))
                String pairOrderId = normalize(data.get("orderId"))
                String pairRowId = DiffDocumentStreamSupport.rowIdOf(row)
                String kind = EVENT_TYPE_REFUND.equalsIgnoreCase(type) ? "UNKEYED_REFUND" :
                        (EVENT_TYPE_RETURN.equalsIgnoreCase(type) && Boolean.FALSE == data.get(ORDER_READABLE_FIELD) ? "REBUILT_RETURN" : null)
                if (kind && lineIds && pairOrderId && pairRowId) {
                    lineCandidates.add([rowId: pairRowId, orderId: pairOrderId, lineIds: lineIds,
                                        createdMillis: ownCreatedMillis, kind: kind] as Map<String, Object>)
                }
            }
            if (!remove) return

            String rowId = DiffDocumentStreamSupport.rowIdOf(row)
            if (!rowId) return
            removeIdsBySide.computeIfAbsent(side) { new LinkedHashSet<String>() }.add(rowId)
            if (pending) pendingCount++
            else if (preWindow) preWindowCount++
            else if (cancelledByField) cancelledByFieldCount++
            else if (siblingSuppressed) siblingReturnCount++
            else if (cancelledItemSuppressed) cancelledItemCount++
        }
        if (!scan.headerFound) {
            warnings.add("Return presence check skipped: diff document has no differences section.")
            return inert
        }
        if (!scan.complete) {
            warnings.add("Return presence check skipped: ${scan.problem()}".toString())
            return inert
        }
        // M2 posture (carried over from the retired matching code): surface malformed counts as an
        // ordinary (actionable) warning, deliberately NOT folded into the AUDIT_NOTE_PREFIX sentence,
        // so partitionAuditNotes keeps treating this as real signal rather than "show your work" noise.
        if (malformedCount > 0) {
            warnings.add("Return presence check could not grade ${malformedCount} reported-missing return/refund row(s) against the grace window (no parseable data.createdAt/data.entryDate); left as reported.".toString())
        }

        // Pass 1.5 — CANCELLATION-REFUND SUPPRESSION. Resolve each candidate order's OMS status in
        // chunks and fold the cancelled ones into the SAME removal set Pass 2 already consumes, so the
        // rewrite, the summary arithmetic and the audit-note plumbing are reused unchanged. Fails
        // closed at every step: a capped, failed, not-ok or throwing lookup suppresses nothing and
        // never fails the run.
        int cancelledRefundCount = cancelledByFieldCount
        if (cancelledOrderLookup != null && !candidateRowIdsByOrderId.isEmpty()) {
            List<String> orderIds = new ArrayList<>(candidateRowIdsByOrderId.keySet())
            // DAR-BE-180: past the cap, check what fits and name the rest. Skipping every order left a
            // month-long run (gorjana 102152, 1,297 orders) with no cancellation check at all.
            if (orderIds.size() > maxOrderLookups) {
                warnings.add("Cancellation-refund check covered ${maxOrderLookups} of ${orderIds.size()} candidate order(s) (lookup cap); the other ${orderIds.size() - maxOrderLookups} are left as reported.".toString())
                orderIds = orderIds.take(maxOrderLookups)
            }
            orderIds.collate(ORDER_LOOKUP_CHUNK_SIZE).each { List<String> chunk ->
                Map chunkResult
                try {
                    chunkResult = (Map) cancelledOrderLookup.call(chunk)
                } catch (Throwable t) {
                    // `return` skips THIS chunk only — one failed chunk must not discard a
                    // succeeding one, since each chunk is an independent batch of orders.
                    warnings.add("Cancellation-refund lookup failed for ${chunk.size()} order(s); those are left as reported.".toString())
                    failureDetails.add("Cancellation-refund lookup: ${normalize(t.message) ?: t.class.simpleName}".toString())
                    return
                }
                if (chunkResult?.ok != true) {
                    warnings.add("Cancellation-refund lookup did not complete for ${chunk.size()} order(s); those are left as reported.".toString())
                    if (chunkResult?.errors) failureDetails.add("Cancellation-refund lookup: ${((List) chunkResult.errors).join('; ')}".toString())
                    return
                }
                ((Map) (chunkResult.ordersByExternalId ?: [:])).each { Object orderIdKey, Object group ->
                    if (!containsCancelledOrder(group)) return
                    Set<String> rowIds = candidateRowIdsByOrderId.get(normalize(orderIdKey))
                    if (!rowIds) return
                    // Count only what this pass actually ADDS. A candidate is collected above
                    // (the orderCancelledAt key was absent) BEFORE the cancelled-item and
                    // superseded-sibling branches get their turn, so a row can already be in the
                    // removal set by the time its order comes back cancelled here. addAll is then
                    // a no-op on the Set while an unconditional += counted the same row a second
                    // time. The note's per-reason tallies are read as a breakdown of removedCount
                    // — a live returns run reported 37 + 15 + 2 = 54 reasons against 48 rows
                    // removed — so they must never exceed it.
                    Set<String> omsRemovals = removeIdsBySide.computeIfAbsent(omsSide) { new LinkedHashSet<String>() }
                    int alreadyRemoved = omsRemovals.size()
                    omsRemovals.addAll(rowIds)
                    cancelledRefundCount += omsRemovals.size() - alreadyRemoved
                }
            }
        }

        // Pass 1.6 — ORDER + LINE PAIRING. Same fail-closed posture and same removal set as Pass 1.5.
        int linePairedCount = 0
        if (returnLinesLookup != null && !lineCandidates.isEmpty()) {
            Set<String> alreadyRemoved = removeIdsBySide.get(omsSide) ?: ([] as Set<String>)
            List<Map<String, Object>> open = lineCandidates.findAll { !alreadyRemoved.contains(it.rowId) }
            Set<String> pairedRowIds = pairByOrderLine(open, returnLinesLookup, maxOrderLookups, warnings, failureDetails,
                    ((args?.spentReturnLines ?: []) as List).collect { it?.toString() } as Set<String>)
            if (pairedRowIds) {
                Set<String> omsRemovals = removeIdsBySide.computeIfAbsent(omsSide) { new LinkedHashSet<String>() }
                int before = omsRemovals.size()
                omsRemovals.addAll(pairedRowIds)
                linePairedCount = omsRemovals.size() - before
            }
        }

        int removedCount = (removeIdsBySide.values()*.size().sum() ?: 0) as int
        String auditNote = buildAuditNote(pendingCount, preWindowCount, graceHours, cancelledRefundCount, siblingReturnCount,
                cancelledItemCount, linePairedCount)
        if (removedCount == 0) {
            return [performed: true, rewritten: false, pendingCount: 0, preWindowSuppressedCount: 0,
                    malformedCount: malformedCount, removedCount: 0, removedMissingInFile1: 0, removedMissingInFile2: 0,
                    cancelledRefundSuppressedCount: 0, siblingReturnSuppressedCount: 0, cancelledItemSuppressedCount: 0,
                    linePairedCount: 0, warnings: warnings, auditNote: auditNote, failureDetails: failureDetails] as Map<String, Object>
        }

        // Pass 2 — remove by side; the counts are the rows actually removed, so a repeated id counts every row (S20 F6).
        Map<String, Long> keptByBucket = [:]
        Map<String, Integer> dropped = DiffDocumentStreamSupport.removeMissingRowsBySide(diffFile, ".returns-verify-tmp",
                removeIdsBySide, auditNote, keptByBucket)
        int removedMissingInFile1 = dropped.get(DiffDocumentStreamSupport.FILE_1) ?: 0
        int removedMissingInFile2 = dropped.get(DiffDocumentStreamSupport.FILE_2) ?: 0

        return [performed: true, rewritten: true, pendingCount: pendingCount, preWindowSuppressedCount: preWindowCount,
                malformedCount: malformedCount, removedCount: removedMissingInFile1 + removedMissingInFile2,
                removedMissingInFile1: removedMissingInFile1, removedMissingInFile2: removedMissingInFile2,
                cancelledRefundSuppressedCount: cancelledRefundCount,
                siblingReturnSuppressedCount: siblingReturnCount,
                cancelledItemSuppressedCount: cancelledItemCount,
                linePairedCount: linePairedCount,
                warnings: warnings, auditNote: auditNote, failureDetails: failureDetails, keptByBucket: keptByBucket] as Map<String, Object>
    }

    /**
     * ORDER + LINE PAIRING. Looks up the OMS return lines on every candidate's order, then pairs each
     * candidate, oldest first, only when EVERY line it touched finds an eligible OMS return line not
     * already used by an earlier candidate — one OMS return line accounts for one Shopify event. Partial
     * coverage pairs nothing. A capped, failed, not-ok or throwing lookup pairs nothing for that chunk.
     */
    private static Set<String> pairByOrderLine(List<Map<String, Object>> candidates, Closure returnLinesLookup,
                                               int maxOrderLookups, List<String> warnings, List<String> failureDetails,
                                               Set<String> alreadySpent = [] as Set) {
        Set<String> paired = new LinkedHashSet<String>()
        List<String> orderIds = candidates.collect { it.orderId as String }.unique()
        if (orderIds.isEmpty()) return paired
        if (orderIds.size() > maxOrderLookups) {
            // DAR-BE-180: check what fits, name the rest; candidates on unchecked orders stay reported.
            warnings.add("Order-line pairing covered ${maxOrderLookups} of ${orderIds.size()} candidate order(s) (lookup cap); the other ${orderIds.size() - maxOrderLookups} are left as reported.".toString())
            orderIds = orderIds.take(maxOrderLookups)
        }
        Map<String, List<Map>> linesByOrderId = [:]
        orderIds.collate(ORDER_LOOKUP_CHUNK_SIZE).each { List<String> chunk ->
            Map chunkResult
            try {
                chunkResult = (Map) returnLinesLookup.call(chunk)
            } catch (Throwable t) {
                warnings.add("Order-line pairing lookup failed for ${chunk.size()} order(s); those are left as reported.".toString())
                failureDetails.add("Order-line pairing lookup: ${normalize(t.message) ?: t.class.simpleName}".toString())
                return
            }
            if (chunkResult?.ok != true) {
                warnings.add("Order-line pairing lookup did not complete for ${chunk.size()} order(s); those are left as reported.".toString())
                if (chunkResult?.errors) failureDetails.add("Order-line pairing lookup: ${((List) chunkResult.errors).join('; ')}".toString())
                return
            }
            ((Map) (chunkResult.returnLinesByExternalId ?: [:])).each { Object key, Object lines ->
                String orderId = normalize(key)
                if (orderId && chunk.contains(orderId) && lines instanceof List) linesByOrderId.put(orderId, (List<Map>) lines)
            }
        }

        // OC185: lines an earlier pass (rebuilt return pairing) spent start out used.
        Set<String> usedReturnLines = new HashSet<String>(alreadySpent ?: [])
        candidates.sort { Map a, Map b -> ((Long) a.createdMillis) <=> ((Long) b.createdMillis) }.each { Map<String, Object> candidate ->
            List<Map> available = (linesByOrderId.get(candidate.orderId as String) ?: []).findAll { Map line ->
                eligibleForPairing(line, candidate) && !usedReturnLines.contains(returnLineKey(line))
            }
            List<String> claimed = []
            boolean covered = ((List<String>) candidate.lineIds).every { String lineId ->
                Map match = available.find { Map line -> normalize(line.lineId) == lineId && !claimed.contains(returnLineKey(line)) }
                if (match == null) return false
                claimed.add(returnLineKey(match))
                return true
            }
            if (!covered) return
            usedReturnLines.addAll(claimed)
            paired.add(candidate.rowId as String)
        }
        return paired
    }

    private static boolean eligibleForPairing(Map line, Map<String, Object> candidate) {
        if (candidate.kind == "UNKEYED_REFUND") return line.shopifyKeyed != true
        Long entryMillis = parseMillisOrNull(line.entryDate)
        return entryMillis != null && entryMillis >= ((Long) candidate.createdMillis) - REBUILT_RETURN_PAIR_LOOKBACK_MILLIS
    }

    private static String returnLineKey(Map line) {
        return "${normalize(line.returnId)}|${normalize(line.returnItemSeqId)}".toString()
    }

    private static List<String> splitLineIds(Object raw) {
        String text = normalize(raw)
        if (!text) return []
        return text.split(",").collect { normalize(it) }.findAll { it }.unique()
    }

    /**
     * The row's data column is itself a JSON-encoded STRING (CompareDatasetSupport's
     * convertMissingDiffToRuleSetDiffDataset carries it through as `to_json(struct(col("*")))`), so
     * reading it needs a second parse beyond the row's own. Defensively accepts an already-decoded Map
     * too, in case a future writer stops double-encoding it.
     */
    private static Map parseEmbeddedData(JsonSlurper slurper, Object rawData) {
        if (rawData instanceof Map) return (Map) rawData
        String text = normalize(rawData)
        if (!text) return null
        try {
            Object parsed = slurper.parseText(text)
            return parsed instanceof Map ? (Map) parsed : null
        } catch (Exception ignored) {
            return null
        }
    }

    /**
     * Accepts a raw Number, an all-digits String (an epoch-millis integer once ValueSupport.normalize
     * has stringified it — OMS entryDate is serialized this way), or an ISO-8601 String (Shopify
     * createdAt). Returns null rather than a sentinel on failure — a null date must never look
     * artificially "old" or "young"; see the malformedCount handling at the call site.
     */
    static Long parseMillisOrNull(Object rawTimestamp) {
        if (rawTimestamp instanceof Number) return ((Number) rawTimestamp).longValue()
        String value = normalize(rawTimestamp)
        if (!value) return null
        if (ALL_DIGITS_PATTERN.matcher(value).matches()) {
            try {
                return Long.parseLong(value)
            } catch (NumberFormatException ignored) {
                return null
            }
        }
        try {
            return Instant.parse(value).toEpochMilli()
        } catch (Exception ignored) {
            return null
        }
    }

    /**
     * True when ANY record in an OMS order group is cancelled. Groups routinely carry several records
     * (split shipments); the live probe saw 1,093 status values across 579 orders. Accepts a bare Map
     * as well as a List, since the lookup contract only promises "an order group".
     */
    private static boolean containsCancelledOrder(Object group) {
        List records = (group instanceof List) ? (List) group : (group == null ? [] : [group])
        return records.any { Object record ->
            record instanceof Map && CANCELLED_ORDER_STATUS_ID.equalsIgnoreCase(normalize(((Map) record).get("statusId")))
        }
    }

    /**
     * Streaming scan of the OMS extract for the set of orders OMS booked a return for. Deliberately
     * NOT a JsonSlurper parse: a backfill window's extract reaches GB scale and exactly one field is
     * wanted. A null/absent/unreadable file yields an EMPTY set, which disables the suppression
     * entirely rather than suppressing on incomplete knowledge.
     *
     * DAR-BE-318 (Ruling 3b2b-11): where the OMS side kept in Spark (a .keep.json beside the extract) the
     * extract also holds the returns Keep set aside, which booked nothing for the run; only the kept
     * records (and the extract's other top-level fields, which the scan below reads too) give orders.
     *
     * An extract that is there but cannot be read says so in {@code warnings} (DAR-OPS-029 S20): the rule then
     * suppresses nothing, which over-reports, and the run must say why.
     */
    protected static Set<String> readOmsOrderIds(File omsExtractFile, List<String> warnings = null) {
        Set<String> ids = new HashSet<String>()
        if (omsExtractFile == null || !omsExtractFile.isFile()) return ids
        try {
            if (KeepArtifacts.forExtract(omsExtractFile) != null) {
                Map head = KeepArtifacts.forEachKeptRecord(omsExtractFile) { Map record -> addOrderExternalIds(record, ids) }
                addOrderExternalIds(head, ids)
                return ids
            }
            omsExtractFile.withReader("UTF-8") { Reader reader ->
                StringBuilder buffer = new StringBuilder()
                char[] chunk = new char[8192]
                int read
                while ((read = reader.read(chunk)) > 0) {
                    buffer.append(chunk, 0, read)
                    def matcher = ORDER_EXTERNAL_ID.matcher(buffer)
                    int consumed = 0
                    while (matcher.find()) { ids.add(matcher.group(1)); consumed = matcher.end() }
                    if (consumed > 0) buffer.delete(0, consumed)
                    // Keep a short tail so a match split across two chunk boundaries still resolves.
                    if (buffer.length() > 8192) buffer.delete(0, buffer.length() - 512)
                }
            }
        } catch (Exception e) {
            // Fail open: an unreadable extract must not suppress anything, and must not fail the run.
            logger.warn("Return presence check could not read the OMS extract", e)
            warnings?.add("Return presence check could not read the OMS extract; the superseded-return rule did not run, so those returns are left as reported.")
            return new HashSet<String>()
        }
        return ids
    }

    /** Every non-empty text orderExternalId at any depth of value: what ORDER_EXTERNAL_ID finds in its JSON text. */
    private static void addOrderExternalIds(Object value, Set<String> ids) {
        if (value instanceof Map) {
            ((Map) value).each { Object key, Object v ->
                if (key == "orderExternalId" && v instanceof String) {
                    if (!((String) v).isEmpty()) ids.add((String) v)
                } else {
                    addOrderExternalIds(v, ids)
                }
            }
        } else if (value instanceof List) {
            ((List) value).each { Object v -> addOrderExternalIds(v, ids) }
        }
    }

    /**
     * One sentence the operator always gets — even a run with nothing pending shows its work. The
     * window-start clause is only appended when it can actually apply (mirrors the retired
     * suppression-caveat sentence's own "never a blanket disclaimer" rule).
     */
    private static String buildAuditNote(int pendingCount, int preWindowCount, int graceHours,
                                         int cancelledRefundCount, int siblingReturnCount = 0,
                                         int cancelledItemCount = 0, int linePairedCount = 0) {
        String note = "${AUDIT_NOTE_PREFIX}${pendingCount} pending (younger than ${graceHours}h)."
        if (preWindowCount > 0) {
            note += " ${preWindowCount} pre-window Shopify event(s) excluded from the missing-in-OMS count (extractor lookback artifact, not a genuine gap)."
        }
        if (cancelledRefundCount > 0) {
            note += " ${cancelledRefundCount} cancellation refund(s) suppressed from the missing-in-OMS count — the originating order is cancelled, which books no return in OMS."
        }
        if (siblingReturnCount > 0) {
            note += " ${siblingReturnCount} superseded return(s) suppressed from the missing-in-OMS count — OMS booked a return for the same order, so the leftover Shopify Return object is bookkeeping, not a gap."
        }
        if (cancelledItemCount > 0) {
            note += " ${cancelledItemCount} cancelled-item refund(s) suppressed from the missing-in-OMS count — the refunded line was never shipped, so it cannot have been returned and OMS books a cancellation instead."
        }
        if (linePairedCount > 0) {
            note += " ${linePairedCount} return(s) or refund(s) matched to an OMS return on the same order line — the two systems share no id for these (AfterShip warranty returns, or orders past Shopify's 60-day read limit)."
        }
        return note
    }
}
