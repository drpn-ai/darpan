package darpan.reconciliation.core

import groovy.json.JsonSlurper
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.Encoders
import org.apache.spark.sql.Row
import org.apache.spark.sql.SparkSession
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import reconciliation.rule.RuleDiffSupport

import static org.apache.spark.sql.functions.col
import static org.apache.spark.sql.functions.to_json
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertSame

/**
 * DAR-BE-439. A side whose duplicateKeyHandling is SUM:<fields> adds up the records under one key before the
 * repeated-key split, so a key a system splits across documents on purpose (Gorjana: a Happiness Guarantee return
 * with an exchange and a credit gets two NetSuite credit memos) is compared once, as their total.
 * Spark but no Moqui, so this lands in the fast unitTest pool.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DuplicateKeySumTests {

    private SparkSession spark

    @BeforeAll
    void setup() {
        spark = SparkSession.builder().appName("DuplicateKeySumTests").master("local[1]")
                .config("spark.ui.enabled", "false").getOrCreate()
    }

    @AfterAll
    void cleanup() { if (spark != null) spark.stop() }

    private Dataset rows(String... jsonLines) {
        return spark.read().json(spark.createDataset(jsonLines.toList(), Encoders.STRING()))
    }

    /** compare_id -> the record's data as a Map, one entry per record (a key held twice fails the size check). */
    private static Map<String, Map> byKey(Dataset df) {
        List<Row> all = df.select(col("compare_id"), to_json(col("data"))).collectAsList()
        Map<String, Map> out = all.collectEntries { Row r -> [(r.getString(0)): new JsonSlurper().parseText(r.getString(1)) as Map] }
        assertEquals(all.size(), out.size(), "one record per key")
        return out
    }

    /** The shape of RS_100206's FILE_2 on 2026-12-01 (return 640313: CM7698531 + CM7698533 = HotWax credit 222.60). */
    private Dataset memos() {
        rows('{"compare_id":"640313","data":{"returnId":"640313","tranId":"CM7698531","etailOrderId":"19037679845507","amount":"148.4","status":"Fully Applied"}}',
             '{"compare_id":"640313","data":{"returnId":"640313","tranId":"CM7698533","etailOrderId":"HG-640313","amount":"74.2","status":"Fully Applied"}}',
             '{"compare_id":"609667","data":{"returnId":"609667","tranId":"CM7684955","etailOrderId":"7107639902339","amount":"178.00","status":"Fully Applied"}}')
    }

    @Test
    void recordsUnderOneKeyBecomeOneRecordWithTheirTotal() {
        Map fold = CompareDatasetSupport.sumRepeatedKeys(memos(), ["amount"])
        Map<String, Map> folded = byKey((Dataset) fold.dataDf)
        assertEquals(["609667", "640313"], folded.keySet().sort())
        assertEquals("222.6", folded["640313"].amount)
        assertEquals("CM7698531, CM7698533", folded["640313"].tranId, "differing values are all kept, sorted")
        assertEquals("19037679845507, HG-640313", folded["640313"].etailOrderId)
        assertEquals("640313", folded["640313"].returnId, "an equal value stays as it is")
        assertEquals("Fully Applied", folded["640313"].status)
        assertEquals(1L, fold.foldedKeyCount)
        assertEquals([], fold.missingFields)
    }

    @Test
    void aKeyOnOneRecordIsLeftExactlyAsItWas() {
        Map<String, Map> folded = byKey((Dataset) CompareDatasetSupport.sumRepeatedKeys(memos(), ["amount"]).dataDf)
        assertEquals("178.00", folded["609667"].amount, "not re-formatted: only repeated keys are added up")
        assertEquals("CM7684955", folded["609667"].tranId)
    }

    @Test
    void afterTheSumNoKeyRepeats() {
        Dataset dataDf = (Dataset) CompareDatasetSupport.sumRepeatedKeys(memos(), ["amount"]).dataDf
        assertEquals(0L, CompareDatasetSupport.duplicateCompareIds(dataDf).count())
        Map split = RuleSetCompareScopeAdapter.splitDuplicateKeys([FILE_2: [dataDf: dataDf, idDf: dataDf.select("compare_id").distinct()]])
        assertEquals([:], split.duplicateKeyCountBySide, "no repeated-key warning")
    }

    @Test
    void aValueThatIsNotANumberIsLeftOutOfTheTotalWithoutFailingTheRun() {
        Dataset df = rows('{"compare_id":"K","data":{"amount":"10.5"}}',
                          '{"compare_id":"K","data":{"amount":"n/a"}}',
                          '{"compare_id":"K","data":{"amount":"-0.5"}}',
                          '{"compare_id":"J","data":{"amount":"x"}}',
                          '{"compare_id":"J","data":{"amount":null}}')
        Map<String, Map> folded = byKey((Dataset) CompareDatasetSupport.sumRepeatedKeys(df, ["amount"]).dataDf)
        assertEquals("10", folded.K.amount)
        assertNull(folded.J.amount, "no number under the key: no total")
    }

    @Test
    void aNumericFieldKeepsItsType() {
        Dataset df = rows('{"compare_id":"K","data":{"qty":2,"price":1.25}}',
                          '{"compare_id":"K","data":{"qty":3,"price":2.5}}')
        Map<String, Map> folded = byKey((Dataset) CompareDatasetSupport.sumRepeatedKeys(df, ["qty", "price"]).dataDf)
        assertEquals(5, folded.K.qty)
        assertEquals(new BigDecimal("3.75"), folded.K.price)
    }

    // DAR-BE-416: a JSON number reads as a double; adding doubles gave 148.4 + 74.2 = 222.60000000000002.
    private Object summedAmount(String a, String b) {
        Dataset df = rows('{"compare_id":"K","data":{"amount":' + a + '}}', '{"compare_id":"K","data":{"amount":' + b + '}}')
        return byKey((Dataset) CompareDatasetSupport.sumRepeatedKeys(df, ["amount"]).dataDf).K.amount
    }

    @Test
    void doublesAddUpExactlySoTheTotalEqualsTheOtherSide() {
        Object total = summedAmount("148.4", "74.2")
        assertEquals(new BigDecimal("222.6"), total)
        assertTrue(RuleDiffSupport.matchesOperator(total, "222.6", "="), "${total}")
    }

    @Test
    void aToleranceStillAppliesToASummedDouble() {
        // 0.30000000000000004 had 17 decimals: BoundedDecimal called it no number and the tolerance was skipped.
        Object total = summedAmount("0.1", "0.2")
        assertFalse(RuleDiffSupport.differsByAtLeast(total, "0.3", "0.01"), "${total}")
    }

    @Test
    void aWholeDoubleTotalIsWrittenAsBefore() {
        // A double field stays a double: a whole total reads 3.0, as it did before DAR-BE-416, and still equals 3.
        Dataset df = rows('{"compare_id":"K","data":{"amount":1.5}}', '{"compare_id":"K","data":{"amount":1.5}}')
        Dataset folded = (Dataset) CompareDatasetSupport.sumRepeatedKeys(df, ["amount"]).dataDf
        assertEquals('{"amount":3.0}', folded.select(to_json(col("data"))).collectAsList()[0].getString(0))
        assertTrue(RuleDiffSupport.matchesOperator(summedAmount("1.5", "1.5"), "3", "="))
    }

    @Test
    void aFieldTheSideDoesNotHoldIsNamedAndNothingIsFolded() {
        Dataset df = memos()
        Map fold = CompareDatasetSupport.sumRepeatedKeys(df, ["amount", "credit"])
        assertEquals(["credit"], fold.missingFields)
        assertSame(df, fold.dataDf, "the side goes on to the repeated-key split unchanged")
        assertEquals(0L, fold.foldedKeyCount)
    }

    @Test
    void theRunSumsOnlyTheSidesThatAskAndNamesAFieldASideLacks() {
        Dataset f1 = rows('{"compare_id":"640313","data":{"returnId":"640313","returnCredit":222.6}}',
                          '{"compare_id":"640313","data":{"returnId":"640313","returnCredit":1.0}}')
        List<String> warnings = []
        Map<String, Object> out = RuleSetCompareScopeAdapter.sumRepeatedKeySides(
                [FILE_1: [dataDf: f1, idDf: f1.select("compare_id").distinct()], FILE_2: [dataDf: memos(), idDf: memos().select("compare_id").distinct()]],
                [FILE_1: "FINDING", FILE_2: "SUM:amount"], [FILE_1: "S FILE_1 (HotWax)", FILE_2: "S FILE_2 (NetSuite)"], warnings)
        assertSame(f1, out.FILE_1.dataDf, "FINDING leaves the side to the repeated-key split")
        assertEquals("222.6", byKey((Dataset) out.FILE_2.dataDf)["640313"].amount)
        assertEquals(["609667", "640313"], ((Dataset) out.FILE_2.idDf).collectAsList().collect { Row r -> r.getString(0) }.sort())
        assertEquals([], warnings)

        out = RuleSetCompareScopeAdapter.sumRepeatedKeySides([FILE_2: [dataDf: memos(), idDf: memos().select("compare_id").distinct()]],
                [FILE_2: "SUM:credit"], [FILE_2: "S FILE_2 (NetSuite)"], warnings)
        assertEquals(3L, ((Dataset) out.FILE_2.dataDf).count(), "nothing summed")
        assertEquals(["S FILE_2 (NetSuite) has no field credit to add up; its repeated keys are reported as duplicates."], warnings)
    }

    @Test
    void theHandlingNamesTheFieldsToAddUp() {
        assertEquals(["amount"], RepeatedKeyHandling.sumFields("SUM:amount"))
        assertEquals(["amount", "taxAmount"], RepeatedKeyHandling.sumFields("sum: amount , taxAmount"))
        assertNull(RepeatedKeyHandling.sumFields("FINDING"))
        assertNull(RepeatedKeyHandling.sumFields(null))
    }

    @Test
    void aSaveTakesBlankFindingOrSumWithFieldNames() {
        assertEquals([value: null], RepeatedKeyHandling.check(" "))
        assertEquals([value: "FINDING"], RepeatedKeyHandling.check("finding"))
        assertEquals([value: "SUM:amount,taxAmount"], RepeatedKeyHandling.check("sum: amount , taxAmount"))
        assertEquals("must name the fields to add up, as SUM:amount", RepeatedKeyHandling.check("SUM:").error)
        assertEquals("must name the fields to add up, as SUM:amount", RepeatedKeyHandling.check("SUM").error)
        assertEquals("a field to add up is a top-level name of letters, digits and _: data.amount",
                RepeatedKeyHandling.check("SUM:data.amount").error)
        assertEquals("must be blank, FINDING or SUM:<fields>, got: KEEP", RepeatedKeyHandling.check("KEEP").error)
        String tooLong = "SUM:" + (1..20).collect { "field${it}" }.join(",")
        assertEquals("is longer than 63 characters", RepeatedKeyHandling.check(tooLong).error)
    }

    /**
     * DRP-192 (Malbon RS_100511, November's "Re-check all", 2026-12-03): the 4 open store returns still had no credit memo,
     * so NetSuite's read by key gave an empty side, whose frame carries data as a map, not a record of fields. The sum
     * cast it to a struct and failed the run on every retry. An empty side has nothing to add up and passes as it came.
     */
    @Test
    void anEmptySideHasNothingToAddUp() {
        Dataset empty = spark.createDataFrame(new ArrayList<Row>(), ReconciliationServices.EMPTY_COMPARE_DATA_SCHEMA)
        Map fold = CompareDatasetSupport.sumRepeatedKeys(empty, ["amount"])
        assertSame(empty, fold.dataDf)
        assertEquals([0L, []], [fold.foldedKeyCount, fold.missingFields], "no warning that the side lacks the field")
    }
}
