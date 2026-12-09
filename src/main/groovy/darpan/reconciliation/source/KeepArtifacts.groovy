package darpan.reconciliation.source

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.ObjectMapper
import darpan.reconciliation.conclusion.JsonRecordStream
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVParser
import org.apache.commons.csv.CSVRecord
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import groovy.transform.PackageScope
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger

/**
 * DAR-BE-318 (plan 3b-2b). The set-aside artifact a Spark Keep writes beside an extract, read by name:
 * {@code <base>.keep.json} (the summary), {@code <base>.set-aside.rows} (one "row TAB rule id" per set-aside record,
 * ascending) and, where the connector asks for it, the {@code .excluded.json} side file (written by KeepStepSupport, which
 * merges into a side file the extractor already wrote). The extract keeps every
 * record; these files say which were set aside. Everything streams: the records file is never held.
 *
 * DAR-BE-418: the summary records the identity of the extract it was computed over ({@link #IDENTITY}: record count, byte size,
 * SHA-256), and {@link #forExtract} answers it only while the extract is still that file. Every read of the artifact goes
 * through it, so an artifact left beside an extract read again under the same name reads as no Keep (every record kept, none
 * set aside), whichever reader meets it.
 */
class KeepArtifacts {

    static final String KEEP_SUFFIX = ".keep.json"
    static final String ROWS_SUFFIX = ".set-aside.rows"
    /** The summary key holding the extract's identity: [records, bytes, sha256]. */
    static final String IDENTITY = "extractIdentity"

    private static final Logger logger = LoggerFactory.getLogger(KeepArtifacts.class)

    static File keepFile(File extract) {
        return new File(extract.getParentFile(), baseName(extract) + KEEP_SUFFIX)
    }

    static File rowsFile(File extract) {
        return new File(extract.getParentFile(), baseName(extract) + ROWS_SUFFIX)
    }

