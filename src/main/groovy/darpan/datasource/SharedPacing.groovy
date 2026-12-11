package darpan.datasource

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap

/**
 * DAR-BE-308 T3 (ex DAR-BE-331). A pacer a system's component lends to data-defined reads: a definition that names one in
 * `limits.sharedPacing` takes its turns there, in front of its cost bucket, so it spends what the system's coded reads
 * spend (a tenant's share in a peak period, say). Core names no system: a component registers its pacer under its key at
 * start (a Moqui tool factory) and takes it back at destroy.
 */
interface SharedPacer {
    /**
     * This call's turn, or null when the read is not paced right now. connectionRecord: the connection's config record
     * (its owner tenant included); url: the endpoint the call goes to.
     */
    PacedTurn turnFor(Map connectionRecord, String url)
}

/** One call's turn: the wait before it (the reservation is taken), then what the answer gives back. */
interface PacedTurn {
    long waitMillis(int reservation, double bucketRestoreRate, double bucketMaximum)

    /** answerBody: the parsed answer, or null when there was none (the whole reservation comes back). */
    void settle(int reservation, Map answerBody)
}

class SharedPacing {
    private static final Logger logger = LoggerFactory.getLogger(SharedPacing)
    private static final Map<String, SharedPacer> PACERS = new ConcurrentHashMap<>()
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet()

    static void register(String key, SharedPacer pacer) { PACERS.put(key, pacer) }

    static void unregister(String key) { PACERS.remove(key) }

    /**
     * The turn for one call under `key`, or null: no key (unpaced), nothing registered under it, or the pacer says not now.
     * A key with no pacer reads unpaced with one warning, like a failed peak lookup: a missing pacer never stops a read.
     */
    static PacedTurn turnFor(String key, Map connectionRecord, String url) {
        if (!key) return null
        SharedPacer pacer = PACERS.get(key)
        if (pacer == null) {
            if (WARNED.add(key)) logger.warn("limits.sharedPacing '{}' has no pacer registered; the read is unpaced", key)
            return null
        }
        return pacer.turnFor(connectionRecord, url)
    }

    /** Test-only: forget every registration and warning. A component's tool factory registers again at the next start. */
    static void resetForTests() {
        PACERS.clear()
        WARNED.clear()
    }
}
