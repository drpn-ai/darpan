package darpan.reconciliation.conclusion

import darpan.facade.reconciliation.DiffDetailClassifier
import darpan.facade.reconciliation.DiffDocumentStreamSupport
import darpan.conclusion.brain.BrainConclude
import darpan.reconciliation.source.KeepArtifacts
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/**
 * DAR-UI-044. The conclude pass: after the compare and the verify passes, every finding gets the
 * conclusion the scope's rules reach about it, and the summary gets a count per conclusion.
 *
 * Evidence for a finding comes from both sides: the side the record is present in carries it on the
 * row itself (`data`); the other side is looked up by compare key among that side's KEPT extract
 * records and among the records its source filters EXCLUDED (the sidecar). A side that had filters but
 * whose sidecar is missing or truncated cannot tell excluded from absent, so its presence is UNKNOWN,
 * which no rule accepts: the finding reads Unexplained rather than a false "Not found".
 *
 * Streams everything it reads (DAR-BE-095, Aditi 2026-10-22: production runs on limited resources): the result
 * document row by row, and each side's extract and excluded-records sidecar record by record
 * (JsonRecordStream), keeping in memory only the records whose key a finding needs. Before, an extract was
 * parsed whole, and a month of gorjana invoices with its sidecar ran a 512 MB JVM out of heap. A side whose
 * key this pass cannot rebuild the way the compare built it (spec.keyReliable false) reads UNKNOWN.
 *
 * Conclusions come from ConclusionTreeEngine (DAR-BE-063): a rule tree fired by Drools; a flat catalogue
 * is a tree of roots and concludes exactly as the DAR-UI-044 evaluator did.
 */
class RunConclusionSupport {

    static final String TMP_SUFFIX = "conclude-tmp"
    /** Records kept per key: enough to judge "every record under this key", bounded for a hot key. */
    static final int MAX_RECORDS_PER_KEY = 1000
    /**
     * DAR-UI-099: the records sharing a row's first key field (every line of its order, on a side keyed by order + line)
     * that ride on the row as firstKeyRecords, at most this many per side. Aditi: "always make sure all lines are present
     * within the order". Lines past it are counted per side as firstKeyRecordsOmitted, never dropped silently.
     */
    static final int MAX_FIRST_KEY_RECORDS = 60
    /**
     * DAR-BE-151: findings the brain takes per run; past it the tree concludes the rest, with a warning. Each is kept slim
     * (the present record and the other side's first-field presence only), so the pass stays bounded. Tunable for tests.
     */
    static final int DEFAULT_MAX_BRAIN_FINDINGS = 20_000
    static int maxBrainFindings = DEFAULT_MAX_BRAIN_FINDINGS

    /** Restores the tunable cap (DAR-OPS-026 shared-Moqui harness). */
    static void resetForTests() {
        maxBrainFindings = DEFAULT_MAX_BRAIN_FINDINGS
    }
    /**
     * DAR-OPS-034 (A6): borrowed rows the conclude step's metadata lists one by one (rowKey, code, findingId); past it they
     * are only counted (borrowCounts, borrowsOmitted), so the step's metrics stay within their column.
     */
    static final int MAX_BORROW_TRAIL = 25

    /**
     * DAR-OPS-034 (A6). The KnownCause facts of a pass's rows, by row key: args.knownCauses, always called with two arguments
     * (Collection<String> rowKeys, Map<String, Set<String>> presentSides: rowKey -> the sides its own record is on) and
     * answering rowKey -> [KnownCause], when the caller hands one (RunConclusionStep; null: none), else KnownCauseReader's read as the
     * thread's active tenant for the scope the rows name (the change backtest, so it counts borrows as a run would, with no
     * change of its own). The reader inserts nothing while conclusions.borrow.enabled is off for the tenant.
     */
    static Map<String, List<Map>> knownCausesOf(Map args, Map prepared) {
        Collection<String> rowKeys = (Collection<String>) prepared.rowKeys
        if (!rowKeys) return [:]
        if (args.containsKey("knownCauses")) {
            Closure read = (Closure) args.knownCauses
            return read == null ? [:] : ((Map<String, List<Map>>) read.call(rowKeys, (Map) prepared.presentSides ?: [:]) ?: [:])
        }
        return KnownCauseReader.forActiveTenant(rowKeys, (String) prepared.compareScopeId, (Map<String, Set<String>>) prepared.presentSides)
    }
    /**
     * DAR-OPS-029 S03a (lens E3): the one instant a conclude pass measures WITHIN_HOURS back from: args.asOf (a Timestamp,
     * Date or epoch millis: the run's own time, so a replay concludes as the run did), else the clock, read once per pass.
     */
    static long asOfOf(Map args) {
        Object asOf = args?.get("asOf")
        if (asOf instanceof Date) return ((Date) asOf).getTime()
        if (asOf instanceof Number) return ((Number) asOf).longValue()
        if (asOf != null) throw new IllegalArgumentException("asOf is a Timestamp, Date or epoch millis, got: ${asOf}")
        return System.currentTimeMillis()
    }

    /** DAR-BE-118: ids per lookup call. */
    static final int LOOKUP_BATCH = 500
    static Map concludeRun(Map args) {
        List<Map> rules = (List<Map>) (args.rules ?: [])
        if (!rules && !args.brain) return [ran: false]
        // Compiled BEFORE the document is touched: a tree that does not compile throws here, and
        // RunConclusionStep ends the step FAILED with the document exactly as the compare wrote it.
        // DAR-BE-151: a brain scope whose only rows are brain fix text has no tree.
        ConclusionTreeEngine engine = rules ? ConclusionTreeEngine.compile(rules) : null
        try {
            return concludeWith(engine, rules, args)
        } finally {
            engine?.close()
        }
    }

    static final String OUTCOME_HIDE = "HIDE"
    /** DAR-BE-196: the rows this rule concludes are expected: no statement counts them, they close with this cause. */
    static final String OUTCOME_EXPECTED = "EXPECTED"

    /**
     * DAR-BE-157. Takes hidden rows off a run's counts, wherever they are kept: a row missing from FILE_2 is one only in
     * FILE_1, and the reverse; a hidden field-difference row is one rule difference fewer. Every hidden row comes off the
     * total and off its own bucket's count, so the total stays the sum of the buckets. A single-sided run's FINDING rows
     * have no bucket count (only the total). Only the keys present are changed; no hidden rows, no change.
     */
    /**
     * DAR-BE-427. A conclude pass's result taken off a run's counts: its hidden rows and its expected ones (Aditi 2026-12-09:
     * expected rows never count), per bucket and per rule, with the sides whose every repeat neither counts. Every run path
     * calls this, so the stored counts, the run card and its verdict, the run list and the dashboard tiles agree.
     */
    static void applyConcluded(Map counts, Map concluded, String totalKey = "differenceCount") {
        if (concluded == null) return
        applyHidden(counts, (Map) (concluded.uncountedByBucket ?: concluded.hiddenByBucket), totalKey,
                (Collection) concluded.repeatSidesCleared, (Map) (concluded.uncountedByRule ?: concluded.hiddenByRule))
    }