    /**
     * Writes the summary beside the extract, stamped with the extract's identity (DAR-BE-418): its record count (the summary's
     * kept plus set-aside counts), byte size and SHA-256. No summary is written without one, so forExtract can answer for
     * exactly the file it was computed over. The extract must exist.
     */
    static void writeSummary(File extract, Map summary) {
        File target = keepFile(extract)
        long records = ((summary.get("keptCount") ?: 0L) as long) + ((summary.get("setAsideCount") ?: 0L) as long)
        Map stamped = new LinkedHashMap(summary)
        stamped.put(IDENTITY, identityOf(extract, records))
        File work = File.createTempFile("keep-", ".partial", extract.getParentFile())
        try {
            work.setText(JsonOutput.toJson(stamped), "UTF-8")
            Files.move(work.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            work.delete()
        }
    }

    private static final ObjectMapper FILTERED_MAPPER = new ObjectMapper()

    /**
     * True when the extract's own read filtered it. A file read that way never keeps in Spark when it is compared again (a judge
     * replay, a retried run handing back the side it landed): its records are already gone, and a zero-count Keep summary would
     * turn the conclude pass's "unknown" into "not found". Two signals, both written by the extractor at the read:
     * <ul>
     * <li>its metadata reports read-time configuredExclusions (top level or under filters, where the conclude pass reads them):
     * a read that applied the tenant's rules reported every rule, even one that matched nothing;</li>
     * <li>keepLineFields (the fields the side's built-in Keep lines read; Task 16e, review 16d-M6): no record carries any of
     * them. An extractor that leaves its built-ins to Spark writes the flag a line reads on the records it flags (Tasks 17-20
     * introduced every such flag), and one that dropped them at the read never wrote it. This catches a capture whose read
     * applied only its built-in drops, which reports no configuredExclusions. Pass the fields only for a side with no tenant
     * rules: such a side's capture that applied rules is told by the first signal, and a Spark-era file with no flagged record
     * would otherwise read as filtered and skip the tenant's rules. Where it does read as filtered, the built-in lines (field
     * equals a value) would have set nothing aside over it.</li>
     * </ul>
     * Records are streamed token by token; the metadata object's own keys are not records. A missing or unreadable extract also
     * answers true, so the side keeps today's read and the compare reports the problem.
     *
     * A Keep summary for this extract ({@code .keep.json}, final review m3; forExtract, DAR-BE-418) answers false before either
     * signal: only a Spark Keep writes one (a side with Spark rules), so Spark Keep ran over this file and its read did not filter it. Without this,
     * a retried file whose flags happen to be absent would read as filtered, skip Keep, and leave the earlier attempt's summary
     * and set-aside rows for the conclude pass to read against a compare that took every record.
     *
     * Package scope: every path asks KeepPlanSupport.landedFilteredAtRead (through effectiveSideKeep), which derives
     * keepLineFields itself, so no caller can ask the narrower question by forgetting them.
     */
    @PackageScope
    static boolean filteredAtRead(File extract, Collection<String> keepLineFields = null) {
        if (extract == null || !extract.isFile()) return true
        if (forExtract(extract) != null) return false
        Set<String> flags = keepLineFields ? new HashSet<String>(keepLineFields) : Collections.<String>emptySet()
        try {
            JsonParser parser = FILTERED_MAPPER.getFactory().createParser(extract)
            try {
                if (parser.nextToken() != JsonToken.START_OBJECT) return true
                boolean flagged = false
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String name = parser.currentName()
                    parser.nextToken()
                    if (name == "metadata" && parser.currentToken() == JsonToken.START_OBJECT) {
                        Map metadata = FILTERED_MAPPER.readValue(parser, Map)
                        Object nested = metadata.get("filters") instanceof Map ? ((Map) metadata.get("filters")).get("configuredExclusions") : null
                        if ([metadata.get("configuredExclusions"), nested].any { it instanceof List && !((List) it).isEmpty() }) return true
                        if (flags.isEmpty()) return false
                    } else if (!flags.isEmpty() && !flagged && parser.currentToken().isStructStart()) {
                        flagged = carriesField(parser, flags)
                    } else {
                        parser.skipChildren()
                    }
                }
                return !flags.isEmpty() && !flagged
            } finally {
                parser.close()
            }
        } catch (IOException ignored) {
            return true
        }
    }

    /** Whether the structure the parser is at holds a key named in fields, at any depth; the parser ends past the structure. */
    private static boolean carriesField(JsonParser parser, Set<String> fields) {
        int depth = 1
        boolean found = false
        while (depth > 0) {
            JsonToken token = parser.nextToken()
            if (token == null) throw new IOException("The extract ends inside a structure.")
            if (token.isStructStart()) depth++
            else if (token.isStructEnd()) depth--
            // trimmed, as JsonRecordLines reads a record's keys for Keep
            else if (token == JsonToken.FIELD_NAME && fields.contains(parser.currentName().trim())) {
                found = true
                break
            }
        }
        // past the rest of the structure: close every level still open
        while (found && depth > 0) {
            JsonToken token = parser.nextToken()
            if (token == null) throw new IOException("The extract ends inside a structure.")
            if (token.isStructStart()) parser.skipChildren()
            else if (token.isStructEnd()) depth--
        }
        return found
    }

    /** The identity a summary records for the extract it describes: its record count, byte size and SHA-256 (streamed). */
    static Map identityOf(File extract, long records) {
        return [records: records, bytes: extract.length(), sha256: ExtractFingerprint.of(extract)]
    }

