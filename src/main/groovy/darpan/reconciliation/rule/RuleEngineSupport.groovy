package reconciliation.rule

import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantScopedFinder
import org.kie.api.KieBase
import org.kie.api.runtime.KieSession
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.sanitizeDisplayName
import static reconciliation.rule.RuleConditionParser.parseCondition

class RuleEngineSupport {
    private static final int MAX_ID_LENGTH = 60
    private static final Logger logger = LoggerFactory.getLogger(RuleEngineSupport.class)
    private static final Set<String> JAVA_KEYWORDS = [
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while"
    ] as Set<String>

    // Self-review pen-test: a tenant rule consequence can call update()/modify()/insert() to re-activate
    // itself and loop fireAllRules() forever, pinning a CPU core in the shared JVM. RuleLogicValidator
    // rejects those keywords at save#Rule, but cap the agenda here as a hard backstop. A legitimate batch
    // fires at most (facts * activeRules) times, far below this; once the cap is hit fireAllRules returns.
    static final int MAX_RULE_FIRES =
            (System.getProperty("darpan.reconciliation.rule.maxRuleFires") ?: "2000000").isInteger() ?
                    (System.getProperty("darpan.reconciliation.rule.maxRuleFires") ?: "2000000").toInteger() : 2_000_000

    // MACH P2 (bound the residual rule-evaluation DoS): MAX_RULE_FIRES caps agenda re-activation
    // loops but not wall-clock — many individually-slow firings can pin a shared-JVM core within a
    // legitimate fire count. A watchdog calls session.halt() after this budget; fireAllRules then
    // returns early and the run FAILS LOUDLY (partial results discarded). Honest scope: halt()
    // interrupts between evaluations — one pathological MVEL evaluation is not interruptible
    // in-process (that tail is the out-of-process sandbox, still deferred). With the DAR-289
    // compile gate rejecting raw tenant DRL by default, this covers the practical residual.
    static final long MAX_RULE_EVAL_MILLIS =
            (System.getProperty("darpan.reconciliation.rule.maxEvalMillis") ?: "60000").isLong() ?
                    (System.getProperty("darpan.reconciliation.rule.maxEvalMillis") ?: "60000").toLong() : 60_000L

    // DAR-BE-414a (S02 F20): the one halt timer for every Drools fire (rule sets, derive, conclusion tree, brain). Made on
    // first use and shut down by RuleEvalWatchdogToolFactory.destroy() when Moqui stops, so an ECF re-init (tests, reload)
    // leaves no thread or classloader behind. Not ecfi.scheduledExecutor: that pool keeps a cancelled task queued for its
    // whole delay, and a queued halt task keeps its session reachable (DAR-BE-063 I4, below). Guarded by the class lock.
    private static ScheduledThreadPoolExecutor evalWatchdog = null

