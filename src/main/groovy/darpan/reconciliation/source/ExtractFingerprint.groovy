package darpan.reconciliation.source

import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * DAR-BE-418. The SHA-256 of an extract's bytes, the content half of the identity a Keep summary records (KeepArtifacts.forExtract).
 * Extracts run to gigabytes, so the file is streamed, never held. One version of a file is hashed once per JVM: the answer is
 * remembered under the file's canonical path, size, modified time and file key (the inode on Unix). A rewrite changes the
 * time and, through an atomic move, the inode; an append changes the size. So the Keep write pays one read, and the
 * readers after it in the same run pay none. A file that changes while it is hashed is answered but not remembered.
 */
class ExtractFingerprint {

    // not private: Groovy resolves a private static of the outer class to null inside the anonymous map below
    static final int REMEMBERED_VERSIONS = 512
    private static final int BUFFER_BYTES = 1 << 20

    /** Guarded by itself: file version to fingerprint, least recently used out first. */
    private static final Map<String, String> REMEMBERED = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > ExtractFingerprint.REMEMBERED_VERSIONS }
    }

    /** Test seam: files actually hashed (not answered from memory). */
    static final AtomicInteger HASHED = new AtomicInteger()

    /** DAR-OPS-026: forgets every remembered fingerprint and zeroes the hash count. */
    static void resetForTests() {
        synchronized (REMEMBERED) { REMEMBERED.clear() }
        HASHED.set(0)
    }

    /** The lowercase hex SHA-256 of the file's bytes. */
    static String of(File extract) {
        String version = versionOf(extract)
        synchronized (REMEMBERED) {
            String known = REMEMBERED.get(version)
            if (known != null) return known
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256")
        extract.withInputStream { InputStream input ->
            byte[] buffer = new byte[BUFFER_BYTES]
            int read
            while ((read = input.read(buffer)) > 0) digest.update(buffer, 0, read)
        }
        HASHED.incrementAndGet()
        String fingerprint = digest.digest().encodeHex().toString()
        if (versionOf(extract) == version) {
            synchronized (REMEMBERED) { REMEMBERED.put(version, fingerprint) }
        }
        return fingerprint
    }

    private static String versionOf(File extract) {
        BasicFileAttributes attributes = Files.readAttributes(extract.toPath(), BasicFileAttributes)
        return "${extract.canonicalPath}|${attributes.size()}|${attributes.lastModifiedTime()}|${attributes.fileKey()}".toString()
    }
}