    /** Two per-bucket (or per-rule) tallies summed. */
    static Map<String, Integer> sumBuckets(Map<String, Integer> a, Map<String, Integer> b) {
        Map<String, Integer> out = new LinkedHashMap<>((Map<String, Integer>) (a ?: [:]))
        ((Map<String, Integer>) (b ?: [:])).each { String k, Integer v -> out.put(k, (out.get(k) ?: 0) + (v ?: 0)) }
        return out
    }

    static void applyHidden(Map counts, Map hiddenByBucket, String totalKey = "differenceCount", Collection<String> clearedSides = null,
                            Map hiddenByRule = null) {
        if (!counts || !hiddenByBucket) return
        // DAR-BE-432 (DOLLS_KILL 2026-11-30: "4 to dig into" over "Fulfillment Sync Mismatch: 10"): the per-rule tally is counted
        // at compare; a hidden rule row comes off its own rule's line too, and a rule whose every row was hidden leaves the list
        if (hiddenByRule && counts.get("ruleDifferenceFields") instanceof List) {
            counts.put("ruleDifferenceFields", ((List<Map>) counts.get("ruleDifferenceFields")).collect { Map tally ->
                String key = tally?.ruleId ? "R:${tally.ruleId}".toString() : "F:${tally?.field}".toString()
                int gone = (hiddenByRule.get(key) ?: 0) as int
                return gone ? (new LinkedHashMap(tally) + [count: Math.max(0, ((tally.count ?: 0) as int) - gone)]) : tally
            }.findAll { ((it?.count ?: 0) as int) > 0 }.sort { -((it.count ?: 0) as int) })
        }
        int onlyIn1 = (hiddenByBucket.get("MISSING_FROM_FILE_2") ?: 0) as int
        int onlyIn2 = (hiddenByBucket.get("MISSING_FROM_FILE_1") ?: 0) as int
        int all = ((hiddenByBucket.values().sum(0)) ?: 0) as int
        Closure minus = { String key, int n -> if (n && counts.get(key) != null) counts.put(key, Math.max(0, (counts.get(key) as int) - n)) }
        minus(totalKey, all)
        minus("onlyInFile1Count", onlyIn1)
        minus("missingInFile2Count", onlyIn1)
        minus("onlyInFile2Count", onlyIn2)
        minus("missingInFile1Count", onlyIn2)
        minus("missingObjectDifferenceCount", onlyIn1 + onlyIn2)
        minus("ruleDifferenceCount", (hiddenByBucket.get("RULE") ?: 0) as int)
        // DAR-BE-337: a rule can explain repeated keys too (gorjana: a Happiness Guarantee return with two resolutions has one RMA
        // per resolution). Once it hid every repeated-key row, the warning that announced them goes with them; a repeat no rule
        // explains keeps it, and the run still says it did not finish cleanly.
        int duplicates = (hiddenByBucket.findAll { k, v -> k?.toString()?.startsWith("DUPLICATE_IN_FILE_") }.values().sum(0) ?: 0) as int
        minus("duplicateDifferenceCount", duplicates)
        if (!(counts.get("processingWarnings") instanceof List)) return
        if (clearedSides != null) {
            // DAR-OPS-029 S99-015: per side. The conclude pass names the sides whose every repeat a rule hid (repeatSidesCleared).
            if (clearedSides) counts.put("processingWarnings", withoutRepeatedKeyWarning((List) counts.get("processingWarnings"), clearedSides))
        } else if (duplicates && counts.get("duplicateDifferenceCount") == 0) {
            counts.put("processingWarnings", withoutRepeatedKeyWarning((List) counts.get("processingWarnings")))
        }
    }