    private static ScheduledThreadPoolExecutor makeWatchdog() {
        ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1, { Runnable r ->
            Thread t = new Thread(r, "darpan-rule-eval-watchdog")
            t.daemon = true
            return t
        } as java.util.concurrent.ThreadFactory)
        // DAR-BE-063 review I4: a cancelled watchdog leaves the queue at once. Without this a cancelled
        // task sits there for its full budget (60s), and its closure keeps the KieSession reachable —
        // one per fire, so a run concluding row by row held every disposed session for a minute.
        watchdog.setRemoveOnCancelPolicy(true)
        return watchdog
    }

    private static synchronized java.util.concurrent.ScheduledFuture<?> scheduleHalt(Runnable halt, long budgetMillis) {
        if (evalWatchdog == null || evalWatchdog.isShutdown()) evalWatchdog = makeWatchdog()
        return evalWatchdog.schedule(halt, budgetMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /**
     * Stops the halt timer when Moqui stops (RuleEvalWatchdogToolFactory). A fire under way stays bounded: its queued
     * halt still runs (the executor's default), and the thread ends once the queue empties. The next fire makes a new timer.
     */
    static synchronized void shutdownWatchdog() {
        evalWatchdog?.shutdown()
        evalWatchdog = null
    }

    /** Watchdog tasks still queued — cancelled ones included. Test seam for the retention fix. */
    static synchronized int pendingWatchdogTasks() {
        return evalWatchdog?.getQueue()?.size() ?: 0
    }

    /**
     * fireAllRules with a wall-clock budget and the fire cap. Returns [fired, halted, capped, elapsedMillis]; when
     * {@code halted} is true the evaluation was cut off mid-run (watchdog, or {@code capped}: the fire cap) and results are incomplete —
     * callers must surface an error, never partial output.
     * Also the conclusion engine's budget (DAR-BE-063): one watchdog for every Drools session.
     */
    static Map<String, Object> fireAllRulesBounded(KieSession session, String ruleSetId,
            long budgetMillis = MAX_RULE_EVAL_MILLIS) {
        java.util.concurrent.atomic.AtomicBoolean halted = new java.util.concurrent.atomic.AtomicBoolean(false)
        java.util.concurrent.ScheduledFuture<?> watchdog = scheduleHalt({
            halted.set(true)
            try {
                session.halt()
                logger.error("Rule evaluation for ruleSet={} exceeded {}ms — session halted", ruleSetId, budgetMillis)
            } catch (Throwable t) {
                logger.warn("Failed to halt over-budget rule session for ruleSet={}: {}", ruleSetId, t.message)
            }
        } as Runnable, budgetMillis)
        long started = System.currentTimeMillis()
        try {
            int fired = session.fireAllRules(MAX_RULE_FIRES)
            // DAR-OPS-029 S99-011: fireAllRules stops at the cap with activations possibly unfired, so a capped session is
            // incomplete like a halted one (it used to return quietly and its partial facts read as a clean evaluation).
            boolean capped = fired >= MAX_RULE_FIRES
            if (capped) logger.error("Rule evaluation for ruleSet={} reached the {}-fire cap; results are incomplete", ruleSetId, MAX_RULE_FIRES)
            return [fired: fired, halted: halted.get() || capped, capped: capped, elapsedMillis: System.currentTimeMillis() - started]
        } finally {
            watchdog.cancel(false)
        }
    }

    /** Why a bounded fire is incomplete, or null when it ran to the end. */
    static String incompleteReason(Map<String, Object> fired) {
        if (fired?.capped) return "reached the ${MAX_RULE_FIRES}-fire cap, so some rows may not have run".toString()
        if (fired?.halted) return "exceeded ${MAX_RULE_EVAL_MILLIS}ms and was halted".toString()
        return null
    }

    // MACH P0 #5 — the compile path fails CLOSED on tenant-authored rule logic (see compileGateViolation). Set for an
    // environment only to compile hand-written DRL; the validator still applies.
    static final String ALLOW_RAW_DRL_PROP = "darpan.rules.allowRawDrl"

    /** DAR-OPS-026: every compiled rule set becomes a miss and the halt timer stops (the next fire makes one); never throws. */
    static void resetForTests() {
        RuleSetKieBases.resetForTests()
        shutdownWatchdog()
    }

    private static boolean rawDrlAllowed() {
        return "true".equalsIgnoreCase(System.getProperty(ALLOW_RAW_DRL_PROP, "false"))
    }

    static String sanitizeIdToken(String raw, String fallbackPrefix) {
        String fallback = normalize(fallbackPrefix)?.toUpperCase(Locale.ROOT)?.replaceAll(/[^A-Z0-9_]/, "_") ?: "ID"
        String cleaned = normalize(raw)?.toUpperCase(Locale.ROOT)?.replaceAll(/[^A-Z0-9_]/, "_")
        cleaned = cleaned?.replaceAll(/_+/, "_")?.replaceAll(/^_+|_+$/, "")
        if (!cleaned) cleaned = fallback
        if (!(cleaned[0] ==~ /[A-Z]/)) cleaned = "${fallback}_${cleaned}"
        if (cleaned.length() > MAX_ID_LENGTH) cleaned = cleaned.substring(0, MAX_ID_LENGTH)
        return cleaned
    }

    /**
     * Forgets a rule set's compiled KieBase (no ruleSetId: every rule set's), now and at transaction end. The EECAs in
     * entity/RuleSetKieBase.eecas.xml already do this on every Rule and RuleSet write; services call it too.
     */
    static boolean invalidateRuleSetCache(def ec, String ruleSetId) {
        String normalizedRuleSetId = normalize(ruleSetId)
        if (!normalizedRuleSetId) logger.warn("invalidateRuleSetCache called with no ruleSetId — forgetting every compiled rule set, across all tenants")
        RuleSetKieBases.forgetNowAndAtTransactionEnd(ec, normalizedRuleSetId)
        return true
    }

    static Map<String, Object> compileRuleSet(def ec, String ruleSetId, boolean useCache, boolean forceRebuild) {
        logger.info("Compiling ruleSet={} useCache={} forceRebuild={}", ruleSetId, useCache, forceRebuild)
        try {
            Map compiled = compiledRuleSet(ec, ruleSetId, useCache, forceRebuild)
            List warnings = (compiled.warnings ?: []) as List
            return [
                    ruleCount   : compiled.ruleCount,
                    drlText     : compiled.drlText,
                    warnings    : warnings,
                    error       : null
            ]
        } catch (Exception e) {
            logger.error("Failed compiling ruleSet={}", ruleSetId, e)
            return [error: e.message]
        }
    }

    static Map<String, Object> executeRuleSetFacts(def ec, String ruleSetId, List rows, boolean returnAllFacts) {
        try {
            Map<String, Object> run = fireRuleSet(ec, ruleSetId, rows)
            if (run.error) return [error: run.error]
            Map compiled = (Map) run.compiled
            List<Map> facts = (List<Map>) run.facts
            int fired = run.fired as int
            List matchedResults = (List) run.matchedResults
            List warnings = ((compiled.warnings ?: []) as List).collect { it?.toString() }
            List output = returnAllFacts ? facts : matchedResults

            logger.info("Executed ruleSet={} facts={} fired={} returnAllFacts={}", ruleSetId, facts.size(), fired, returnAllFacts)
            return [
                    results       : output,
                    matchedResults: matchedResults,
                    firedRuleCount: fired,
                    ruleCount     : compiled.ruleCount,
                    warnings      : warnings,
                    error         : null
            ]
        } catch (Exception e) {
            logger.error("Rule execution failed for ruleSet={}", ruleSetId, e)
            return [error: "Rule execution failed: ${e.message}"]
        }
    }

    static Map<String, Object> executeMatchedPairFacts(def ec, String ruleSetId, List rows) {
        try {
            Map<String, Object> run = fireRuleSet(ec, ruleSetId, rows)
            if (run.error) return [error: run.error]
            Map compiled = (Map) run.compiled
            List<Map> facts = (List<Map>) run.facts
            int fired = run.fired as int
            List matchedResults = (List) run.matchedResults
            List<String> warnings = ((compiled.warnings ?: []) as List).collect { it?.toString() }.findAll { it }
            Map<String, Integer> rulePosition = rulePositions((String) compiled.drlText)

            List<Map> diffResults = []
            facts.each { Map fact ->
                List<Map> normalizedDiffs = RuleDiffSupport.extractNormalizedDiffs(fact)
                if (normalizedDiffs) {
                    diffResults.addAll(inRuleOrder(normalizedDiffs, rulePosition))
                    return
                }

                List matchedRuleIds = (fact.get("_matchedRuleIds") instanceof List) ? (List) fact.get("_matchedRuleIds") : []
                if (matchedRuleIds) {
                    String compareScopeId = normalize(fact.compareScopeId)
                    String primaryId = normalize(fact.primaryId)
                    warnings.add("RuleSet ${ruleSetId} matched compareScope=${compareScopeId ?: '(unknown)'} primaryId=${primaryId ?: '(unknown)'} but emitted no diff rows.")
                }
            }

            logger.info("Executed matched-pair rules ruleSet={} facts={} fired={} diffRows={}",
                    ruleSetId, facts.size(), fired, diffResults.size())
            return [
                    diffResults   : diffResults,
                    matchedResults: matchedResults,
                    firedRuleCount: fired,
                    ruleCount     : compiled.ruleCount,
                    warnings      : warnings.unique(),
                    error         : null
            ]
        } catch (Exception e) {
            logger.error("Matched-pair rule execution failed for ruleSet={}", ruleSetId, e)
            return [error: "Matched-pair rule execution failed: ${e.message}"]
        }
    }

    /**
     * Compiles (or takes from the cache) the rule set and fires a copy of each row as its own fact. Answers
     * [compiled, facts, fired, matchedResults], or [error] when the evaluation was halted (partial results are discarded).
     */
    private static Map<String, Object> fireRuleSet(def ec, String ruleSetId, List rows) {
        Map compiled = compiledRuleSet(ec, ruleSetId, true, false)
        List<Map> facts = toFacts(rows)
        Map<String, Object> fireResult = fireFactsInNewSession(compiled.kieBase as KieBase, ruleSetId, facts)
        if (fireResult.halted) return [error: "Rule evaluation for ruleSet ${ruleSetId} ${incompleteReason(fireResult)}; results discarded as incomplete.".toString()]
        return [compiled: compiled, facts: facts, fired: fireResult.fired, matchedResults: fireResult.matchedResults]
    }

    /** Keys the rules write onto a fact. A row from an earlier run may still carry them. */
    private static final List<String> ENGINE_FACT_KEYS = ["_matchedRuleIds", "_generatedDiffs"].asImmutable()

    /**
     * Each row as its own mutable fact Map; a non-Map row is wrapped as [value: row]. DAR-OPS-029 S02 (idempotence): the
     * engine's own keys are dropped, so a replayed row brings no stale diff or match in, and the copy never shares the
     * caller's lists (a shallow copy did: the rules appended to the caller's _generatedDiffs).
     */
    private static List<Map> toFacts(List rows) {
        return rows.collect { Object row ->
            if (!(row instanceof Map)) return [value: row]
            Map fact = new LinkedHashMap((Map) row)
            ENGINE_FACT_KEYS.each { fact.remove(it) }
            return fact
        }
    }

    /** Each DRL rule name to its place in the rule set (sequenceNum, ruleId: the order the DRL declares them). */
    static Map<String, Integer> rulePositions(String drlText) {
        Map<String, Integer> position = [:]
        RuleDiffSupport.drlRuleNames(drlText).eachWithIndex { String name, int i -> position.putIfAbsent(name, i) }
        return position
    }

    /**
     * DAR-OPS-029 S02 (determinism): generated rules all carry the default salience, so only Drools' agenda decides which
     * fires first. A fact's diffs are put back in the rule set's own order; the sort is stable, so one rule's diffs keep
     * theirs. (Drools fires equal-salience rules in declaration order today, so this changes no output; it stops the
     * result depending on that.)
     */
    // Package-visible so RuleEngineSupportInvariantTests can prove the order without relying on the agenda.
    static List<Map> inRuleOrder(List<Map> diffs, Map<String, Integer> position) {
        if (diffs.size() < 2) return diffs
        return diffs.toSorted { Map d -> position.getOrDefault(normalize(d.ruleId), Integer.MAX_VALUE) }
    }

    /**
     * Inserts the facts into a fresh session with a "results" global, fires it under the evaluation
     * budget and disposes it. Returns [halted, fired, matchedResults]; the facts carry whatever the
     * rules wrote onto them.
     */
    private static Map<String, Object> fireFactsInNewSession(KieBase kieBase, String ruleSetId, List<Map> facts) {
        List matchedResults = []
        KieSession session = kieBase.newKieSession()
        try {
            session.setGlobal("results", matchedResults)
            facts.each { Map fact -> session.insert(fact) }
            Map<String, Object> fireResult = fireAllRulesBounded(session, ruleSetId)
            return [halted: fireResult.halted, capped: fireResult.capped, fired: fireResult.fired, matchedResults: matchedResults]
        } finally {
            disposeQuietly(session)
        }
    }

    /**
     * The rule set's compiled KieBase with its DRL, rule count and warnings: the kept build (RuleSetKieBases) when
     * {@code useCache} and not {@code forceRebuild}, else a fresh build, which is then kept.
     */
    private static Map<String, Object> compiledRuleSet(def ec, String ruleSetId, boolean useCache = true, boolean forceRebuild = false) {
        String key = normalize(ruleSetId)
        if (!key) throw new IllegalArgumentException("ruleSetId is required")
        // Before any row is read, so a forget that lands during the build makes it stale (RuleSetKieBases).
        List<Long> generation = RuleSetKieBases.generationOf(key)

        // P0 #4 step 2 — gate RuleSet by active tenant; fail closed on foreign/missing. Before the cache too: the cache is
        // keyed by the global ruleSetId, so a hit must never skip this.
        // Map, not EntityValue (which is one): the rule engine reads it as a map, and a test can hand it one.
        Map ruleSet = (Map) TenantScopedFinder.findTenantScopedById(
                ec, DarpanEntityConstants.RULE_SET, "ruleSetId", ruleSetId)
        if (!ruleSet) throw new IllegalArgumentException("RuleSet ${ruleSetId} not found or access denied")

        if (useCache && !forceRebuild) {
            Map kept = RuleSetKieBases.cached(ec, key)
            if (kept != null) {
                return [kieBase: kept.kieBase, drlText: kept.drlText, ruleCount: kept.ruleCount, warnings: new ArrayList((List) kept.warnings)]
            }
        }

        List rules = fetchActiveRules(ec, ruleSetId)
        if (!rules) throw new IllegalArgumentException("RuleSet ${ruleSetId} has no active rules")

        // Audit 2026-06-11 #27: the tenant is taken from the RuleSet itself, not from the never-populated
        // ec.context.tenantId. It is used only for the DRL package namespace, which is invariant across interactive and
        // automation/system execution of the same ruleset; ruleSetId, a global PK, alone keys the cache.
        String tenantId = resolveTenantToken(ruleSet)
        List<String> warnings = []
        String packageName = "reconciliation.rules.${sanitizePackagePart(tenantId)}.${sanitizePackagePart(ruleSetId)}"
        String drlText = buildRuleSetDrl(ruleSetId, packageName, rules, warnings)
        KieBase kieBase = buildKieBase(ruleSetId, packageName, drlText)

        RuleSetKieBases.keep(ec, key, generation, [kieBase: kieBase, drlText: drlText, ruleCount: rules.size(), warnings: new ArrayList(warnings)])
        return [kieBase: kieBase, drlText: drlText, ruleCount: rules.size(), warnings: warnings]
    }

    /** The rule set's DRL compiled into a KieBase on this component's loader (KieBaseCompiler; DAR-BE-414a). */
    static KieBase buildKieBase(String ruleSetId, String packageName, String drlText) {
        return KieBaseCompiler.compile(ruleSetId, "${packageName.replace('.', '/')}/${sanitizePackagePart(ruleSetId)}.drl".toString(),
                drlText, RuleEngineSupport.class.getClassLoader())
    }

    private static List fetchActiveRules(def ec, String ruleSetId) {
        // P0 #4 step 2 — gate via parent RuleSet; fail closed if parent is foreign/missing.
        def childFinder = TenantScopedFinder.findTenantScopedChildren(
                ec, "darpan.rule.Rule", DarpanEntityConstants.RULE_SET, "ruleSetId", ruleSetId, "ruleSetId")
        if (childFinder == null) return []
        return (childFinder.condition("enabled", "Y")
                .orderBy(["sequenceNum", "ruleId"])
                .useCache(false)
                .list() ?: []) as List
    }

    /**
     * The one gate between a Rule's stored ruleLogic and the Drools compiler (MACH P0 #5; save#Rule asks it too).
     * Returns why {@code ruleLogic} must not compile, or null when it may:
     *   (1) it fails {@link RuleLogicValidator}, re-checked at every compile, so a row that reached the DB by another
     *       path (data load, config transfer, a direct entity write) is never compiled unvalidated; or
     *   (2) it is not exactly {@link FieldComparisonRuleLogicGenerator}'s output (the only rule logic a tenant can
     *       author) and {@code darpan.rules.allowRawDrl} is off. DAR-OPS-029 S02: the gate used to trust any rule
     *       stored as FIELD_COMPARISON with some expression, and any logic that was not a {@code rule … end} block, so
     *       a client that sent a malformed expression, or a bare constraint, compiled its own text. A rule set with no
     *       tenant was exempt too, but such a rule set never reaches the compiler (canAccessTenantRecord refuses it).
     * ruleText rules carry no ruleLogic: RuleConditionParser turns them into escaped literals.
     * The answer names the rule and never quotes its logic: a run's error travels into notifications. save#Rule shows
     * the author the validator's detail itself.
     */
    static String compileGateViolation(String ruleName, String ruleLogic) {
        String logic = normalize(ruleLogic)
        if (!logic) return null
        if (RuleLogicValidator.firstViolation(logic)) {
            return "Rule ${ruleName} uses a construct rule logic may not use, so it was not compiled.".toString()
        }
        if (FieldComparisonRuleLogicGenerator.isGeneratedRuleLogic(logic) || rawDrlAllowed()) return null
        return ("Rule ${ruleName} carries rule logic that is not a generated field comparison. Tenant-authored rule " +
                "logic is disabled in this environment; save the rule as a field comparison instead " +
                "(set ${ALLOW_RAW_DRL_PROP}=true to override).").toString()
    }

    /** {@link #compileGateViolation}, thrown as an IllegalArgumentException. */
    static void assertCompilableRuleLogic(String ruleName, String ruleLogic) {
        String violation = compileGateViolation(ruleName, ruleLogic)
        if (violation) throw new IllegalArgumentException(violation)
    }

    /**
     * DAR-BE-447 (6), Aditi 2026-12-02: "nothing should be left unchecked EVER". Why a rule cannot run, or null: no logic and
     * no text, or text that does not parse. Rule logic is judged by compileGateViolation.
     */
    static String unrunnableReason(String ruleName, String ruleText, String ruleLogic) {
        if (normalize(ruleLogic)) return null
        String text = normalize(ruleText)
        if (!text) return "Rule ${ruleName} has no rule logic or rule text, so it cannot run.".toString()
        if (!parseCondition(text)) return "Rule ${ruleName}'s rule text could not be parsed, so it cannot run: ${text}".toString()
        return null
    }

    // Package-visible (not private) so the compile-time fail-closed gate can be exercised directly by
    // RuleEngineSupportCompileGateTests without booting a full Moqui/DB context.
    static String buildRuleSetDrl(String ruleSetId, String packageName, List rules, List<String> warnings) {
        // Audit 2026-06-11 #1: do NOT hoist author-declared imports into the DRL header. Custom
        // imports were an arbitrary-class injection vector; RuleLogicValidator rejects imports at
        // save#Rule, and stripDrlHeaders drops any import lines inside raw blocks. Legitimate rule
        // logic (UI-generated and platform rules) references helpers by fully-qualified name and
        // needs only the fixed standard header below.
        StringBuilder drl = new StringBuilder()
        drl.append("package ${packageName}\n")
        drl.append("import java.util.Map\n")
        drl.append("import java.util.List\n")
        drl.append("import java.util.ArrayList\n")
        drl.append("import java.util.Objects\n")
        drl.append("import reconciliation.rule.RuleDiffSupport\n")
        drl.append("global java.util.List results\n\n")

        int generatedRules = 0
        boolean hasRawBlocks = false
        boolean hasParsedRules = false

        rules.eachWithIndex { rule, idx ->
            String ruleName = normalize(rule.ruleId) ?: "RULE_${idx + 1}"
            String ruleLogic = normalize(rule.ruleLogic)
            String ruleText = normalize(rule.ruleText)
            int salience = 10000 - idx

            // MACH P0 #5 — fail closed before any tenant ruleLogic reaches the Drools/MVEL/ECJ compiler.
            assertCompilableRuleLogic(ruleName, ruleLogic)

            if (ruleLogic) {
                String trimmed = ruleLogic.trim()
                if (trimmed.toLowerCase().startsWith("rule ") || trimmed.contains("\nrule ")) {
                    String normalizedBlock = stripDrlHeaders(trimmed)
                    if (normalizedBlock && normalizedBlock.toLowerCase().contains("rule ")) {
                        drl.append(normalizedBlock).append("\n\n")
                        generatedRules++
                        hasRawBlocks = true
                    } else {
                        throw new IllegalArgumentException("Rule ${ruleName} holds a DRL block with no rule in it, so it cannot run.".toString())
                    }
                } else {
                    drl.append(buildRuleBlock(ruleName, trimmed, salience)).append("\n")
                    generatedRules++
                }
                return
            }

            // DAR-BE-447 (6): a rule that cannot run fails the compile; it used to be skipped with a warning while the
            // run checked the rest. save#Rule refuses it first (unrunnableReason).
            String unrunnable = unrunnableReason(ruleName, ruleText, null)
            if (unrunnable) throw new IllegalArgumentException(unrunnable)
            String parsed = parseCondition(ruleText)
            drl.append(buildRuleBlock(ruleName, parsed, salience)).append("\n")
            generatedRules++
            hasParsedRules = true
        }

        if (hasRawBlocks && hasParsedRules) {
            warnings.add("RuleSet ${ruleSetId} mixes raw DRL blocks (author-defined salience) and parsed ruleText rules (sequence-based salience). Verify that execution ordering across both rule types is intentional.")
        }

        if (generatedRules == 0) {
            throw new IllegalArgumentException("RuleSet ${ruleSetId} has no executable active rules")
        }
        return drl.toString()
    }

    private static String buildRuleBlock(String ruleName, String condition, int salience) {
        String safeRuleName = sanitizeRuleName(ruleName)
        // DAR-OPS-029 S02 (conservation): a fact joins results once, on its first match. Its _matchedRuleIds list is made
        // then, and toFacts strips any earlier one. results.contains($m) compared Maps by value, so two equal rows
        // collapsed into one result (and cost O(n²)).
        return """
rule "${safeRuleName}"
    salience ${salience}
when
    \$m : Map(${condition})
then
    List _matchedRuleIds = (List) \$m.get("_matchedRuleIds");
    if (_matchedRuleIds == null) {
        _matchedRuleIds = new ArrayList();
        \$m.put("_matchedRuleIds", _matchedRuleIds);
        results.add(\$m);
    }
    if (!_matchedRuleIds.contains("${safeRuleName}")) _matchedRuleIds.add("${safeRuleName}");
end
"""
    }

    private static String stripDrlHeaders(String drlText) {
        if (!drlText) return ""
        return drlText.readLines().findAll { String line ->
            String trimmed = line?.trim()?.toLowerCase()
            return !(trimmed?.startsWith("package ") || trimmed?.startsWith("import ") || trimmed?.startsWith("global "))
        }.join("\n").trim()
    }

    private static String sanitizeRuleName(String raw) {
        return sanitizeDisplayName(raw, "Unnamed Rule")
    }

    private static String sanitizePackagePart(String raw) {
        String cleaned = normalize(raw)?.toLowerCase()?.replaceAll(/[^a-z0-9_]/, "_")?.replaceAll(/_+/, "_")
        if (!cleaned) cleaned = "default_ruleset"
        if (!(cleaned[0] ==~ /[a-z_]/)) cleaned = "rs_${cleaned}"
        if (JAVA_KEYWORDS.contains(cleaned)) cleaned = "rs_${cleaned}"
        return cleaned
    }

    private static String resolveTenantToken(Map ruleSet) {
        String tenantId = normalize(ruleSet?.companyUserGroupId)
        return sanitizeIdToken(tenantId ?: "DEFAULT", "TENANT")
    }

    private static void disposeQuietly(KieSession session) {
        try {
            session?.dispose()
        } catch (Exception ignored) {
            // Best effort cleanup; the service response should preserve the original rule result.
        }
    }
}
