package darpan.reconciliation.automation

import darpan.admin.SystemLoadReader
import darpan.config.DarpanSettings
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * DAR-BE-143. Which automation execution starts when, so several audits run at once without overloading the instance.
 *
 * Every execution goes through here: the morning scan, its retries, play, a retry from the last read and a finding's
 * re-check. Play used to hand each check straight to Moqui's worker pool, past the scan's cap, so two plays could take
 * every worker. Now:
 *
 * - the instance runs at most {@code cap} executions at once (maxConcurrentExecutions);
 * - one tenant runs at most {@code perTenantCap} of them (maxConcurrentExecutionsPerTenant), so one tenant's audit
 *   leaves room for another tenant's. A tenant's audit is bounded by its own systems' rate limits (HotWax refills
 *   2000 cost/s per endpoint), not by how many of its checks run at once, so the share costs it little;
 * - waiting tenants take turns (the one that started least recently goes next), first-come within a tenant;
 * - while old-generation heap after the last GC is at or above {@code holdAtHeapPercent}, nothing new starts. One
 *   execution always may when none is running, so a stale reading never stops the instance for good;
 * - one tenant keeps at most {@code maxWaitingPerTenant} runs waiting; past that a submission is refused in words.
 *
 * Executions run on this class's own threads, not Moqui's worker pool: each holds its thread for the whole run (40+
 * minutes for an audit check, mostly waiting on rate limits), and the pool's 16 core threads also run the scan job and
 * mail. The thread count is bounded by {@code cap}.
 *
 * In memory, per JVM. The scan submits only what can start at once ({@link #canStartNow}) and leaves the rest due,
 * so a restart loses no scheduled window; what waits here was asked for by a person (play, retry, re-check).
 *
 * DAR-BE-379. A light run (a sync pulse: a few short reads, not an audit check) takes its own lane instead
 * ({@link #submitLight}): at most {@code lightCap} of them at once across the instance (maxConcurrentLightRuns), outside
 * {@code cap} and {@code perTenantCap}, so one tenant's audit filling its share cannot skip that tenant's pulses. A light
 * run never waits: refused when the lane is full or memory holds new starts. It counts in {@link #busy} like any run.
 *
 * DAR-BE-410. With a store ({@link #useStore}, attached at boot by AdmissionToolFactory) a run submitted with a ticket is
 * written down: WAITING at submit, STARTED before its work reaches a thread, DONE when it ends. The next JVM queues the
 * WAITING ones again (AdmissionRebuild); a STARTED one is never run again. Every decision is still made here, in memory and
 * under the lock; every ticket write happens outside it. Refused only for what the person can act on now (the tenant's
 * waiting limit, a ticket that could not be written); a start the pool refuses (shutdown) stays queued. The scan and the
 * retry pass submit without a ticket: what they leave is already durable (still due; a PENDING row).
 */
class RunAdmission {

    private static final Logger logger = LoggerFactory.getLogger(RunAdmission)

    // Every number below is a setting (admin app Settings, DAR-BE-304), read afresh at each decision: an edit takes
    // effect within 30 s with no restart. Lowering the cap never stops a running run; new starts wait for room.
    private static final String CAP_KEY = "darpan.reconciliation.automation.maxConcurrentExecutions"
    private static final String PER_TENANT_KEY = "darpan.reconciliation.automation.maxConcurrentExecutionsPerTenant"
    private static final String HOLD_HEAP_KEY = "darpan.reconciliation.automation.holdAtHeapPercent"
    private static final String MAX_WAITING_KEY = "darpan.reconciliation.automation.maxWaitingPerTenant"
    private static final String LIGHT_CAP_KEY = "darpan.reconciliation.automation.maxConcurrentLightRuns"

    static RunAdmission SHARED = fromSettings()

    private static class Waiting {
        String tenantId
        String label
        Runnable work
        boolean started
        String error
        /** DAR-BE-410: the ticket that records this run, or null (no store, or a submit without a ticket). */
        String ticketId
    }

    /** DAR-BE-410: this JVM; a rebuild touches only other instances' tickets, so a run is never queued twice. */
    final String instanceId = UUID.randomUUID().toString()
    private volatile AdmissionStore store

    private final Closure<Integer> capSupplier
    private final Closure<Integer> perTenantCapSupplier
    private final Closure<Integer> holdAtHeapPercentSupplier
    private final Closure<Integer> heapPercent
    private final Executor executor
    private final Closure<Integer> maxWaitingPerTenantSupplier
    /** Waiting runs per tenant, tenants in the order they first waited. */
    private final LinkedHashMap<String, ArrayDeque<Waiting>> waiting = new LinkedHashMap<>()
    private final Map<String, Integer> runningByTenant = [:]
    /** DAR-BE-207: runs started and not yet released, by label, so an audit can tell a run it has not seen start yet. */
    private final Map<String, Integer> runningByLabel = [:]
    private int running = 0
    /** DAR-BE-379: light runs started and not yet released; never counted in running or runningByTenant. */
    private int lightRunning = 0
    private final Closure<Integer> lightCapSupplier
    /**
     * Turn order: the start number of each tenant's latest start (DAR-OPS-029 S07a). The next turn goes to the waiting
     * tenant that started least recently, so a tenant that empties its queue and queues again does not reset the order. One
     * entry per tenant ever seen; a JVM holds a few dozen.
     */
    private final Map<String, Long> lastStartOf = [:]
    private long starts = 0

    RunAdmission(Closure<Integer> cap, Closure<Integer> perTenantCap, Closure<Integer> holdAtHeapPercent,
                 Closure<Integer> heapPercent, Executor executor, Closure<Integer> maxWaitingPerTenant,
                 Closure<Integer> lightCap = { -> DarpanSettings.intValue(LIGHT_CAP_KEY) }) {
        this.lightCapSupplier = lightCap
        this.capSupplier = cap
        this.perTenantCapSupplier = perTenantCap
        this.holdAtHeapPercentSupplier = holdAtHeapPercent
        this.heapPercent = heapPercent
        this.executor = executor
        this.maxWaitingPerTenantSupplier = maxWaitingPerTenant
    }

    /** Fixed numbers, for tests; the waiting limit is the setting. */
    RunAdmission(int cap, int perTenantCap, int holdAtHeapPercent, Closure<Integer> heapPercent, Executor executor) {
        this({ -> cap }, { -> perTenantCap }, { -> holdAtHeapPercent }, heapPercent, executor,
                { -> DarpanSettings.intValue(MAX_WAITING_KEY) })
    }

    RunAdmission(int cap, int perTenantCap, int holdAtHeapPercent, Closure<Integer> heapPercent, Executor executor,
                 int maxWaitingPerTenant) {
        this({ -> cap }, { -> perTenantCap }, { -> holdAtHeapPercent }, heapPercent, executor, { -> maxWaitingPerTenant })
    }

    /** DAR-BE-410: attaches (or, with null, detaches) the ticket store. */
    void useStore(AdmissionStore store) { this.store = store }

    AdmissionStore getStore() { return store }

    /** One consistent set of limits for one decision. */
    private static final class Limits {
        final int cap
        final int perTenantCap
        final int holdAtHeapPercent
        final int maxWaiting
        final int lightCap
        Limits(int cap, int perTenantCap, int holdAtHeapPercent, int maxWaiting, int lightCap) {
            this.cap = cap; this.perTenantCap = perTenantCap
            this.holdAtHeapPercent = holdAtHeapPercent; this.maxWaiting = maxWaiting; this.lightCap = lightCap
        }
    }

    /**
     * Reads the settings. Always called BEFORE taking this lock: the first read after the 30-second expiry reloads from
     * the database, and a slow database must not stall submit, drain, snapshot or a finishing run's release.
     */
    private Limits limits() {
        int cap = Math.max(1, capSupplier.call())
        return new Limits(cap, Math.max(1, Math.min(perTenantCapSupplier.call(), cap)), holdAtHeapPercentSupplier.call(),
                Math.max(1, maxWaitingPerTenantSupplier.call()), Math.max(1, lightCapSupplier.call()))
    }

    /**
     * Starts the work now, or keeps it waiting for a slot. Answers submitted (false only when the start was refused),
     * queued and, when queued, position: how many runs wait on the instance, this one included.
     */
    Map<String, Object> submit(String tenantId, String label, Runnable work) {
        return submit(tenantId, label, work, null)
    }

    /**
     * DAR-BE-410. submit, recording the run as a ticket when a store is attached and {@code ticket} is given
     * ([serviceName, parameters, runTrigger, submittedByUserId]). The ticket is written before the lock is taken.
     */
    Map<String, Object> submit(String tenantId, String label, Runnable work, Map ticket) {
        Limits l = limits()
        String key = tenantKey(tenantId)
        AdmissionStore ticketStore = ticket != null ? store : null
        String ticketId = null
        if (ticketStore != null) {
            synchronized (this) {
                Map refused = overWaitingLimit(l, key)
                if (refused) return refused
            }
            try {
                ticketId = ticketStore.recordWaiting(new LinkedHashMap(ticket) + [tenantId: tenantId, label: label, instanceId: instanceId])
            } catch (Throwable t) {
                String error = "Could not queue the run: ${t.message ?: t.toString()}".toString()
                logger.error("{} ({})", error, label)
                return [submitted: false, queued: false, error: error]
            }
        }
        Waiting entry = new Waiting(tenantId: key, label: label, work: work, ticketId: ticketId)
        List<Waiting> picked
        Map refused
        synchronized (this) {
            refused = overWaitingLimit(l, key)
            if (refused == null) {
                waiting.computeIfAbsent(entry.tenantId, { new ArrayDeque<Waiting>() }).addLast(entry)
                picked = drainLocked(l)
            }
        }
        if (refused != null) {
            // The limit was reached between the first check and the lock: the ticket written for this run goes.
            if (ticketId != null) forget(ticketStore, ticketId)
            return refused
        }
        launch(picked)
        if (entry.error) return [submitted: false, queued: false, error: entry.error]
        if (entry.started) return [submitted: true, queued: false]
        synchronized (this) { return [submitted: true, queued: true, position: waitingTotal()] }
    }

    private Map overWaitingLimit(Limits l, String key) {  // caller holds the lock
        int alreadyWaiting = waiting[key]?.size() ?: 0
        if (alreadyWaiting < l.maxWaiting) return null
        return [submitted: false, queued: false, error: ("This tenant already has ${alreadyWaiting} runs waiting for a slot; " +
                "try again once some have started.").toString()]
    }

    private static void forget(AdmissionStore ticketStore, String ticketId) {
        try {
            ticketStore.delete(ticketId)
        } catch (Throwable t) {
            logger.error("Could not remove ticket {} of a refused run: {}", ticketId, t.toString())
        }
    }

    /**
     * DAR-BE-410. A run another JVM left waiting, queued again by the rebuild: no ticket is written (it has one), and the
     * waiting limit does not apply (it was admitted once). The rebuild drains when it has queued them all.
     */
    void enqueueRebuilt(String tenantId, String label, Runnable work, String ticketId) {
        Waiting entry = new Waiting(tenantId: tenantKey(tenantId), label: label, work: work, ticketId: ticketId)
        synchronized (this) { waiting.computeIfAbsent(entry.tenantId, { new ArrayDeque<Waiting>() }).addLast(entry) }
    }

    /**
     * DAR-BE-410. The turn order across a restart: tenants by their latest start before it, least recent first. A tenant
     * that never started keeps no entry and so goes before them all, as today.
     */
    void seedTurnOrder(List<String> tenantsLeastRecentFirst) {
        synchronized (this) {
            (tenantsLeastRecentFirst ?: []).each { String tenant -> lastStartOf.put(tenantKey(tenant), ++starts) }
        }
    }

    /**
     * Whether a run of this tenant submitted now would start without waiting: a slot is free and the tenant's own lane
     * (running plus waiting) is under its share. Other tenants' waiting runs do not count: after every drain each of them
     * waits only because its own tenant is at its share, so it cannot take the free slot, and counting them would let one
     * tenant's queue defer every other tenant's runs (security review 2026-10-27). The scan drains before asking.
     */
    boolean canStartNow(String tenantId) {
        Limits l = limits()
        synchronized (this) { return canStartNowLocked(l, tenantId) }
    }

    private boolean canStartNowLocked(Limits l, String tenantId) {
        String key = tenantKey(tenantId)
        int tenantLoad = (runningByTenant[key] ?: 0) + (waiting[key]?.size() ?: 0)
        return running < l.cap && tenantLoad < l.perTenantCap && !held(l)
    }

    /**
     * DAR-BE-379. Starts a light run now on its own lane, or refuses it: answers submitted (never queued), and error when
     * refused. The tenant's share and the instance cap do not apply; the lane's own cap and the memory hold do.
     */
    Map<String, Object> submitLight(String label, Runnable work) {
        Limits l = limits()
        synchronized (this) {
            if (lightRunning >= l.lightCap) {
                return [submitted: false, queued: false, error: "all ${l.lightCap} light run slots are in use".toString()]
            }
            if (held(l)) return [submitted: false, queued: false, error: "memory is holding new starts"]
            lightRunning++
            holdLabel(label)
            try {
                executor.execute({ -> runLightThenRelease(label, work) } as Runnable)
                return [submitted: true, queued: false]
            } catch (Throwable refused) {
                releaseLight(label)
                String error = "Could not start ${label}: ${refused.message ?: refused.toString()}".toString()
                logger.error(error)
                return [submitted: false, queued: false, error: error]
            }
        }
    }

    private void runLightThenRelease(String label, Runnable work) {
        try {
            work.run()
        } catch (Throwable t) {
            logger.error("Light run {} ended with an error: {}", label, t.message ?: t.toString())
        } finally {
            synchronized (this) { releaseLight(label) }
        }
    }

    private void releaseLight(String label) {  // caller holds the lock
        lightRunning = Math.max(0, lightRunning - 1)
        releaseLabel(label)
    }

    private void holdLabel(String label) { runningByLabel[label] = (runningByLabel[label] ?: 0) + 1 }  // caller holds the lock

    private void releaseLabel(String label) {  // caller holds the lock
        int left = (runningByLabel[label] ?: 1) - 1
        if (left > 0) runningByLabel[label] = left
        else runningByLabel.remove(label)
    }

    /** Starts every waiting run there is room for, tenants in turn. Called on submit, on finish, and by each scan tick. */
    void drain() {
        Limits l = limits()
        List<Waiting> picked
        synchronized (this) { picked = drainLocked(l) }
        launch(picked)
    }

    /** Takes a slot for every waiting run there is room for, tenants in turn, and answers them; launch starts them. */
    private List<Waiting> drainLocked(Limits l) {
        List<Waiting> picked = []
        while (running < l.cap && !held(l)) {
            Waiting next = nextEligible(l)
            if (next == null) break
            take(next)
            picked << next
        }
        return picked
    }

    Map<String, Object> snapshot() {
        Limits l = limits()
        synchronized (this) { return snapshotLocked(l) }
    }

    private Map<String, Object> snapshotLocked(Limits l) {
        Set<String> tenants = new TreeSet<String>(runningByTenant.keySet())
        tenants.addAll(waiting.keySet())
        Map<String, Map<String, Integer>> byTenant = tenants.collectEntries { String t ->
            [(t): [running: runningByTenant[t] ?: 0, queued: waiting[t]?.size() ?: 0]]
        }
        return [running      : running, queued: waitingTotal(), cap: l.cap, perTenantCap: l.perTenantCap,
                holdAtHeapPercent: l.holdAtHeapPercent, maxWaitingPerTenant: l.maxWaiting, heldForMemory: held(l), byTenant: byTenant,
                lightRunning : lightRunning, lightCap: l.lightCap]
    }

    /**
     * DAR-BE-207. Whether a run with this label waits for a slot or holds one. A run admitted here writes its execution
     * row only once it starts and resolves its windows, so the rows alone cannot tell an audit that is idle from one whose
     * next automation is still queued.
     */
    synchronized boolean busy(String label) {
        if (!label) return false
        return (runningByLabel[label] ?: 0) > 0 || waiting.values().any { ArrayDeque<Waiting> lane -> lane.any { it.label == label } }
    }

    /** The first waiting run of the tenant under its share that started least recently; ties keep first-waited order. */
    private Waiting nextEligible(Limits l) {
        String next = null
        long nextLastStart = Long.MAX_VALUE
        for (String tenant : waiting.keySet()) {
            if ((runningByTenant[tenant] ?: 0) >= l.perTenantCap) continue
            long lastStart = lastStartOf.containsKey(tenant) ? lastStartOf.get(tenant) : -1L
            if (lastStart < nextLastStart) { next = tenant; nextLastStart = lastStart }
        }
        return next == null ? null : waiting.get(next).peekFirst()
    }

    private void take(Waiting entry) {  // caller holds the lock
        ArrayDeque<Waiting> lane = waiting[entry.tenantId]
        lane.removeFirst()
        if (lane.isEmpty()) waiting.remove(entry.tenantId)
        running++
        runningByTenant[entry.tenantId] = (runningByTenant[entry.tenantId] ?: 0) + 1
        holdLabel(entry.label)
        lastStartOf.put(entry.tenantId, ++starts)
    }

    /** Puts a run whose start did not happen back at the head of its lane (caller holds the lock). */
    private void putBack(Waiting entry) {
        ArrayDeque<Waiting> lane = waiting.computeIfAbsent(entry.tenantId, { new ArrayDeque<Waiting>() })
        lane.addFirst(entry)
    }

    /**
     * Starts the runs drainLocked took slots for, OUTSIDE the lock: STARTED is written first (so a WAITING ticket never
     * began), then the work goes to a thread. A STARTED write that fails, or a start the pool refuses, frees the slot and
     * keeps a ticketed run waiting; an unticketed one the pool refuses is dropped with an error, as before DAR-BE-410.
     */
    private void launch(List<Waiting> picked) {
        AdmissionStore ticketStore = store
        for (Waiting entry : picked) {
            boolean ticketed = entry.ticketId != null && ticketStore != null
            if (ticketed) {
                try {
                    ticketStore.markStarted(entry.ticketId, instanceId)
                } catch (Throwable t) {
                    logger.error("Could not mark ticket {} started ({}); it waits for the next drain: {}", entry.ticketId, entry.label, t.toString())
                    synchronized (this) { release(entry); putBack(entry) }
                    continue
                }
            }
            try {
                executor.execute({ -> runThenRelease(entry) } as Runnable)
                entry.started = true
            } catch (Throwable refused) {
                String why = refused.message ?: refused.toString()
                if (ticketed) {
                    synchronized (this) { release(entry); putBack(entry) }
                    try {
                        ticketStore.markWaiting(entry.ticketId)
                    } catch (Throwable t) {
                        logger.error("Could not put ticket {} back to waiting: {}", entry.ticketId, t.toString())
                    }
                    logger.error("Could not start {}: {}; it stays queued and the next start or boot runs it", entry.label, why)
                } else {
                    synchronized (this) { release(entry) }
                    entry.error = "Could not start ${entry.label}: ${why}".toString()
                    logger.error(entry.error)
                }
            }
        }
    }

    private void runThenRelease(Waiting entry) {
        try {
            entry.work.run()
        } catch (Throwable t) {
            logger.error("Automation execution {} ended with an error: {}", entry.label, t.message ?: t.toString())
        } finally {
            // Release BEFORE reading the settings: a failing read (catalog not loaded, OOM) must never keep the slot.
            synchronized (this) { release(entry) }
            AdmissionStore ticketStore = store
            if (entry.ticketId != null && ticketStore != null) {
                try {
                    ticketStore.markDone(entry.ticketId)
                } catch (Throwable t) {
                    // Left STARTED: the next boot ends it INTERRUPTED and never runs it again.
                    logger.error("Could not mark ticket {} done ({}): {}", entry.ticketId, entry.label, t.toString())
                }
            }
            try {
                drain()
            } catch (Throwable t) {
                logger.error("Could not start the next waiting run after {}: {}; the next submit or scan tick will",
                        entry.label, t.toString())
            }
        }
    }

    private void release(Waiting entry) {
        running = Math.max(0, running - 1)
        int left = (runningByTenant[entry.tenantId] ?: 1) - 1
        if (left > 0) runningByTenant[entry.tenantId] = left
        else runningByTenant.remove(entry.tenantId)
        releaseLabel(entry.label)
    }

    /** Memory holds new starts only while something is running; with nothing running one start is always allowed. */
    private boolean held(Limits l) { return running > 0 && heapAtOrAbove(l) }

    /** The reader answers null when it cannot tell (SystemLoadReader never throws); null never holds. */
    private boolean heapAtOrAbove(Limits l) {
        Integer percent = heapPercent.call()
        return percent != null && percent >= l.holdAtHeapPercent
    }

    private int waitingTotal() { return (int) (waiting.values().sum { it.size() } ?: 0) }

    /**
     * DAR-OPS-026: replaces SHARED with a fresh default instance, but only when nothing runs or waits (else logs and
     * leaves it). Test-only; never throws.
     */
    static void resetForTests() {
        try {
            RunAdmission old = SHARED
            synchronized (old) {
                if (old.running > 0 || old.lightRunning > 0 || old.waitingTotal() > 0) {
                    logger.warn("RunAdmission.resetForTests: runs still active or waiting, SHARED left in place")
                    return
                }
            }
            SHARED = fromSettings()
            if (AutomationScheduler.getRunAdmission().is(old)) AutomationScheduler.setRunAdmission(SHARED)
        } catch (Throwable t) {
            logger.warn("RunAdmission.resetForTests failed: {}", t.toString())
        }
    }

    /** The instance's admission: every limit is the live setting. */
    private static RunAdmission fromSettings() {
        return new RunAdmission(
                { -> DarpanSettings.intValue(CAP_KEY) }, { -> DarpanSettings.intValue(PER_TENANT_KEY) },
                { -> DarpanSettings.intValue(HOLD_HEAP_KEY) }, { -> SystemLoadReader.heapAfterGcPercent() }, runPool(),
                { -> DarpanSettings.intValue(MAX_WAITING_KEY) })
    }

    private static String tenantKey(String tenantId) { return tenantId ?: "_none" }

    private static Executor runPool() {
        AtomicInteger count = new AtomicInteger()
        return Executors.newCachedThreadPool({ Runnable r ->
            Thread t = new Thread(r, "darpan-run-" + count.incrementAndGet()); t.daemon = true; t
        } as ThreadFactory)
    }
}
