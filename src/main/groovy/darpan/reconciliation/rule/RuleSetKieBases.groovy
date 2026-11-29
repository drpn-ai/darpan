package reconciliation.rule

import jakarta.transaction.Status
import jakarta.transaction.Synchronization
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-414a (DAR-OPS-029 S02 R1). Each rule set's compiled KieBase, kept in ec.cache ({@link #CACHE_NAME}, an LRU in
 * MoquiConf.xml) the way moqui-rules keeps its decisions. EECAs on darpan.rule.Rule and darpan.rule.RuleSet
 * (entity/RuleSetKieBase.eecas.xml) forget a rule set when it or one of its rules changes, now and again when the
 * transaction ends, so a hit needs no rule query and no signature hash, and an edit is never fired stale. A KieBase needs
 * no dispose, so the cache evicts plainly.
 *
 * Every forget bumps a generation, and an entry carries the generation its build started under. A read whose entry is
 * from an older generation is a miss: a build that a forget overtook (it may have read rows that are now stale) is never
 * served, and resetForTests() invalidates every entry without reaching a cache.
 *
 * The cache is local to the JVM, as moqui-rules' is. A second app server would need a distributed cache.
 */
class RuleSetKieBases {
    static final String CACHE_NAME = "darpan.rule.set.kie.base"
    private static final String FORGET_AT_END_NAME = "darpan.rule.set.kie.base.forget"
    private static final Logger logger = LoggerFactory.getLogger(RuleSetKieBases.class)

    private static final Object GENERATION_LOCK = new Object()
    /** Bumped by every forget of all rule sets, and never reset: an entry stamped before resetForTests() stays stale. */
    private static long allGeneration = 0L
    private static final Map<String, Long> generations = new HashMap<>()

    /** DAR-OPS-026: every cached entry becomes a miss (the generation moves on); idempotent, never throws. */
    static void resetForTests() {
        synchronized (GENERATION_LOCK) {
            allGeneration++
            generations.clear()
        }
    }

    /** The generation a build of {@code ruleSetId} starts under. Take it before the build reads any row. */
    static List<Long> generationOf(String ruleSetId) {
        synchronized (GENERATION_LOCK) { return [allGeneration, generations.get(ruleSetId) ?: 0L] }
    }

    /** The kept build of {@code ruleSetId}, or null when there is none or a forget came after its build started. */
    static Map cached(def ec, String ruleSetId) {
        Map entry = (Map) cache(ec).get(ruleSetId)
        return entry != null && entry.generation == generationOf(ruleSetId) ? entry : null
    }

    /** Keeps a build begun under {@code generation}; one a forget already overtook is not kept. */
    static void keep(def ec, String ruleSetId, List<Long> generation, Map built) {
        if (generation == generationOf(ruleSetId)) cache(ec).put(ruleSetId, built + [generation: generation])
    }

    /**
     * Forgets {@code ruleSetId} (blank: every rule set) now, and again when the current transaction ends, committed or
     * rolled back: until then another caller can build from the old committed rows, and this one from rows that may roll
     * back. Without an active transaction, now only.
     */
    static void forgetNowAndAtTransactionEnd(def ec, String ruleSetId) {
        def cache = cache(ec)
        Collection<String> ruleSetIds = ruleSetId?.trim() ? [ruleSetId.trim()] : null
        forget(cache, ruleSetIds)
        def transaction = ec.transaction
        if (transaction?.getStatus() != Status.STATUS_ACTIVE) return
        ForgetAtTransactionEnd atEnd = (ForgetAtTransactionEnd) transaction.getActiveSynchronization(FORGET_AT_END_NAME)
        if (atEnd == null) {
            atEnd = new ForgetAtTransactionEnd(cache)
            transaction.putAndEnlistActiveSynchronization(FORGET_AT_END_NAME, atEnd)
        }
        atEnd.add(ruleSetIds)
    }

    /** Drops these rule sets' builds (null: all of them) and moves their generation on. */
    static void forget(def cache, Collection<String> ruleSetIds) {
        synchronized (GENERATION_LOCK) {
            if (ruleSetIds == null) allGeneration++
            else ruleSetIds.each { String id -> generations.put(id, (generations.get(id) ?: 0L) + 1L) }
        }
        if (ruleSetIds == null) cache.clear()
        else ruleSetIds.each { String id -> cache.remove(id) }
    }

    private static def cache(def ec) {
        return ec.cache.getCache(CACHE_NAME)
    }

    /** One per transaction: gathers the rule sets its changes made stale and forgets them once, when it ends. */
    static class ForgetAtTransactionEnd implements Synchronization {
        private final def cache
        private final Set<String> ruleSetIds = new LinkedHashSet<>()
        private boolean all = false

        ForgetAtTransactionEnd(def cache) { this.cache = cache }

        synchronized void add(Collection<String> ids) {
            if (ids == null) all = true
            else ruleSetIds.addAll(ids)
        }

        @Override void beforeCompletion() { }

        @Override synchronized void afterCompletion(int status) {
            try {
                RuleSetKieBases.forget(cache, all ? null : ruleSetIds)
            } catch (Throwable t) {
                logger.error("Could not forget compiled rule sets ${all ? 'all' : ruleSetIds} after a transaction ended", t)
            }
        }
    }
}
