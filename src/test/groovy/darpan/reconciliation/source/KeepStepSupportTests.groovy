package darpan.reconciliation.source

import darpan.reconciliation.conclusion.ExcludedRecordsSidecar
import darpan.reconciliation.core.JsonRecordLines
import darpan.reconciliation.core.ReconciliationServices
import groovy.json.JsonOutput
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.Row
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.types.StructType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.moqui.context.ExecutionContext
import org.moqui.context.ResourceFacade

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-318 (plan 3b-2b, Task 10). Keep at ingest: Spark splits a side's records into kept and set aside, and the set-aside
 * artifact is written beside the extract. Made-up system (ACME), hand-built rules in the KeepRules shape. No Moqui: the
 * ExecutionContext is a stub that resolves locations as plain paths.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KeepStepSupportTests {

    private SparkSession spark = SparkSession.builder()
            .appName("keep-step-support")
            .master("local[1]")
            .config("spark.ui.enabled", "false")
            .config("spark.sql.ansi.enabled", "true")
            .getOrCreate()

    private final ExecutionContext ec = [getResource: { ->
        [getLocationReference: { String location -> null }] as ResourceFacade
    }] as ExecutionContext

    @TempDir
    File dir

    @AfterAll
    void stopSpark() {
        spark?.stop()
    }

    // --- fixtures ---

    private static final List<Map> ID_SPECS = [[idExpr: '$.records[*].id', idNormalizer: null]]

    /** Six records: two kept, one set aside by each tenant reason and one by the built-in. */
    private static List<Map> sixRecords() {
        return [[id: "1", status: "open", channel: "web", lineType: "A", amount: 10],
                [id: "2", status: "Cancelled", channel: "web", amount: 20],
                [id: "3", status: "open", amount: 30],
                [id: "4", status: "open", channel: "pos", amount: 40],
                [id: "5", status: "open", channel: "web", lineType: "X", amount: 50],
                [id: " 6 ", status: "open", channel: "WEB ", amount: 60]].collect { it + [region: "zz-1"] }
    }

    private static Map cmp(String field, String op, List<String> values, Map over = [:]) {
        return [kind: "compare", field: field, text: "GROOVY", op: op, values: values, valueKind: "TEXT", fold: "A_UPPER"] + over
    }

    /** Built-in first, then the tenant's rules as SourceFilterSupport.toKeepRules states them (operator and values carried). */
    private static List<Map> rules() {
        return [[id: "BUILT_IN:1", sequenceNum: 1, label: "Acme payment lines", source: "BUILT_IN",
                 tests: [[test: cmp("lineType", "EQ", ["X"], [text: "FACT", fold: "NONE"]), reason: "BUILT_IN"]]],
                [id: "A:1", sequenceNum: 1, label: "status", source: "TENANT", operator: "EXCLUDE_IN", values: ["cancelled"],
                 tests: [[test: cmp("status", "IN", ["cancelled"]), reason: "VALUE"]]],
                [id: "A:2", sequenceNum: 2, label: "channel", source: "TENANT", operator: "INCLUDE_IN", values: ["web"],
                 tests: [[test: cmp("channel", "IS_NULL", null), reason: "FIELD_ABSENT"],
                         [test: cmp("channel", "NOT_IN", ["web"]), reason: "VALUE"]]],
                [id: "A:3", sequenceNum: 3, label: "region", source: "TENANT", operator: "INCLUDE_PREFIX", values: ["zz"],
                 tests: [[test: cmp("region", "IS_NULL", null), reason: "FIELD_ABSENT"],
                         [test: [kind: "not", of: cmp("region", "STARTS_WITH_ANY", ["zz"])], reason: "VALUE"]]]]
    }

    private static Map sideKeep(List<Map> rules, boolean writeSidecar = false) {
        return [placement: KeepPlanSupport.SPARK, readFilters: [], rules: rules, writeSidecar: writeSidecar,
                fields: KeepRules.fields(rules)]
    }

    private File extract(List records, String name = "acme-orders.json", File folder = dir) {
        folder.mkdirs()
        File file = new File(folder, name)
        file.setText(JsonOutput.toJson([metadata: [system: "ACME"], records: records]), "UTF-8")
        return file
    }

    private Map ingest(File file, Map keep, List<Map> idSpecs = ID_SPECS) {
        return ReconciliationServices.ingestFile(ec, spark, file.absolutePath, "JSON", idSpecs, true, "File 1 (ACME)", [], null, keep)
    }

    private static List<String> ids(Object df) {
        return ((Dataset) df).collectAsList().collect { Row row -> row.getAs("compare_id") as String }.sort()
    }

    private static List<String> rowLines(File file) {
        File rows = KeepArtifacts.rowsFile(file)
        return rows.isFile() ? rows.readLines("UTF-8").findAll { it } : null
    }

    private static File sidecarOf(File file) {
        return new File(file.parentFile, ExcludedRecordsSidecar.fileNameFor(file.name))
    }

    // --- tests ---

    @Test
    void keptAndAsideSplitAndTheSummaryCounts() {
        File file = extract(sixRecords())
        Map out = ingest(file, sideKeep(rules()))

        assertEquals(["1", "6"], ids(out.idDf))
        assertEquals(2L, ((Dataset) out.dataDf).count())
        assertEquals(["2", "3", "4", "5"], ids(out.asideIdDf))
        assertEquals(["1\tA:1", "2\tA:2", "3\tA:2", "4\tBUILT_IN:1"], rowLines(file))

        Map summary = KeepArtifacts.forExtract(file)
        // DAR-BE-418: the file is the reported summary plus the extract's identity, which the run's result never carries
        assertFalse(out.keepSummary.containsKey(KeepArtifacts.IDENTITY))
        assertEquals(JsonOutput.toJson(out.keepSummary), JsonOutput.toJson(summary.findAll { k, v -> k != KeepArtifacts.IDENTITY }))
        assertEquals("acme-orders.json", summary.sourceFileName)
        // DAR-BE-418: the summary records the extract it was computed over: every record, kept or set aside
        Map identity = summary.get(KeepArtifacts.IDENTITY) as Map
        assertEquals([6L, file.length(), ExtractFingerprint.of(file)], [identity.records as long, identity.bytes as long, identity.sha256])
        assertEquals([[id: "BUILT_IN:1", sequenceNum: 1, label: "Acme payment lines", source: "BUILT_IN"],
                      [id: "A:1", sequenceNum: 1, label: "status", source: "TENANT"],
                      [id: "A:2", sequenceNum: 2, label: "channel", source: "TENANT"],
                      [id: "A:3", sequenceNum: 3, label: "region", source: "TENANT"]], summary.rules)
        // every tenant rule, zero counts included, in SourceFilterSupport.applyToRecords' shape; built-ins never appear there
        assertEquals([[sequenceNum: 1, fieldExpression: "status", operator: "EXCLUDE_IN", values: ["cancelled"], excludedCount: 1, fieldAbsentCount: 0],
                      [sequenceNum: 2, fieldExpression: "channel", operator: "INCLUDE_IN", values: ["web"], excludedCount: 1, fieldAbsentCount: 1],
                      [sequenceNum: 3, fieldExpression: "region", operator: "INCLUDE_PREFIX", values: ["zz"], excludedCount: 0, fieldAbsentCount: 0]],
                summary.configuredExclusions)
        assertEquals([[sequenceNum: 1, label: "Acme payment lines", setAsideCount: 1]], summary.builtIn)
        assertEquals(2, summary.keptCount)
        assertEquals(4, summary.setAsideCount)
        assertEquals(1, ((List) out.persisted).size())
    }

    /**
     * DAR-OPS-029 S05, conservation over a mixed corpus (blank, padded, case-varied and missing values, and non-object entries,
     * which take no row). Every record is kept or set aside by exactly one rule: the summary's kept and set-aside counts add up
     * to the records, the per-rule counts add up to the set-aside count, the rows file holds one line per set-aside record, and
     * the two readers visit exactly those records, disjointly. Which records are kept is checked against SourceFilterSupport.evaluate
     * and the built-in's own test (lineType exactly X), the first rule that holds owning the record.
     */
    @Test
    void everyRecordIsKeptOrSetAsideByExactlyOneRuleAndTheCountsAddUp() {
        List<String> statuses = ["open", "Cancelled", " cancelled ", "", null, "void"]
        List<String> channels = ["web", "WEB ", "pos", "", null]
        List<String> lineTypes = ["A", "X", "x", null]
        List<String> regions = ["zz-1", "ZZ9", "aa", "", null]
        List<Map> records = []
        int n = 0
        statuses.each { s -> channels.each { c -> lineTypes.each { l -> regions.each { r ->
            Map record = [id: "R${n++}".toString(), amount: n]
            [status: s, channel: c, lineType: l, region: r].each { k, v -> if (v != null) record.put(k, v) }
            records.add(record)
        } } } }
        List mixed = []
        records.eachWithIndex { Map record, int i -> mixed.add(record); if (i % 97 == 0) mixed.addAll([7, "x", null]) }
        List<Map<String, Object>> parsed = SourceFilterSupport.parseRules([
                [sequenceNum: 1, fieldExpression: "status", operator: "EXCLUDE_IN", filterValues: "cancelled, void"],
                [sequenceNum: 2, fieldExpression: "channel", operator: "INCLUDE_IN", filterValues: "web"],
                [sequenceNum: 3, fieldExpression: "region", operator: "INCLUDE_PREFIX", filterValues: "zz"]])
        File file = extract(mixed)

        Map out = ingest(file, sideKeep([rules()[0]] + SourceFilterSupport.toKeepRules(parsed)))

        Map summary = KeepArtifacts.forExtract(file)
        long kept = summary.keptCount as long
        long aside = summary.setAsideCount as long
        assertEquals(records.size() as long, kept + aside)
        long perRule = ((List<Map>) summary.configuredExclusions).sum { (it.excludedCount as long) + (it.fieldAbsentCount as long) } as long
        perRule += ((List<Map>) summary.builtIn).sum { it.setAsideCount as long } as long
        assertEquals(aside, perRule)
        assertEquals(aside, rowLines(file).size() as long)

        List<String> keptIds = []
        List<String> asideIds = []
        KeepArtifacts.forEachKeptRecord(file) { Map r -> keptIds.add(r.id as String) }
        KeepArtifacts.forEachSetAsideRecord(file) { Map r, String ruleId -> asideIds.add(r.id as String) }
        assertEquals(kept, keptIds.size() as long)
        assertEquals(aside, asideIds.size() as long)
        assertEquals(records*.id.sort(), (keptIds + asideIds).sort())

        List<String> expected = records.findAll { Map r -> r.lineType != "X" && SourceFilterSupport.evaluate(r, parsed) == null }*.id
        assertEquals(expected.sort(), keptIds.sort())
        assertEquals(expected.sort(), ids(out.idDf))
        assertTrue(0 < kept && 0 < aside, "the corpus exercises both outcomes")
    }

    @Test
    void configuredExclusionsAreWhatApplyToRecordsReportsForTheSameFilters() {
        List<Map<String, Object>> parsed = SourceFilterSupport.parseRules([
                [sequenceNum: 1, fieldExpression: "status", operator: "EXCLUDE_IN", filterValues: "cancelled, void"],
                [sequenceNum: 2, fieldExpression: "channel", operator: "INCLUDE_IN", filterValues: "web"],
                [sequenceNum: 3, fieldExpression: "region", operator: "INCLUDE_PREFIX", filterValues: "zz"]])
        File file = extract(sixRecords())
        ingest(file, sideKeep(SourceFilterSupport.toKeepRules(parsed)))

        Map today = SourceFilterSupport.applyToRecords(sixRecords(), parsed)
        ExcludedRecordsSidecar.discard((Map) today.excludedCollector)
        assertEquals(JsonOutput.toJson(today.configuredExclusions), JsonOutput.toJson(KeepArtifacts.forExtract(file).configuredExclusions))
    }

    @Test
    void aSideWithNoTenantRulesStillWritesConfiguredExclusionsAsAnEmptyList() {
        File file = extract(sixRecords())
        ingest(file, sideKeep([rules()[0]]))

        Map summary = KeepArtifacts.forExtract(file)
        assertTrue(summary.containsKey("configuredExclusions"))
        assertEquals([], summary.configuredExclusions)
        assertEquals(1, summary.setAsideCount)
    }

    @Test
    void nothingSetAsideWritesNoRowsAndNoSideFile() {
        File file = extract([[id: "1", status: "open", channel: "web", region: "zz"], [id: "2", status: "open", channel: "Web", region: "ZZ9"]])
        Map out = ingest(file, sideKeep(rules(), true))

        assertEquals(["1", "2"], ids(out.idDf))
        assertEquals([], ids(out.asideIdDf))
        assertNull(rowLines(file))
        assertFalse(sidecarOf(file).exists())
        Map summary = KeepArtifacts.forExtract(file)
        assertEquals(2, summary.keptCount)
        assertEquals(0, summary.setAsideCount)
        assertEquals([0, 0, 0], summary.configuredExclusions*.excludedCount)
        assertEquals([0, 0, 0], summary.configuredExclusions*.fieldAbsentCount)
    }

    @Test
    void everyRecordSetAsideIsInTheSideFileHoweverManyThereAre() {
        int aside = 50_001
        List<Map> records = [[id: "k0", status: "open"]]
        for (int i = 0; i < aside; i++) records.add([id: "c${i}".toString(), status: "cancelled"])
        records.add([id: "k1", status: "open"])
        File file = extract(records)
        List<Map> tenantOnly = [rules()[1]]

        Map out = ingest(file, sideKeep(tenantOnly, true))

        assertEquals(["k0", "k1"], ids(out.idDf))
        assertEquals(aside, rowLines(file).size())
        Map sidecar = new groovy.json.JsonSlurper().parse(sidecarOf(file), "UTF-8") as Map
        assertEquals(false, sidecar.truncated)
        assertEquals(aside, sidecar.total)
        assertEquals(aside, ((List) sidecar.records).size())
        assertEquals("1:status", ((List<Map>) sidecar.records)[0]._excludedBy)
        assertEquals("c0", ((List<Map>) sidecar.records)[0].id)
        assertEquals(aside, KeepArtifacts.forExtract(file).setAsideCount)
    }

    @Test
    void theSideFileIsWrittenOnlyWhenTheConnectorSaysY() {
        File without = extract(sixRecords(), "acme-orders.json", new File(dir, "n"))
        ingest(without, sideKeep(rules(), false))
        // the summary and rows are always written; the side file is today's per-connector behaviour
        assertFalse(sidecarOf(without).exists())
        assertTrue(KeepArtifacts.keepFile(without).isFile())
        assertEquals(4, rowLines(without).size())

        File with = extract(sixRecords(), "acme-orders.json", new File(dir, "y"))
        ingest(with, sideKeep(rules(), true))
        Map sidecar = ExcludedRecordsSidecar.read(with)
        // today's shape, found by name as the conclude pass finds it
        assertEquals(["sourceFileName", "truncated", "total", "records"], (new groovy.json.JsonSlurper().parse(sidecarOf(with), "UTF-8") as Map).keySet() as List)
        assertEquals(true, sidecar.present)
        assertEquals(false, sidecar.truncated)
        assertEquals(["2", "3", "4", "5"], ((List<Map>) sidecar.records)*.id)
        assertEquals(["1:status", "2:channel", "2:channel", "1:Acme payment lines"], ((List<Map>) sidecar.records)*._excludedBy)
    }

    private static final String UNKEYED = "9:Unkeyed payment lines"

    /** A side file as an extractor that still drops records writes it: records the extract does not hold. */
    private static File extractorSideFile(File file, boolean truncated = false, Integer total = null) {
        File side = sidecarOf(file)
        side.setText('{"sourceFileName":"acme-orders.json","truncated":' + truncated + ',"total":' + (total ?: 2) + ',"records":[' +
                '{"id":"x1","amount":24.00,"_excludedBy":"' + UNKEYED + '"},{"id":"x2","amount":1.0E+7,"_excludedBy":"' + UNKEYED + '"}]}', "UTF-8")
        return side
    }

    @Test
    void anExtractorSideFileKeepsItsRecordsAndGainsSparksSetAsides() {
        File file = extract(sixRecords())
        File side = extractorSideFile(file)

        ingest(file, sideKeep(rules(), true))

        Map sidecar = new groovy.json.JsonSlurper().parse(side, "UTF-8") as Map
        assertEquals(["x1", "x2", "2", "3", "4", "5"], ((List<Map>) sidecar.records)*.id)
        assertEquals([UNKEYED, UNKEYED, "1:status", "2:channel", "2:channel", "1:Acme payment lines"], ((List<Map>) sidecar.records)*._excludedBy)
        assertEquals(6, sidecar.total)
        assertEquals(false, sidecar.truncated)
        // the extractor's records are copied as written, numbers included
        assertTrue(side.getText("UTF-8").contains('"amount":24.00') && side.getText("UTF-8").contains('"amount":1.0E+7'), side.getText("UTF-8"))
        assertEquals([total: 2, kept: 2, truncated: false], KeepArtifacts.forExtract(file).get(KeepStepSupport.EXTRACTOR_SIDE_FILE))
    }

    @Test
    void reRunningKeepOverItsOwnOutputDoublesNothing() {
        File file = extract(sixRecords())
        File side = extractorSideFile(file)
        ingest(file, sideKeep(rules(), true))
        String once = side.getText("UTF-8")

        // keptValues then ingest (one run), then a replay: each pass takes back only the extractor's part
        KeepStepSupport.keptValues(ec, file, sideKeep(rules(), true), "id")
        ingest(file, sideKeep(rules(), true))
        assertEquals(once, side.getText("UTF-8"))

        // a pass that now sets nothing aside puts the extractor's file back as it was
        List<Map> never = [[id: "A:1", sequenceNum: 1, label: "status", source: "TENANT", operator: "EXCLUDE_IN", values: ["nope"],
                            tests: [[test: cmp("status", "IN", ["nope"]), reason: "VALUE"]]]]
        ingest(file, sideKeep(never, true))
        Map sidecar = new groovy.json.JsonSlurper().parse(side, "UTF-8") as Map
        assertEquals(["x1", "x2"], ((List<Map>) sidecar.records)*.id)
        assertEquals(2, sidecar.total)
        assertFalse(KeepArtifacts.forExtract(file).containsKey(KeepStepSupport.EXTRACTOR_SIDE_FILE))
        assertTrue(side.getText("UTF-8").contains('"amount":24.00'))
    }

    @Test
    void aSideFileOnlyKeepWroteIsRewrittenNotDoubled() {
        File file = extract(sixRecords())
        ingest(file, sideKeep(rules(), true))
        String once = sidecarOf(file).getText("UTF-8")
        ingest(file, sideKeep(rules(), true))

        assertEquals(once, sidecarOf(file).getText("UTF-8"))
        assertEquals(4, (ExcludedRecordsSidecar.read(file).records as List).size())
        assertEquals([total: 0, kept: 0, truncated: false], KeepArtifacts.forExtract(file).get(KeepStepSupport.EXTRACTOR_SIDE_FILE))

        List<Map> never = [[id: "A:1", sequenceNum: 1, label: "status", source: "TENANT", operator: "EXCLUDE_IN", values: ["nope"],
                            tests: [[test: cmp("status", "IN", ["nope"]), reason: "VALUE"]]]]
        ingest(file, sideKeep(never, true))
        assertFalse(sidecarOf(file).exists(), "nothing set aside now and no extractor part: no side file")
    }

    /**
     * DAR-OPS-029 S05, OC36 (QA 8a). A landed extract Spark kept once, compared again by a pass that runs no Keep (its plan now has
     * no rules, or its extract filters at the read again), took every record: the old artifact must not make the conclude pass skip
     * records the compare took. forgetKeep removes the summary and the rows, and puts the side file back as the extractor wrote it
     * (removing a side file only Keep wrote). Over an extract Keep never ran on it changes nothing; twice is the same as once.
     */
    @Test
    void forgetKeepPutsTheExtractBackAsItsReadLeftIt() {
        File file = extract(sixRecords(), "acme-orders.json", new File(dir, "extractor"))
        File side = extractorSideFile(file)
        String extractorText = side.getText("UTF-8")
        ingest(file, sideKeep(rules(), true))
        assertTrue(KeepArtifacts.keepFile(file).isFile() && KeepArtifacts.rowsFile(file).isFile(), "test precondition")

        KeepStepSupport.forgetKeep(file)
        KeepStepSupport.forgetKeep(file)

        assertFalse(KeepArtifacts.keepFile(file).exists())
        assertFalse(KeepArtifacts.rowsFile(file).exists())
        Map sidecar = new groovy.json.JsonSlurper().parse(side, "UTF-8") as Map
        assertEquals(["x1", "x2"], ((List<Map>) sidecar.records)*.id)
        assertEquals(2, sidecar.total)
        assertTrue(side.getText("UTF-8").contains('"amount":24.00') && side.getText("UTF-8").contains('"amount":1.0E+7'), side.getText("UTF-8"))
        List seen = []
        KeepArtifacts.forEachKeptRecord(file) { Map r -> seen.add(r.id) }
        assertEquals(6, seen.size(), "every record reads as kept again")

        File keepOnly = extract(sixRecords(), "acme-orders.json", new File(dir, "keep-only"))
        ingest(keepOnly, sideKeep(rules(), true))
        assertTrue(sidecarOf(keepOnly).isFile(), "test precondition")
        KeepStepSupport.forgetKeep(keepOnly)
        assertFalse(sidecarOf(keepOnly).exists(), "a side file only Keep wrote goes with it")

        File untouched = extract(sixRecords(), "acme-orders.json", new File(dir, "never-kept"))
        File untouchedSide = extractorSideFile(untouched)
        KeepStepSupport.forgetKeep(untouched)
        assertEquals(extractorText, untouchedSide.getText("UTF-8"))
        assertEquals(["acme-orders.excluded.json", "acme-orders.json"].sort(), untouched.parentFile.list().toList().sort())
    }

    /**
     * DRP-152. A re-read whose extractor set nothing aside now removes the last read's side file (ExcludedRecordsSidecar.writeBeside),
     * so the old Keep summary's EXTRACTOR_SIDE_FILE mark names a side file that is gone. forgetKeep must not throw on it, must not
     * conjure a side file, and still removes the summary and the rows.
     */
    @Test
    void forgetKeepOverAMarkWhoseSideFileAReReadRemoved() {
        File file = extract(sixRecords(), "acme-orders.json", new File(dir, "re-read"))
        File side = extractorSideFile(file)
        ingest(file, sideKeep(rules(), true))
        assertTrue(KeepStepSupport.extractorSideFileMark(file) != null && side.isFile(), "test precondition: a mark and its side file")
        assertTrue(side.delete(), "the re-read removed it")

        KeepStepSupport.forgetKeep(file)

        assertFalse(side.exists(), "no side file comes back")
        assertFalse(KeepArtifacts.keepFile(file).exists())
        assertFalse(KeepArtifacts.rowsFile(file).exists())
    }

    @Test
    void anExtractorFilesTruncationAndTotalCarryOver() {
        File file = extract(sixRecords())
        File side = extractorSideFile(file, true, 60000)

        ingest(file, sideKeep(rules(), true))

        Map sidecar = new groovy.json.JsonSlurper().parse(side, "UTF-8") as Map
        assertEquals(60004, sidecar.total)
        assertEquals(true, sidecar.truncated)
        assertEquals(6, ((List) sidecar.records).size())
        assertEquals([total: 60000, kept: 2, truncated: true], KeepArtifacts.forExtract(file).get(KeepStepSupport.EXTRACTOR_SIDE_FILE))
    }

    @Test
    void setAsideRecordsCarryEveryConclusionFieldOfTheSide() {
        // Aditi: set-aside records carry the projection kept ones do (key, check fields, conclusion fields, Keep fields).
        List<String> conclusionFields = ["orderName", "returnRef", "shipDate"]
        List<Map> records = sixRecords().collect { Map r -> r + [orderName: "#${r.id}".toString(), returnRef: "R-${r.id}".toString(), shipDate: "2026-11-0${r.amount.intdiv(10)}".toString()] }
        File file = extract(records)
        ingest(file, sideKeep(rules(), true))

        List<Map> aside = []
        KeepArtifacts.forEachSetAsideRecord(file) { Map record, String ruleId -> aside.add(record) }
        List<Map> sidecar = (List<Map>) ExcludedRecordsSidecar.read(file).records
        assertEquals(4, aside.size())
        assertEquals(4, sidecar.size())
        aside.each { Map record -> assertTrue(record.keySet().containsAll(conclusionFields), "set aside ${record.id} lacks a conclusion field") }
        sidecar.each { Map record -> assertTrue(record.keySet().containsAll(conclusionFields), "side file ${record.id} lacks a conclusion field") }
        // and exactly the extract's record: nothing Keep added, nothing dropped
        Map byId = records.collectEntries { [(it.id): it] }
        aside.each { Map record -> assertEquals(byId[record.id], record) }
        sidecar.each { Map record -> assertEquals(byId[record.id].keySet() + ["_excludedBy"] as Set, record.keySet()) }
    }

    @Test
    void injectedColumnsNeverReachTheDataFrame() {
        File file = extract(sixRecords())
        Map out = ingest(file, sideKeep(rules()))

        assertEquals(["compare_id"], ((Dataset) out.idDf).columns() as List)
        assertEquals(["compare_id"], ((Dataset) out.asideIdDf).columns() as List)
        StructType data = (StructType) ((Dataset) out.dataDf).schema().apply("data").dataType()
        assertEquals(["amount", "channel", "id", "lineType", "region", "status"], data.fieldNames() as List)

        File plain = extract(sixRecords(), "acme-orders.json", new File(dir, "plain"))
        Map today = ingest(plain, null)
        assertEquals(((Dataset) today.dataDf).schema(), ((Dataset) out.dataDf).schema())

        // apply's own frames drop the injected, row and reason columns too
        Map applied = KeepStepSupport.apply(linesFrame(file, rules()), sideKeep(rules()), file)
        [applied.kept, applied.aside].each { Object df ->
            assertTrue(((Dataset) df).columns().every { String c -> !c.startsWith("_darpan") }, "${((Dataset) df).columns()}")
        }
        ((List<Dataset>) applied.persisted).each { it.unpersist() }
    }

    @Test
    void setAsideRowsAreWrittenInRowOrderAfterAShuffle() {
        List<Map> records = (0..<200).collect { int i -> [id: "r${i}".toString(), status: i % 3 == 0 ? "cancelled" : "open"] }
        File file = extract(records)
        List<Map> tenantOnly = [rules()[1]]
        Dataset shuffled = linesFrame(file, tenantOnly).repartition(4)

        Map applied = KeepStepSupport.apply(shuffled, sideKeep(tenantOnly), file)

        assertEquals((0..<200).findAll { it % 3 == 0 }.collect { "${it}\tA:1".toString() }, rowLines(file))
        ((List<Dataset>) applied.persisted).each { it.unpersist() }
    }

    @Test
    void rulesThatNameNoFieldStillNumberTheirRows() {
        // a decision whose lines were all judged on the driver: a constant, no Keep text column
        List<Map> constant = [[id: "B:R1", sequenceNum: 1, label: "Everything", source: "BUILT_IN",
                               tests: [[test: [kind: "const", holds: true], reason: "OUT_1"]]]]
        File file = extract([[id: "1"], [id: "2"], [id: "3"]])
        Map out = ingest(file, sideKeep(constant))

        assertEquals([], ids(out.idDf))
        assertEquals(["1", "2", "3"], ids(out.asideIdDf))
        assertEquals(["0\tB:R1", "1\tB:R1", "2\tB:R1"], rowLines(file))
        assertEquals([], KeepArtifacts.forExtract(file).configuredExclusions)
    }

    @Test
    void noKeepIsTodaysIngest() {
        File file = extract(sixRecords())
        Map today = ReconciliationServices.ingestFile(ec, spark, file.absolutePath, "JSON", ID_SPECS, true, "File 1 (ACME)", [], null)
        List<Map> notSpark = [null,
                              [placement: KeepPlanSupport.NONE, readFilters: [], rules: [], writeSidecar: false, fields: [] as Set],
                              [placement: KeepPlanSupport.READ, readFilters: [[sequenceNum: 1]], rules: [], writeSidecar: true, fields: ["status"] as Set],
                              sideKeep([], true)]
        notSpark.each { Map keep ->
            Map out = ingest(file, keep)
            assertEquals(["dataDf", "idDf"], (out.keySet() as List).sort(), "${keep?.placement}")
            assertEquals(ids(today.idDf), ids(out.idDf))
            assertEquals(((Dataset) today.dataDf).schema(), ((Dataset) out.dataDf).schema())
            assertEquals(((Dataset) today.dataDf).toJSON().collectAsList().sort(), ((Dataset) out.dataDf).toJSON().collectAsList().sort())
        }
        assertEquals(["1", "2", "3", "4", "5", "6"], ids(today.idDf))
        assertFalse(KeepArtifacts.keepFile(file).exists())
        assertFalse(KeepArtifacts.rowsFile(file).exists())
        assertFalse(sidecarOf(file).exists())
    }

    /**
     * DAR-BE-355: a bare key with no record root ("id", the shape the plan gate KeepPlanSupport.keyedOnRecords lets keep in
     * Spark) is read off each record of the records array, as "$.records[*].id" is. Dolls Kill R1 dead-lettered on 2026-11-23
     * and 24 because the gate passed this side and the ingest then read "id" off the document and failed the compare.
     */
    @Test
    void aBareKeyIsReadOffEachRecordAsTheGateReadsIt() {
        File file = extract(sixRecords())
        Map out = ingest(file, sideKeep(rules()), [[idExpr: 'id', idNormalizer: null]])

        assertEquals(["1", "6"], ids(out.idDf))
        assertEquals(["2", "3", "4", "5"], ids(out.asideIdDf))
        assertEquals(2, KeepArtifacts.forExtract(file).keptCount)
    }

    @Test
    void keepWithoutTheRecordsArrayFailsNamingTheSide() {
        File file = extract(sixRecords())
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException) {
            ingest(file, sideKeep(rules()), [[idExpr: '$.orders[*].id', idNormalizer: null]])
        }
        assertTrue(thrown.message.contains("File 1 (ACME)"), thrown.message)
        assertFalse(KeepArtifacts.keepFile(file).exists())
    }

    @Test
    void anExtractWithNoRecordsWritesAZeroSummary() {
        File file = extract([])
        Map out = ingest(file, sideKeep(rules(), true))

        assertEquals([], ids(out.idDf))
        assertEquals([], ids(out.asideIdDf))
        Map summary = KeepArtifacts.forExtract(file)
        assertEquals(0, summary.keptCount)
        assertEquals(0, summary.setAsideCount)
        assertEquals([1, 2, 3], summary.configuredExclusions*.sequenceNum)
        assertNull(rowLines(file))
        assertFalse(sidecarOf(file).exists())
    }

    @Test
    void aSetAsideRecordWithABlankKeyFieldDoesNotFailTheCompositeKeyCheck() {
        // it never reached the compare before Keep moved into Spark; only a kept record's blank key field fails the run
        List<Map> composite = [[idExpr: '$.records[*].id', idNormalizer: null], [idExpr: '$.records[*].sku', idNormalizer: null]]
        File file = extract([[id: "1", sku: "A", status: "open"], [id: "2", status: "cancelled"], [id: "3", sku: "C", status: "cancelled"]])
        Map out = ingest(file, sideKeep([rules()[1]]), composite)

        assertEquals(["1\u001FA"], ids(out.idDf))
        assertEquals(["3\u001FC"], ids(out.asideIdDf))
        assertEquals(["1\tA:1", "2\tA:1"], rowLines(file))
    }

    @Test
    void aFailedIngestReleasesItsPersistedFrame() {
        List<Map> composite = [[idExpr: '$.records[*].id', idNormalizer: null], [idExpr: '$.records[*].sku', idNormalizer: null]]
        File file = extract([[id: "1", sku: "A", status: "open"], [id: "2", status: "open"]])
        int before = spark.sparkContext().getPersistentRDDs().size()

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException) { ingest(file, sideKeep([rules()[1]]), composite) }

        assertTrue(thrown.message.contains("must all be present"), thrown.message)
        assertEquals(before, spark.sparkContext().getPersistentRDDs().size())
    }

    @Test
    void keptValuesSkipsSetAsideRecords() {
        File file = extract(sixRecords())
        assertEquals(["1", "6"], KeepStepSupport.keptValues(ec, file, sideKeep(rules()), "id") as List)
        assertEquals(["web", "WEB"], KeepStepSupport.keptValues(ec, file, sideKeep(rules()), "channel") as List)
        // no Keep: every record's value, trimmed, blanks skipped, each once in record order
        assertEquals(["1", "2", "3", "4", "5", "6"], KeepStepSupport.keptValues(ec, file, null, "id") as List)
        assertEquals(["open", "Cancelled"], KeepStepSupport.keptValues(ec, file, null, "status") as List)
    }

    /** The records file as ingest reads it, with the Keep text columns for these rules. */
    private Dataset linesFrame(File file, List<Map> rules) {
        List<Map> pathInfos = [[needsExplode: true, arrayPath: "records", fieldPath: "id"]]
        File lines = JsonRecordLines.forRecordArray(file.absolutePath, pathInfos, null, KeepStepSupport.injections(rules))
        return spark.read().json(lines.absolutePath)
    }
}