    /**
     * DAR-BE-418. The Keep summary beside the extract, only while the extract is the file it was computed over (same byte size,
     * same SHA-256); null when there is none or it describes another extract (one read again under the same name), which is
     * logged. A summary with no identity (written before DAR-BE-418, darpan 3.6.1) is stale too: it was accepted for one
     * release only (Aditi 2026-11-29 10:04) and is ignored since 3.8.0.
     */
    static Map forExtract(File extract) {
        if (extract == null) return null
        File file = keepFile(extract)
        Map summary = summaryAsWritten(extract)
        if (summary == null) return null
        Map identity = summary.get(IDENTITY) as Map
        if (identity == null) {
            logger.warn("Keep artifact {} records no extract identity: ignored as stale, so every record of {} reads as kept", file.name, extract.name)
            return null
        }
        if (!extract.isFile()) return null
        long bytes = extract.length()
        if (bytes != ((identity.get("bytes") ?: -1L) as long) || ExtractFingerprint.of(extract) != identity.get("sha256")) {
            logger.warn("Keep artifact {} describes another extract than {} (size or content differs): ignored, so every record reads as kept",
                    file.name, extract.name)
            return null
        }
        return summary
    }

    /**
     * The summary file as written, whether or not it still describes the extract; null when there is none. Only for what is not
     * about the extract's records: KeepStepSupport.extractorSideFileMark. Every other read asks forExtract.
     */
    @PackageScope
    static Map summaryAsWritten(File extract) {
        File file = keepFile(extract)
        return file.isFile() ? (Map) new JsonSlurper().parse(file, "UTF-8") : null
    }

    /**
     * Streams the rows out; no row and no file when nothing was set aside (a stale file is removed). The readers walk
     * this file with one cursor, so rows must be strictly ascending: callers sort first (a Spark Dataset is not ordered
     * after a shuffle). A row that is not greater than the one before it throws IllegalArgumentException naming it,
     * and nothing is left behind.
     */
    static void writeRows(File extract, Iterator<List> rowAndRuleId) {
        File target = rowsFile(extract)
        File work = File.createTempFile("set-aside-", ".partial", extract.getParentFile())
        boolean any = false
        long previous = -1
        try {
            work.withWriter("UTF-8") { Writer out ->
                while (rowAndRuleId.hasNext()) {
                    List entry = rowAndRuleId.next()
                    long row = ((Number) entry[0]).longValue()
                    if (any && row <= previous) {
                        throw new IllegalArgumentException("Set-aside rows must be strictly ascending: row ${row} follows row ${previous}.")
                    }
                    previous = row
                    out.write("${entry[0]}\t${entry[1]}\n".toString())
                    any = true
                }
            }
            if (any) Files.move(work.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            else target.delete()
        } finally {
            work.delete()
        }
    }

    /**
     * Calls visit(record) for every record the Keep did not set aside; returns the extract's other top-level fields. With no Keep
     * artifact for this extract (forExtract) every record is visited. A set-aside row past the extract's last record throws once
     * every record has been read (pastLastRecord).
     */
    static Map forEachKeptRecord(File extract, Closure visit) {
        RowReader aside = forExtract(extract) != null ? rowIds(extract) : new RowReader(null)
        try {
            long nextAside = -1
            if (aside.hasNext()) nextAside = Long.parseLong(aside.next().split("\t", 2)[0])
            long row = 0
            Map others = forEachExtractRecord(extract) { Map record ->
                if (row == nextAside) {
                    nextAside = aside.hasNext() ? Long.parseLong(aside.next().split("\t", 2)[0]) : -1
                } else {
                    visit.call(record)
                }
                row++
            }
            if (nextAside >= 0) throw pastLastRecord(extract, nextAside, row)
            return others
        } finally {
            aside.close()
        }
    }

    /**
     * Calls visit(record, ruleId) for every set-aside record, in row order; none with no Keep artifact for this extract
     * (forExtract). A row past the last record throws (pastLastRecord).
     */
    static void forEachSetAsideRecord(File extract, Closure visit) {
        RowReader aside = forExtract(extract) != null ? rowIds(extract) : new RowReader(null)
        try {
            if (!aside.hasNext()) return
            String[] next = aside.next().split("\t", 2)
            long row = 0
            forEachExtractRecord(extract) { Map record ->
                if (next != null && row == Long.parseLong(next[0])) {
                    visit.call(record, next[1])
                    next = aside.hasNext() ? aside.next().split("\t", 2) : null
                }
                row++
            }
            if (next != null) throw pastLastRecord(extract, Long.parseLong(next[0]), row)
        } finally {
            aside.close()
        }
    }

    /**
     * DAR-OPS-029 S05 (OC10). Rows are written from this extract's own records, so one past its last record means the rows file
     * was written for another extract. Which records it sets aside here would be a guess, so the read fails loudly instead of
     * skipping whatever records the numbers land on. Since DAR-BE-418 only a summary matching the extract lets rows be read, but
     * the rows and the summary are two writes (rows first): a Keep that dies between them over a re-read extract, followed by a
     * read that lands the earlier bytes again, leaves a matching summary beside the newer extract's rows. Kept for that.
     */
    private static IllegalStateException pastLastRecord(File extract, long row, long records) {
        return new IllegalStateException(("Keep's set-aside rows for ${extract.name} name row ${row}, but the extract has ${records} " +
                "records: the rows were written for another extract.").toString())
    }

    /**
     * DAR-BE-400b (Aditi 2026-11-29, Q3): an extract's records, one at a time. A record document goes through JsonRecordStream;
     * an uploaded CSV (".csv") is read as the compare reads it (ReconciliationServices.readCsvDataset: the header row names the
     * fields, a quoted cell may span lines, an empty cell reads ""), one row in memory at a time. Returns the extract's other
     * top-level fields; a CSV has none.
     */
    static Map forEachExtractRecord(File extract, Closure visit) {
        if (!extract.name.toLowerCase().endsWith(".csv")) return JsonRecordStream.forEachRecord(extract, "records", visit)
        extract.withReader("UTF-8") { Reader reader ->
            CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).setAllowMissingColumnNames(true).build().parse(reader)
            try {
                // a byte-order mark stuck to the first header would rename the first field
                List<String> names = parser.headerNames.withIndex().collect { String name, int i -> i == 0 ? name.replaceFirst("^\uFEFF", "") : name }
                for (CSVRecord row : parser) {
                    Map<String, Object> record = new LinkedHashMap<String, Object>()
                    names.eachWithIndex { String name, int i -> record.put(name, i < row.size() ? (row.get(i) ?: "") : "") }
                    visit.call(record)
                }
            } finally {
                parser.close()
            }
        }
        return [:]
    }