    /**
     * The warnings without the compare's repeated-key one (it ends in RuleSetCompareScopeAdapter.DUPLICATE_KEY_WARNING_TAIL);
     * with sides, only the ones naming those sides ("... FILE_1 (HotWax) has N key(s) ...").
     */
    static List withoutRepeatedKeyWarning(List warnings, Collection<String> sides = null) {
        return (warnings ?: []).findAll {
            String text = it?.toString()
            if (!text?.endsWith(darpan.reconciliation.core.RuleSetCompareScopeAdapter.DUPLICATE_KEY_WARNING_TAIL)) return true
            if (sides == null) return false
            def named = text =~ /\b(FILE_[12]) \(/
            return !(named.find() && sides.contains(named.group(1)))
        }
    }

    /**
     * DAR-BE-159. The conclusion each row of a result document reaches under these rules, read-only: the same evidence and
     * the same compiled tree the conclude pass uses, but the document is not rewritten, no lookup is asked and no brain is
     * consulted, so no system is read live. visit(row, conclusion [code, label, nodeId, ...]) per row, in order.
     * args.markHidden (DAR-OPS-034 A8): a row concludeRun would hide (a HIDE code, or a partner row with its hidden repeats,
     * Aditi D7) is visited with conclusion.hiddenAs, the code it is hidden under; a borrowed row never is (A6 ruling 4).
     * args.withSides: each conclusion also carries sides, the evidence the tree read (FILE_1/FILE_2 -> presence, records).
     */
    static void concludeEach(Map args, Closure visit) {
        List<Map> rules = (List<Map>) (args.rules ?: [])
        ConclusionTreeEngine engine = rules ? ConclusionTreeEngine.compile(rules) : null
        long asOf = asOfOf(args)
        try {
            Map prepared = evidenceOf(args)
            Closure<Map> finding = (Closure<Map>) prepared.finding
            // DAR-OPS-034 (A6): the same KnownCause facts the run's own pass inserts, so a backtest counts borrows as a run would.
            Map<String, List<Map>> known = engine ? knownCausesOf(args, prepared) : [:]
            Closure<Map> conclude = { Map row ->
                Map f = finding(row)
                String key = row.get("primaryId")?.toString()
                return [f: f, conclusion: engine ? engine.conclude([f + [rowKey: key]], asOf, known.get(key) ?: [])[0] :
                        ConclusionTreeSupport.result(ConclusionTreeSupport.newFact((String) f.bucket, (Map) f.sides, asOf))]
            }
            Set<String> hiddenCodes = args.markHidden == true ? (rules.findAll { it.get("outcome")?.toString() == OUTCOME_HIDE }
                    .collect { it.get("conclusionEnumId")?.toString() }.findAll { it } as Set<String>) : ([] as Set<String>)
            Map<String, Map<String, String>> hiddenRepeats = hiddenCodes ?
                    hiddenRepeatedKeys((File) args.diffFile, finding, conclude,
                            { Map c -> hiddenCodes.contains(c?.code?.toString()) && !c?.borrowedFrom }) : [:]
            readRows((File) args.diffFile) { Map row ->
                Map one = conclude(row)
                Map conclusion = (Map) one.conclusion
                if (hiddenCodes && !conclusion.borrowedFrom) {
                    String code = conclusion.code?.toString()
                    String hiddenAs = hiddenCodes.contains(code) ? code :
                            pairedHiddenBy((String) ((Map) one.f).bucket, row.get("primaryId")?.toString(), hiddenRepeats)
                    if (hiddenAs) conclusion = conclusion + [hiddenAs: hiddenAs]
                }
                if (args.withSides == true) conclusion = conclusion + [sides: ((Map) one.f).sides]
                visit.call(row, conclusion)
            }
        } finally {
            engine?.close()
        }
    }

    /**
     * Both sides' evidence for every row of the document: each side's KEPT and EXCLUDED records for the keys the rows
     * need, and finding(row) -> [bucket, sides]. Reads the document and the extracts; writes nothing.
     */
    private static Map evidenceOf(Map args) {
        File diffFile = (File) args.diffFile
        String file1Label = (String) args.file1Label
        String file2Label = (String) args.file2Label
        boolean singleSided = args.singleSided == true
        Map sideSpecs = [FILE_1: (Map) args.file1, FILE_2: singleSided ? null : (Map) args.file2]
        // DAR-BE-157: a side's evidence may name the field holding the OTHER side's key (a HotWax product's NetSuite id), so
        // a row keyed apart from it (DUPLICATE:22139:M100880) still shows the record the other side has. Evidence only.
        Map<String, String> otherSideKeyFields = [:]
        sideSpecs.each { String side, Map spec ->
            String field = ((Map) (spec?.evidence ?: [:])).get("otherSideKeyField")?.toString()
            if (field) otherSideKeyFields.put(side, field)
        }
        JsonSlurper keySlurper = new JsonSlurper()

        // Pass 1: which keys do the findings need?
        Set<String> neededKeys = new HashSet<>()
        Set<String> neededFirstFields = new HashSet<>()
        // DAR-OPS-034 (A6): the rows' own keys, which the KnownCause read links to records with open findings, and the scope
        // the rows name (whose own audit findings it leaves out)
        Set<String> rowKeys = new LinkedHashSet<>()
        // and the sides each row's own record is on, so the read also links a row to its own record (no index row needed)
        Map<String, Set<String>> presentSides = [:]
        String compareScopeId = null
        readRows(diffFile) { Map row ->
            String key = row.get("primaryId")?.toString()
            compareScopeId = compareScopeId ?: row.get("compareScopeId")?.toString()
            if (key) {
                rowKeys.add(key)
                presentSides.computeIfAbsent(key) { new LinkedHashSet<String>() }
                        .addAll(singleSided ? ["FILE_1"] : sidesPresent(bucketOf(row, file1Label, file2Label)))
                neededKeys.add(key)
                neededFirstFields.add(ConclusionKeySupport.firstField(key))
            }
            if (otherSideKeyFields) {
                Map data = parseData(keySlurper, row.get("data"))
                otherSideKeyFields.values().each { String field -> if (data.get(field) != null) neededKeys.add(data.get(field).toString()) }
            }
        }

        Map<String, Map> index = [:]
        List<String> unknownSides = []
        sideSpecs.each { String side, Map spec ->
            if (spec == null) return
            Map sideIndex = indexSide(spec, neededKeys, neededFirstFields)
            index.put(side, sideIndex)
            if (sideIndex.unknownWhenAbsent) unknownSides.add(side)
        }

        JsonSlurper slurper = new JsonSlurper()
        Closure<Map> finding = { Map row ->
            String bucket = singleSided ? "FINDING" : bucketOf(row, file1Label, file2Label)
            String key = row.get("primaryId")?.toString()
            // A DUPLICATE_IN_FILE_2 row, and its FILE_2 partner row DUPLICATE_IN_FILE_2_PAIRED (Aditi D7), are FILE_2's record.
            String presentSide = singleSided ? "FILE_1" :
                    (bucket == "MISSING_FROM_FILE_1" || bucket?.startsWith("DUPLICATE_IN_FILE_2") ? "FILE_2" : "FILE_1")
            Map presentRecord = parseData(slurper, row.get("data"))

            Map sides = [:]
            sideSpecs.each { String side, Map spec ->
                if (spec == null) return
                if (side == presentSide) {
                    // The row carries ONE record per key; the side's index carries every record the
                    // compare collapsed into it, so field conditions can require all of them.
                    List keptUnderKey = (List) ((Map) ((Map) index.get(side))?.get("keptFull"))?.get(key)
                    sides.put(side, [presence: "KEPT", record: presentRecord, records: keptUnderKey ?: [presentRecord],
                                     firstFieldPresence: "KEPT", firstFieldRecord: presentRecord])
                } else {
                    sides.put(side, lookup((Map) index.get(side), key))
                }
            }
            return [bucket: bucket, sides: sides]
        }
        return [sideSpecs: sideSpecs, otherSideKeyFields: otherSideKeyFields, index: index, unknownSides: unknownSides,
                finding: finding, rowKeys: rowKeys, presentSides: presentSides, compareScopeId: compareScopeId]
    }

    private static Map concludeWith(ConclusionTreeEngine engine, List<Map> rules, Map args) {
        File diffFile = (File) args.diffFile
        String file1Label = (String) args.file1Label
        String file2Label = (String) args.file2Label
        Map prepared = evidenceOf(args)
        // DAR-BE-198 (b): the run's Unexplained rows are expected (RuleSetCompareScope.unexplainedOutcome EXPECTED).
        boolean unexplainedExpected = args.unexplainedExpected == true
        long asOf = asOfOf(args)
        Map sideSpecs = (Map) prepared.sideSpecs
        Map<String, String> otherSideKeyFields = (Map<String, String>) prepared.otherSideKeyFields
        Map<String, Map> index = (Map<String, Map>) prepared.index
        List<String> unknownSides = (List<String>) prepared.unknownSides
        Closure<Map> finding = (Closure<Map>) prepared.finding
        JsonSlurper slurper = new JsonSlurper()

        Map<String, Integer> counts = new LinkedHashMap<>()
        Map<String, String> labels = new LinkedHashMap<>()
        rules.each { Map rule ->
            String code = rule.get("conclusionEnumId")?.toString()
            if (code && !counts.containsKey(code)) {
                counts.put(code, 0)
                labels.put(code, rule.get("label")?.toString() ?: code)
            }
        }
        counts.put(ConclusionTreeSupport.UNEXPLAINED, 0)
        labels.put(ConclusionTreeSupport.UNEXPLAINED, ConclusionTreeSupport.UNEXPLAINED_LABEL)
        // DAR-BE-157: a rule whose outcome is HIDE concludes rows that are not differences anyone needs to see (an item NetSuite
        // no longer uses); they leave the result, and the summary says how many and why.
        // DAR-BE-462: a brain cause's outcome is the tenant's too. Its BRAIN row is never compiled into the tree (args.brainOutcomes
        // carries what it says), and its EXPECTED or HIDE decides as a tree rule's does, over the shared DRL's Cause.fix.
        List<Map> withOutcome = rules + ((List<Map>) (args.brainOutcomes ?: []))
        Set<String> hiddenCodes = withOutcome.findAll { it.get("outcome")?.toString() == OUTCOME_HIDE }
                .collect { it.get("conclusionEnumId")?.toString() }.findAll { it } as Set<String>
        Set<String> expectedCodes = withOutcome.findAll { it.get("outcome")?.toString() == OUTCOME_EXPECTED }
                .collect { it.get("conclusionEnumId")?.toString() }.findAll { it } as Set<String>
        // DAR-BE-444 (d): an EXPECTED "not mine" rule names the check that reports its rows (by code, as expectedCodes).
        Map<String, String> ownerByCode = withOutcome.findAll { it.get("outcome")?.toString() == OUTCOME_EXPECTED && it.get("ownerCheckCode") }
                .collectEntries { [(it.get("conclusionEnumId")?.toString()): it.get("ownerCheckCode").toString()] }
        // DAR-BE-427: an EXPECTED rule that carries holds its rows' first keys for the automation's next run (one per order).
        Set<String> carryCodes = rules.findAll { it.get("outcome")?.toString() == OUTCOME_EXPECTED && it.get("carryNextRun")?.toString() == "Y" }
                .collect { it.get("conclusionEnumId")?.toString() }.findAll { it } as Set<String>
        Map<String, String> held = new LinkedHashMap<>()
        Map<String, Integer> hidden = new LinkedHashMap<>()
        Map<String, Integer> hiddenByBucket = new LinkedHashMap<>()
        // DAR-BE-432: hidden rule rows by the key RuleDiffSupport.fieldTally groups them under ("R:<ruleId>", else "F:<field>")
        Map<String, Integer> hiddenByRule = new LinkedHashMap<>()

        Map<String, Map<String, Map>> answers = engine ? lookUp(engine, rules, args, diffFile, finding, asOf) : [:]
        // DAR-OPS-034 (A6): the KnownCause facts of the rows, read once for the pass, after the lookups (a lookup decides
        // whether a tree node matches, and the tree always wins). They borrow through the tree's session, so a scope with no
        // tree borrows nothing; its brain still reads them as facts.
        Map<String, List<Map>> known = knownCausesOf(args, prepared)
        // DAR-OPS-034 (A6): the step's own trail of borrowed rows; never written to the document.
        List<Map> borrows = []
        Map<String, Integer> borrowCounts = new LinkedHashMap<>()
        // DAR-OPS-034 review item 4: every borrowed row's key, in memory only, so the audit write marks the findings whose cause
        // was borrowed (AuditFinding.conclusionBorrowed) and a later pass never borrows it again.
        Set<String> borrowedKeys = new LinkedHashSet<>()
        // DAR-BE-151: a scope in the brain is concluded by it first; the tree concludes what the brain leaves unexplained.
        Map brain = null
        if (args.brain instanceof Map) {
            // DAR-BE-151: only the rows its statements read count toward the cap; the tree concludes the others. OC198 (DAR-OPS-029
            // S03b): past the cap the brain takes the first by key, not by row order, so pass 1 reads only the keys.
            List<String> brainKeys = []
            readRows(diffFile) { Map row ->
                if (finding(row).bucket in darpan.conclusion.brain.BrainConclude.BUCKETS) brainKeys.add(row.get("primaryId")?.toString() ?: "")
            }
            int total = brainKeys.size()
            Set<String> taken = total > maxBrainFindings ? (brainKeys.sort(false).take(maxBrainFindings) as Set<String>) : null
            brainKeys = null
            List<Map> findings = []
            readRows(diffFile) { Map row ->
                Map f = finding(row)
                if (!(f.bucket in darpan.conclusion.brain.BrainConclude.BUCKETS)) return
                String key = row.get("primaryId")?.toString()
                if (taken != null && !taken.contains(key ?: "")) return
                findings.add(slimFinding(f, key))
            }
            // DAR-OPS-034 (A6): the same KnownCause facts, so a brain rule can read a linked record's cause as a fact.
            brain = BrainConclude.run((Map) args.brain + [findings: findings, knownCauses: known])
            if (total > maxBrainFindings) {
                ((List) brain.warnings).add("The brain concluded ${maxBrainFindings} of ${total} findings; the tree concluded the rest".toString())
            }
        }

        // One row's finding, with what each lookup found attached, and the conclusion it reaches.
        Closure<Map> concludeRow = { Map row ->
            Map f = finding(row)
            Map sides = (Map) f.sides
            // DAR-BE-372 rule 2: what each lookup found for this row rides on it too, so a finding keeps the other system's
            // record its rules read (R13's HotWax order) rather than only its id.
            List<Map> lookedUp = []
            ((List<Map>) (args.lookups ?: [])).each { Map l ->
                Map found = answers.get(l.name)
                if (found && sides.get(l.subject) != null) {
                    lookedUp.addAll(ConclusionLookupSupport.answersFor((Map) sides.get(l.subject), l, found))
                    sides.put(l.subject, ConclusionLookupSupport.attach((Map) sides.get(l.subject), l, found))
                }
            }
            String key = row.get("primaryId")?.toString()
            Map conclusion = (Map) ((Map) (brain?.byKey ?: [:])).get(key) ?:
                    (engine ? engine.conclude([f + [rowKey: key]], asOf, known.get(key) ?: [])[0] :
                            ConclusionTreeSupport.result(ConclusionTreeSupport.newFact((String) f.bucket, sides, asOf)))
            return [f: f, sides: sides, lookedUp: lookedUp, conclusion: conclusion]
        }
        // DAR-OPS-034 (A6, ruling 4): a borrowed repeat is never hidden, so it keeps its partner row shown too.
        Closure<Boolean> hidesRepeat = { Map c -> hiddenCodes.contains(c?.code?.toString()) && !c?.borrowedFrom }
        Map<String, Map<String, String>> hiddenRepeats = hiddenCodes ?
                hiddenRepeatedKeys(diffFile, finding, concludeRow, hidesRepeat) : [:]
        Set<String> repeatsShownBySide = new HashSet<>()
        // DAR-BE-427 (Aditi 2026-12-09: "Expected is not shown as a finding, it should not be affecting the numbers"): an
        // expected row stays in the result, marked counted false, and counts in nothing, as a hidden row counts in nothing.
        // Aditi 12:59: "unexplained rows keep counting": an Unexplained row its run marks expected (DAR-BE-198 b) still
        // counts; only a row a cause concludes expected stops counting.
        Closure<Boolean> isExpected = { Map c ->
            String code = c?.code?.toString()
            return expectedCodes.contains(code) || ((List<Map>) (c?.path ?: [])).any { it?.expected == true }
        }
        // D7 for expected repeats: a key whose every repeat is hidden or expected stops counting its partner row too (the
        // partner keeps its own cause, so the audit reads it as before).
        Map<String, Map<String, String>> quietRepeats = (expectedCodes || brain != null) ?
                hiddenRepeatedKeys(diffFile, finding, concludeRow, { Map c -> hidesRepeat(c) || isExpected(c) }) : [:]
        Map<String, Integer> expectedByBucket = new LinkedHashMap<>()
        Map<String, Integer> expectedByRule = new LinkedHashMap<>()
        Closure<String> ruleKeyOf = { Map f, Map row ->
            f.bucket == "RULE" ? (row.get("ruleId")?.toString()?.trim() ? "R:${row.get('ruleId').toString().trim()}".toString() :
                    row.get("field")?.toString()?.trim() ? "F:${row.get('field').toString().trim()}".toString() : null) : null
        }

        // DAR-BE-404: the rows the pass kept, per counts bucket, for the run's conservation check
        Map<String, Long> shownByBucket = DiffDocumentStreamSupport.rewriteDocument(diffFile, TMP_SUFFIX, { Map row ->
            Map one = concludeRow(row)
            Map f = (Map) one.f
            Map sides = (Map) one.sides
            List<Map> lookedUp = (List<Map>) one.lookedUp
            Map conclusion = (Map) one.conclusion
            String code = conclusion.code?.toString()
            // Aditi D7: a partner row goes with the repeats it pairs with, counted under the code that hid them.
            // DAR-OPS-034 (A6, ruling 4): a borrowed row is never hidden.
            String hiddenAs = conclusion.borrowedFrom ? null :
                    hiddenCodes.contains(code) ? code : pairedHiddenBy((String) f.bucket, row.get("primaryId")?.toString(), hiddenRepeats)
            if (hiddenAs) {
                hidden.put(hiddenAs, (hidden.get(hiddenAs) ?: 0) + 1)
                hiddenByBucket.put((String) f.bucket, (hiddenByBucket.get((String) f.bucket) ?: 0) + 1)
                String ruleKey = ruleKeyOf(f, row)
                if (ruleKey) hiddenByRule.put(ruleKey, (hiddenByRule.get(ruleKey) ?: 0) + 1)
                return null
            }
            if (!counts.containsKey(code)) {
                counts.put(code, 0)
                labels.put(code, conclusion.label?.toString() ?: code)
            }
            counts.put(code, counts.get(code) + 1)
            if (conclusion.borrowedFrom) {
                borrowCounts.put(code, (borrowCounts.get(code) ?: 0) + 1)
                // keyed as the audit write keys a finding (AuditAutomationSupport.rowOf: primaryId, else id)
                String borrowedKey = (row.get("primaryId") ?: row.get("id"))?.toString()
                if (borrowedKey) borrowedKeys.add(borrowedKey)
                if (borrows.size() < MAX_BORROW_TRAIL) {
                    borrows.add([rowKey: row.get("primaryId")?.toString(), code: code, findingId: conclusion.borrowedFrom.toString()])
                }
            }

            List systems = []
            sideSpecs.each { String side, Map spec ->
                if (spec == null) return
                systems.add(evidenceFor(side, evidenceSide(side, sides, index, otherSideKeyFields), (Map) (spec.evidence ?: [:]),
                        side == "FILE_1" ? file1Label : file2Label))
            }
            // DAR-BE-196: expected by its rule's outcome, or by the brain cause's own flag. DAR-BE-198 (b): or Unexplained, when
            // the run says its Unexplained is expected; the marker is what lets an audit not count it.
            boolean byRun = unexplainedExpected && code == ConclusionTreeSupport.UNEXPLAINED
            boolean expected = byRun || expectedCodes.contains(code) || ((List<Map>) (conclusion.path ?: [])).any { it?.expected == true }
            // DAR-BE-427: an expected row, or the partner of a key whose every repeat is hidden or expected, counts in nothing
            boolean uncounted = isExpected(conclusion) || pairedHiddenBy((String) f.bucket, row.get("primaryId")?.toString(), quietRepeats) != null
            if (uncounted) {
                expectedByBucket.put((String) f.bucket, (expectedByBucket.get((String) f.bucket) ?: 0) + 1)
                String ruleKey = ruleKeyOf(f, row)
                if (ruleKey) expectedByRule.put(ruleKey, (expectedByRule.get(ruleKey) ?: 0) + 1)
            } else if ((String) f.bucket in ["DUPLICATE_IN_FILE_1", "DUPLICATE_IN_FILE_2"]) {
                repeatsShownBySide.add(((String) f.bucket).substring("DUPLICATE_IN_".length()))
            }
            Map concluded = [code    : code,
                             label   : conclusion.label,
                             expected: expected,
                             systems : systems,
                             checks  : conclusion.checks,
                             question: conclusion.question,
                             path    : conclusion.path]
            if (byRun) concluded.unexplainedExpected = true
            if (uncounted) concluded.counted = false
            if (expected && carryCodes.contains(code)) {
                String heldKey = ConclusionKeySupport.firstField(row.get("primaryId")?.toString())
                if (heldKey) held.putIfAbsent(heldKey, code)
            }
            if (expected && !byRun && ownerByCode.get(code)) concluded.owner = ownerByCode.get(code)
            return row + otherSideIds(slurper, row, sides) + firstKeyRecords(row, index) + (lookedUp ? [lookedUp: lookedUp] : [:]) +
                    withBrainItems(slurper, row, (List) ((Map) (brain?.orderItemsByKey ?: [:])).get(row.get("primaryId")?.toString())) +
                    [conclusion: concluded]
        }, { Map summary ->
            Map shownSummary = new LinkedHashMap(summary)
            applyHidden(shownSummary, sumBuckets(hiddenByBucket, expectedByBucket), "totalDifferences")
            return shownSummary + [conclusions: [enabled: true,
                                            counts : shownCounts(counts, hiddenCodes).collect { String code, Integer count ->
                                                [code: code, label: labels.get(code), count: count]
                                            }] + (hidden ? [hidden: hidden.collect { String code, Integer count ->
                                                [code: code, label: labels.get(code), count: count]
                                            }] : [:])]
        }, { List warnings ->
            // OC71 + S99-015: the document's own warnings say what the run counts say (applyHidden): once every repeat of a
            // side is hidden, that side's repeated-key warning goes; a side with a repeat still shown keeps its warning.
            // DAR-BE-427: an expected repeat takes its side's warning as a hidden one does
            return withoutRepeatedKeyWarning(warnings, repeatSidesCleared(sumBuckets(hiddenByBucket, expectedByBucket), repeatsShownBySide))
        })
        Map<String, Integer> uncountedByBucket = sumBuckets(hiddenByBucket, expectedByBucket)
        return [ran: true, counts: shownCounts(counts, hiddenCodes), unknownSides: unknownSides,
                hidden: hidden, hiddenByBucket: hiddenByBucket, hiddenByRule: hiddenByRule ?: null, shownByBucket: shownByBucket,
                expectedByBucket: expectedByBucket, expectedByRule: expectedByRule ?: null,
                uncountedByBucket: uncountedByBucket, uncountedByRule: sumBuckets(hiddenByRule, expectedByRule) ?: null,
                repeatSidesCleared: repeatSidesCleared(uncountedByBucket, repeatsShownBySide),
                held: held.collect { String k, String c -> [key: k, code: c] }] +
                (borrowCounts ? [borrows: borrows, borrowCounts: borrowCounts, borrowedKeys: borrowedKeys,
                                 borrowsOmitted: ((borrowCounts.values().sum(0) ?: 0) as int) - borrows.size()] : [:]) +
                (brain ? [brain: [asked: brain.asked, reused: brain.reused, dropped: brain.dropped, answeredFromFacts: brain.answeredFromFacts,
                                 questions: brain.questions, warnings: brain.warnings]] : [:])
    }

    /**
     * Aditi D7 / D7' (2026-11-28, "EVERY repeat hidden"): per repeating side (DUPLICATE_IN_FILE_1 / _2), the keys whose
     * every repeat a HIDE rule hid, each with the first code that hid one. A key with a repeat still shown is not listed,
     * so its partner row stays with it. A read-only pass over the repeated-key rows alone, before the rewrite, because a
     * partner row may come before its repeats in the document.
     */
    private static Map<String, Map<String, String>> hiddenRepeatedKeys(File diffFile, Closure<Map> finding, Closure<Map> concludeRow,
                                                                      Closure<Boolean> quiet) {
        Map<String, Map<String, String>> hidingCode = [:]
        Map<String, Set<String>> shown = [:]
        readRows(diffFile) { Map row ->
            String bucket = (String) finding(row).bucket
            String key = row.get("primaryId")?.toString()
            if (!key || !(bucket in ["DUPLICATE_IN_FILE_1", "DUPLICATE_IN_FILE_2"])) return
            Map conclusion = (Map) concludeRow(row).conclusion
            String code = conclusion.code?.toString()
            if (quiet(conclusion)) hidingCode.computeIfAbsent(bucket) { [:] }.putIfAbsent(key, code)
            else shown.computeIfAbsent(bucket) { new HashSet<String>() }.add(key)
        }
        return hidingCode.collectEntries { String bucket, Map<String, String> byKey ->
            Set<String> stillShown = shown.get(bucket) ?: ([] as Set<String>)
            [(bucket): byKey.findAll { String key, String code -> !stillShown.contains(key) }]
        } as Map<String, Map<String, String>>
    }

    /**
     * Aditi D7: a DUPLICATE_IN_FILE_y_PAIRED row is the other side's partner of a key repeated on side x (x != y). When a
     * HIDE rule hid every one of that key's repeats (D7'), the partner goes too: the code that hid them; null otherwise.
     */
    static String pairedHiddenBy(String bucket, String key, Map<String, Map<String, String>> hiddenRepeats) {
        if (!key || !hiddenRepeats) return null
        def paired = (bucket =~ /^DUPLICATE_IN_FILE_([12])_PAIRED$/)
        if (!paired.matches()) return null
        String repeatingSide = paired.group(1) == "1" ? "DUPLICATE_IN_FILE_2" : "DUPLICATE_IN_FILE_1"
        return hiddenRepeats.get(repeatingSide)?.get(key)
    }

    /**
     * DAR-OPS-029 S99-018: every read-only pass reads the whole document or refuses. A cut-off or unparseable result file
     * holds fewer rows than the run found, and fewer rows must never read as fewer findings (the rewrite already refuses, OC56).
     */
    private static void readRows(File diffFile, Closure visit) {
        DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachRow(diffFile, visit)
        if (!scan.complete) throw new IllegalStateException("Not concluded: ${scan.problem()}".toString())
    }

    /**
     * The per-code counts a pass reports: every code but a HIDE one, which shows only when rows of it were shown (borrowed rows,
     * never hidden: DAR-OPS-034 review item 1), so the counts add up to the rows listed. A hidden row is never counted.
     */
    private static Map<String, Integer> shownCounts(Map<String, Integer> counts, Set<String> hiddenCodes) {
        return counts.findAll { !hiddenCodes.contains(it.key) || it.value > 0 }
    }

    /** S99-015: the sides (FILE_1 / FILE_2) with a repeated-key row hidden and none shown. */
    private static List<String> repeatSidesCleared(Map<String, Integer> hiddenByBucket, Set<String> shownSides) {
        return ["FILE_1", "FILE_2"].findAll { String side ->
            (hiddenByBucket.get("DUPLICATE_IN_".concat(side)) ?: 0) > 0 && !shownSides.contains(side)
        }
    }

    /** DAR-BE-151: what BrainFactAdapter reads of a finding, and nothing else. */
    private static Map slimFinding(Map f, String key) {
        Map sides = (Map) (f.sides ?: [:])
        Map file1 = (Map) (sides.FILE_1 ?: [:])
        Map file2 = (Map) (sides.FILE_2 ?: [:])
        return [key: key, bucket: f.bucket, sides: [FILE_1: [record: file1.record], FILE_2: [firstFieldPresence: file2.firstFieldPresence]]]
    }

    /**
     * DAR-BE-118. Concludes every finding once without the lookups, then asks each lookup source, in batches of
     * LOOKUP_BATCH, for only the ids named by findings that reached a rule reading it: name -> (id -> record).
     */
    private static Map<String, Map<String, Map>> lookUp(ConclusionTreeEngine engine, List<Map> rules, Map args, File diffFile,
                                                        Closure<Map> finding, long asOf) {
        List<Map> lookups = (List<Map>) (args.lookups ?: [])
        Closure fetch = (Closure) args.fetchLookup
        if (!lookups || fetch == null) return [:]
        Map plan = ConclusionLookupSupport.plan(ConclusionRuleLogicGenerator.assignNodes(rules), lookups)
        Map<String, Set<String>> wanted = lookups.collectEntries { [(it.name): new LinkedHashSet<String>()] }
        readRows(diffFile) { Map row ->
            Map f = finding(row)
            String reached = engine.conclude([f], asOf)[0].nodeId
            lookups.each { Map l ->
                if (ConclusionLookupSupport.reaches(plan, (String) l.name, reached, (String) f.bucket, (Map) f.sides, asOf)) {
                    wanted.get(l.name).addAll(ConclusionLookupSupport.idsOf((Map) ((Map) f.sides).get(l.subject), l))
                }
            }
        }
        return lookups.collectEntries { Map l ->
            Map<String, Map> found = [:]
            wanted.get(l.name).toList().collate(LOOKUP_BATCH).each { List<String> ids -> found.putAll((Map) fetch.call(l, ids) ?: [:]) }
            [(l.name): found]
        }
    }

    /**
     * Aditi 2026-10-23 on R1 F-100781 ("the data is not aligned"): the ids of a record the row's other side holds (kept
     * under its key, or screened out by a filter) ride on the row as ids.file1 / ids.file2, so the finding names that
     * record, e.g. the NetSuite order of a line not billed, rather than only the side that reported it. DAR-UI-080: and the
     * whole record as sideRecords.file1 / sideRecords.file2, so the audit finding carries everything that read gave.
     */
    private static Map otherSideIds(JsonSlurper slurper, Map row, Map sides) {
        Map ids = row.ids instanceof Map ? new LinkedHashMap((Map) row.ids) : parseData(slurper, row.ids)
        Map sideRecords = [:]
        boolean added = false
        sides.each { String side, Map state ->
            String key = side == "FILE_1" ? "file1" : "file2"
            Map record = (Map) state?.record
            if (ids.containsKey(key) || record == null || !(state.presence in ["KEPT", "EXCLUDED"])) return
            Map picked = [tranId: record.tranId, internalId: record.internalId].findAll { k, v -> v != null }
            if (picked && record != parseData(slurper, row.data)) { ids.put(key, picked); sideRecords.put(key, record); added = true }
        }
        return added ? [ids: ids, sideRecords: sideRecords] : [:]
    }

    /** DAR-OPS-034: the sides a two-sided row's records are on: one for a missing or repeated key, both for a field difference. */
    static List<String> sidesPresent(String bucket) {
        if (bucket == "MISSING_FROM_FILE_1" || bucket?.startsWith("DUPLICATE_IN_FILE_2")) return ["FILE_2"]
        if (bucket == "MISSING_FROM_FILE_2" || bucket?.startsWith("DUPLICATE_IN_FILE_1")) return ["FILE_1"]
        return ["FILE_1", "FILE_2"]
    }

    /**
     * The bucket a two-sided run's diff row concludes in (a single-sided run's rows are all FINDING). DAR-BE-353: audit
     * settings map a statement link's diffTypes through it, so a statement lists only the causes its rows can reach.
     */
    static String bucketOf(Map row, String file1Label, String file2Label) {
        // DAR-BE-063: duplicate-key rows are their own bucket, named for the side that repeats the key.
        String type = DiffDetailClassifier.resolveDiffType(row)?.toUpperCase()
        if (type?.startsWith("DUPLICATE_IN_FILE_")) return type
        String bucket = DiffDetailClassifier.resolveDiffBucket(row, file1Label, file2Label)
        if (bucket == "file-1") return "MISSING_FROM_FILE_1"
        if (bucket == "file-2") return "MISSING_FROM_FILE_2"
        return "RULE"
    }

    /**
     * DAR-BE-464 (b) (Aditi 2026-12-11: no new read). An R7 row's record is the order header; the items the brain read for
     * it (BrainConclude orderItemsByKey) join it as orderItems, so the finding lists every line. A record with its own is kept.
     */
    private static Map withBrainItems(JsonSlurper slurper, Map row, List items) {
        if (!items) return [:]
        Map data = parseData(slurper, row.get("data"))
        return data.containsKey("orderItems") ? [:] : [data: JsonOutput.toJson(data + [orderItems: items])]
    }

    private static Map parseData(JsonSlurper slurper, Object data) {
        if (data instanceof Map) return (Map) data
        if (data == null) return [:]
        try {
            Object parsed = slurper.parseText(data.toString())
            return parsed instanceof Map ? (Map) parsed : [:]
        } catch (Exception ignored) {
            return [:]
        }
    }

    /** KEPT and EXCLUDED records of one side, by full key and by first key field, for needed keys only. */
    private static Map indexSide(Map spec, Set<String> neededKeys, Set<String> neededFirstFields) {
        File extractFile = (File) spec.extractFile
        List<String> keyFields = (List<String>) (spec.keyFields ?: [])
        String normalizer = (String) spec.idNormalizer
        Map keptFull = [:], keptFirst = [:], excludedFull = [:], excludedFirst = [:]
        // DAR-UI-099: on a side keyed by more than one field, every record of a needed first field, kept or excluded.
        Map<String, List<Map>> byFirst = keyFields.size() > 1 ? [:] : null
        Map<String, Integer> byFirstOmitted = byFirst != null ? [:] : null
        boolean readable = extractFile?.exists() && spec.keyReliable != false
        // DAR-BE-318: where a Spark Keep ran, its summary decides what was set aside and extract metadata is ignored for it;
        // with no .keep.json the metadata counts are read as before. DAR-BE-418: a summary for another extract is none.
        Map keep = readable ? KeepArtifacts.forExtract(extractFile) : null
        // A summary that reports set-aside records with no rows file lost its rows. Kept can then not be told from set aside,
        // so no record is claimed kept, excluded or absent (DAR-OPS-029 S03a: before, every record read KEPT).
        boolean rowsLost = keep != null && ((keep.get("setAsideCount") ?: 0) as long) > 0 && !KeepArtifacts.rowsFile(extractFile).isFile()
        if (readable && !rowsLost) {
            Closure kept = { Map record ->
                add(keptFull, keptFirst, record, keyFields, normalizer, neededKeys, neededFirstFields)
                addFirstKeyRecord(byFirst, byFirstOmitted, "KEPT", record, keyFields, normalizer, neededFirstFields)
            }
            Closure excluded = { Map record ->
                add(excludedFull, excludedFirst, record, keyFields, normalizer, neededKeys, neededFirstFields)
                addFirstKeyRecord(byFirst, byFirstOmitted, "EXCLUDED", record, keyFields, normalizer, neededFirstFields)
            }
            // DAR-BE-318 (3b2b-11): under Keep the extract holds every record; set-aside ones are not kept.
            Map head = KeepArtifacts.forEachKeptRecord(extractFile, kept)
            Map sidecar
            if (keep != null) {
                // The rows file names every set-aside record, a built-in rule's too (the summary lists tenant rules only), so
                // they read EXCLUDED from it (DAR-OPS-029 S03a: with no side file a built-in's record read "Not found"). A side
                // file, where one was written, holds the same records: only whether it is present and whole is read.
                // Each carries the rule that set it aside, "sequenceNum:label" from the summary's rules, as the side file
                // tags it (OC67 follow-up: read from the rows file it arrived untagged).
                Map<String, Map> ruleById = ((List) (keep.get("rules") ?: [])).findAll { it instanceof Map }
                        .collectEntries { Map r -> [(r.get("id")?.toString()): r] }
                KeepArtifacts.forEachSetAsideRecord(extractFile) { Map record, String ruleId ->
                    Map rule = ruleById.get(ruleId)
                    excluded(record + [_excludedBy: rule != null ? ExcludedRecordsSidecar.excludedBy(rule.get("sequenceNum"), rule.get("label")) : ruleId])
                }
                sidecar = ExcludedRecordsSidecar.forEachRecord(extractFile) { Map record -> }
            } else {
                sidecar = ExcludedRecordsSidecar.forEachRecord(extractFile, excluded)
            }
            List exclusions = keep != null ? ((keep.get("configuredExclusions") as List) ?: [])
                    : configuredExclusions((Map) (head.metadata instanceof Map ? head.metadata : [:]))
            // Extractors write no sidecar when nothing was excluded, so a missing one is only unknown
            // when the side's own metadata does not prove that every rule dropped nothing.
            // DAR-BE-444 (b): under a Keep that wrote the side file, only the extractor's part (its mark) holds records the
            // extract lacks; Spark's part repeats the rows file, which names every set-aside record. Spark's part filling the
            // file past its cap (gorjana R1, a full month) leaves presence known.
            Object extractorPart = keep?.get(darpan.reconciliation.source.KeepStepSupport.EXTRACTOR_SIDE_FILE)
            boolean truncated = extractorPart instanceof Map ? ((Map) extractorPart).get("truncated") == true : sidecar.truncated == true
            boolean unknown = exclusions && (sidecar.present ? truncated : !excludedNothing(exclusions))
            return [keptFull: keptFull, keptFirst: keptFirst, excludedFull: excludedFull,
                    excludedFirst: excludedFirst, unknownWhenAbsent: unknown, byFirst: byFirst, byFirstOmitted: byFirstOmitted]
        }
        // No extract, a key this pass cannot rebuild, or a Keep whose rows were lost: nothing can be claimed.
        return [keptFull: keptFull, keptFirst: keptFirst, excludedFull: excludedFull,
                excludedFirst: excludedFirst, unknownWhenAbsent: true]
    }

    private static List configuredExclusions(Map metadata) {
        Object direct = metadata.get("configuredExclusions")
        if (direct instanceof List && !((List) direct).isEmpty()) return (List) direct
        Object nested = (metadata.get("filters") instanceof Map) ? ((Map) metadata.get("filters")).get("configuredExclusions") : null
        return nested instanceof List ? (List) nested : []
    }

    /** True only when every rule REPORTS zero excluded and zero field-absent drops; a missing count proves nothing. */
    private static boolean excludedNothing(List exclusions) {
        return exclusions.every { Object rule ->
            rule instanceof Map && isZero(((Map) rule).get("excludedCount")) &&
                    (((Map) rule).get("fieldAbsentCount") == null || isZero(((Map) rule).get("fieldAbsentCount")))
        }
    }

    private static boolean isZero(Object value) {
        if (value == null) return false
        try {
            return new BigDecimal(value.toString().trim()) == BigDecimal.ZERO
        } catch (NumberFormatException ignored) {
            return false
        }
    }

    /**
     * DAR-UI-099: one streamed record under its first key field, with its own key and whether the run kept or excluded it.
     * A record whose key cannot be built (a NetSuite payment line with no HotWax line id) still belongs to its order: its
     * key is the first field alone.
     */
    private static void addFirstKeyRecord(Map<String, List<Map>> byFirst, Map<String, Integer> omitted, String presence, Map record,
                                          List<String> keyFields, String normalizer, Set<String> neededFirstFields) {
        if (byFirst == null) return
        String key = ConclusionKeySupport.compareKey(record, keyFields, normalizer)
        String firstField = key != null ? ConclusionKeySupport.firstField(key) :
                ConclusionKeySupport.compareKey(record, [keyFields[0]], normalizer)
        if (firstField == null || !neededFirstFields.contains(firstField)) return
        List<Map> under = byFirst.computeIfAbsent(firstField) { [] }
        if (under.size() < MAX_FIRST_KEY_RECORDS) under.add([key: key, presence: presence, record: record])
        else omitted.put(firstField, (omitted.get(firstField) ?: 0) + 1)
    }

    /**
     * DAR-UI-099: every record of the row's first key field on each side that collects them, as firstKeyRecords, and per side
     * how many past the cap were left off, as firstKeyRecordsOmitted (absent when none were).
     */
    private static Map firstKeyRecords(Map row, Map<String, Map> index) {
        String key = row.get("primaryId")?.toString()
        if (!key) return [:]
        String firstField = ConclusionKeySupport.firstField(key)
        Map out = [:], omitted = [:]
        index.each { String side, Map sideIndex ->
            String name = side == "FILE_1" ? "file1" : "file2"
            List found = (List) ((Map) sideIndex?.get("byFirst"))?.get(firstField)
            if (found) out.put(name, found)
            Integer left = (Integer) ((Map) sideIndex?.get("byFirstOmitted"))?.get(firstField)
            if (left) omitted.put(name, left)
        }
        return (out ? [firstKeyRecords: out] : [:]) + (omitted ? [firstKeyRecordsOmitted: omitted] : [:])
    }

    /** One streamed record: kept only when a finding needs its key (or its first key field). */
    private static void add(Map full, Map first, Map record, List<String> keyFields, String normalizer,
                            Set<String> neededKeys, Set<String> neededFirstFields) {
        String key = ConclusionKeySupport.compareKey(record, keyFields, normalizer)
        if (key == null) return
        if (neededKeys.contains(key)) {
            List underKey = (List) full.computeIfAbsent(key) { [] }
            if (underKey.size() < MAX_RECORDS_PER_KEY) underKey.add(record)
        }
        String firstField = ConclusionKeySupport.firstField(key)
        if (neededFirstFields.contains(firstField) && !first.containsKey(firstField)) first.put(firstField, record)
    }

    private static Map lookup(Map sideIndex, String key) {
        if (sideIndex == null || key == null) return [presence: "UNKNOWN", firstFieldPresence: "UNKNOWN"]
        String firstField = ConclusionKeySupport.firstField(key)
        String absent = sideIndex.unknownWhenAbsent ? "UNKNOWN" : "ABSENT"
        Map result = [:]
        if (((Map) sideIndex.keptFull).containsKey(key)) result.putAll([presence: "KEPT", record: ((List) ((Map) sideIndex.keptFull).get(key))[0]])
        else if (((Map) sideIndex.excludedFull).containsKey(key)) result.putAll([presence: "EXCLUDED", record: ((List) ((Map) sideIndex.excludedFull).get(key))[0]])
        else result.putAll([presence: absent, record: null])
        if (((Map) sideIndex.keptFirst).containsKey(firstField)) result.putAll([firstFieldPresence: "KEPT", firstFieldRecord: ((Map) sideIndex.keptFirst).get(firstField)])
        else if (((Map) sideIndex.excludedFirst).containsKey(firstField)) result.putAll([firstFieldPresence: "EXCLUDED", firstFieldRecord: ((Map) sideIndex.excludedFirst).get(firstField)])
        else result.putAll([firstFieldPresence: absent, firstFieldRecord: null])
        return result
    }

    /** A side absent under the row's key, looked up again by the key the other side's record names (otherSideKeyField). */
    private static Map evidenceSide(String side, Map sides, Map<String, Map> index, Map<String, String> otherSideKeyFields) {
        Map state = (Map) sides.get(side)
        String field = otherSideKeyFields.get(side == "FILE_1" ? "FILE_2" : "FILE_1")
        if (state?.get("presence") != "ABSENT" || !field) return state
        Object otherKey = ((Map) ((Map) sides.get(side == "FILE_1" ? "FILE_2" : "FILE_1"))?.get("record"))?.get(field)
        if (otherKey == null) return state
        Map found = lookup(index.get(side), otherKey.toString())
        return found.presence in ["KEPT", "EXCLUDED"] ? found : state
    }

    private static Map evidenceFor(String side, Map sideState, Map evidence, String label) {
        Map record = (Map) sideState?.get("record")
        String presence = sideState?.get("presence")?.toString() ?: "UNKNOWN"
        String stateField = evidence.get("state")?.toString()
        String rawState = (record != null && stateField) ? record.get(stateField)?.toString() : null
        Map stateLabels = (Map) (evidence.get("stateLabels") ?: [:])
        List facts = record == null ? [] : ((List) (evidence.get("facts") ?: [])).collect { Object field ->
            record.get(field?.toString())?.toString()
        }.findAll { it }
        return [side    : side,
                system  : evidence.get("system")?.toString() ?: label,
                presence: presence,
                state   : rawState == null ? null : (stateLabels.get(rawState)?.toString() ?: rawState),
                facts   : facts]
    }
}
