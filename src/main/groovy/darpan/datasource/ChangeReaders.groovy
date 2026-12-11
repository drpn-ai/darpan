package darpan.datasource

import java.util.concurrent.ConcurrentHashMap

/**
 * DAR-BE-308 T4 (DAR-BE-356 / DAR-BE-455 ported). What a system's component lends a definition that reads by change
 * (top-level changeRead {reader: KEY}): which of the window's records changed since the caller's basis marks, and today's
 * mark for the next read. Core reads the keys it names through the first step's bind.changed; how the system tells what
 * changed (snapshots, a change feed) is its own. Registered by the component's tool factory at start.
 */
interface ChangeReader {
    /**
     * context: the extract's parameters (changedSince, changeMarkSince, takeChangeMark, changeMarkFromDate, the window,
     * companyUserGroupId). Answers [errors, warnings, changedKeys (a list, only for a read by change), changeMark]. A read
     * by change it cannot serve is an error that starts with AuditRecentReadSupport.CHANGED_READ_REFUSED, so the caller
     * reads the whole window; any other error fails the read.
     */
    Map read(def ec, Map context, Map connectionRecord, String configId)
}

class ChangeReaders {
    private static final Map<String, ChangeReader> READERS = new ConcurrentHashMap<>()

    static void register(String key, ChangeReader reader) { READERS.put(key, reader) }

    static void unregister(String key) { READERS.remove(key) }

    /** The reader registered under key, or null (its component is not loaded). */
    static ChangeReader forKey(String key) { return key ? READERS.get(key) : null }

    /** Test-only: forget every registration. A component's tool factory registers again at the next start. */
    static void resetForTests() { READERS.clear() }
}