    /** The rows file's lines, lazily; empty when there is none. Callers close it in a finally. */
    private static RowReader rowIds(File extract) {
        File rows = rowsFile(extract)
        return new RowReader(rows.isFile() ? rows.newReader("UTF-8") : null)
    }

    /** Test seam: rows readers opened and not yet closed. */
    @PackageScope
    static final AtomicInteger OPEN_ROW_READERS = new AtomicInteger()

    /** DAR-OPS-026: zeroes the open row-reader count. Test-only. */
    static void resetForTests() { OPEN_ROW_READERS.set(0) }

    @PackageScope
    static class RowReader implements Closeable {
        private final BufferedReader reader
        private String line
        private boolean closed

        RowReader(BufferedReader reader) {
            this.reader = reader
            if (reader == null) return
            OPEN_ROW_READERS.incrementAndGet()
            try {
                this.line = advance()
            } catch (Throwable failure) {
                close()
                throw failure
            }
        }

        private String advance() {
            if (reader == null) return null
            String next = reader.readLine()
            while (next != null && next.isEmpty()) next = reader.readLine()
            return next
        }

        boolean hasNext() { return line != null }

        String next() {
            String current = line
            line = advance()
            return current
        }

        void close() {
            if (reader == null || closed) return
            closed = true
            OPEN_ROW_READERS.decrementAndGet()
            reader.close()
        }
    }

    private static String baseName(File extract) {
        String name = extract.getName()
        return name.toLowerCase(Locale.ROOT).endsWith(".json") ? name.substring(0, name.length() - ".json".length()) : name
    }
}
