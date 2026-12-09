package darpan.audit

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-401. The verdict rules record#CheckOutcome closes by, without Moqui: a finding is clean only when its own statement
 * was judged, its record was in the run's scope, and that statement neither broke it nor could not judge it.
 */
class AuditVerdictsTests {

    /** Review of DAR-BE-401: a finding under a statement the run did not judge is a bug upstream: refused, never closed by default. */
    @Test
    void statementsRefuseAFindingUnderAStatementTheRunDidNotJudge() {
        List<Map> statements = AuditVerdicts.statementsOf(["R10"] as Set, [R10: [[recordKey: "A"]]], [R10: [B: [headline: "h"]]])
        assertEquals([[statementCode: "R10", broken: [[recordKey: "A"]], cleanReasons: [B: [headline: "h"]]]], statements)
        IllegalStateException e = assertThrows(IllegalStateException) {
            AuditVerdicts.statementsOf(["R10"] as Set, [R10: [], R99: [[recordKey: "A"]]], [:])
        }
        assertTrue(e.message.contains("R99"), e.message)
    }

    private static final Map<String, String> IDS = [R10: "S10", R11: "S11", R12: "S12"]

    private static Map index(Map verdicts, Collection<String> inactive = []) {
        Map out = AuditVerdicts.index(verdicts, IDS, inactive)
        assertNull(out.error, "valid verdicts: ${out.error}")
        return out
    }

    @Test
    void aStatementWithNoEntryJudgesNothing() {
        Map idx = index([scope: ["K1", "K2"], statements: [[statementCode: "R10"]]])
        assertTrue(AuditVerdicts.isClean(idx, "S10", "K1"))
        assertFalse(AuditVerdicts.isClean(idx, "S11", "K1"), "R11 has no entry: absent, never clean")
        assertEquals(["S10"] as Set, AuditVerdicts.judgedStatementIds(idx))
    }

    @Test
    void notJudgedAndTurnedOffStatementsCloseNothing() {
        Map idx = index([scope: ["K1"], statements: [[statementCode: "R10", judged: false], [statementCode: "R11"]]], ["S11"])
        assertFalse(AuditVerdicts.isClean(idx, "S10", "K1"))
        assertFalse(AuditVerdicts.isClean(idx, "S11", "K1"), "a turned-off statement is never judged, whatever the producer says")
        assertEquals([] as Set, AuditVerdicts.judgedStatementIds(idx))
    }

    @Test
    void cleanIsPerStatement() {
        Map idx = index([scope: ["K1"], statements: [
                [statementCode: "R10", broken: [[statementCode: "R10", recordKey: "K1", headline: "h"]]],
                [statementCode: "R11"]]])
        assertFalse(AuditVerdicts.isClean(idx, "S10", "K1"), "broken under R10")
        assertTrue(AuditVerdicts.isClean(idx, "S11", "K1"), "clean under R11")
    }

    @Test
    void absentKeysAndKeysOutOfScopeAreNeverClean() {
        Map idx = index([scope: ["K1", "K2", "K3"], absentKeys: ["K3"],
                         statements: [[statementCode: "R10", absentKeys: ["K2"]], [statementCode: "R11"]]])
        assertTrue(AuditVerdicts.isClean(idx, "S10", "K1"))
        assertFalse(AuditVerdicts.isClean(idx, "S10", "K2"), "R10 could not judge K2")
        assertTrue(AuditVerdicts.isClean(idx, "S11", "K2"), "R11 could")
        assertFalse(AuditVerdicts.isClean(idx, "S11", "K3"), "absent for every statement")
        assertFalse(AuditVerdicts.isClean(idx, "S10", "K9"), "not in scope")
        assertEquals(["K2", "K3"] as Set, AuditVerdicts.seenKeys(idx) - (["K1"] as Set), "seen = scope and every absent key")
    }

    @Test
    void aReasonBelongsToItsOwnStatementOnly() {
        Map why = [conclusionEnumId: "C_LATE", diagnosisText: "late", headline: "h"]
        Map idx = index([scope: ["K1"], statements: [[statementCode: "R10", cleanReasons: [K1: why]], [statementCode: "R11"]]])
        assertEquals(why, AuditVerdicts.reasonFor(idx, "S10", "K1"))
        assertNull(AuditVerdicts.reasonFor(idx, "S11", "K1"), "R10's reason never lands on R11's finding")
    }

    @Test
    void badVerdictsAreRefused() {
        assertNotNull(AuditVerdicts.index([statements: [[statementCode: "R99"]]], IDS, []).error, "a statement the check does not test")
        assertNotNull(AuditVerdicts.index([statements: [[statementCode: "R10"], [statementCode: "R10"]]], IDS, []).error, "twice")
        assertNotNull(AuditVerdicts.index([statements: [[statementCode: "R10", broken: [[statementCode: "R11", recordKey: "K", headline: "h"]]]]],
                IDS, []).error, "a broken finding filed under another statement")
        assertNotNull(AuditVerdicts.index([statements: [[statementCode: "R10", judged: false, broken: [[recordKey: "K", headline: "h"]]]]],
                IDS, []).error, "a statement not judged reports nothing")
    }

    @Test
    void brokenFindingsCarryTheirStatement() {
        List<Map> broken = AuditVerdicts.brokenFindings([statements: [[statementCode: "R10", broken: [[recordKey: "K1", headline: "h"]]]]])
        assertEquals([[statementCode: "R10", recordKey: "K1", headline: "h"]], broken)
    }

    /**
     * The producer keeps a statement's reason only for a record the ledger can use it on (an open finding, or a fixed one
     * with no reason): at gorjana R10's size (113,610 lines read, about 107k explained, 220 open findings) the verdicts
     * stay a few KB beside the scope, where every explained key made a ~23 MB map (DAR-BE-294).
     */
    @Test
    void anR10SizedRunKeepsItsVerdictsBounded() {
        Random random = new Random(401)
        List<String> keys = []
        int order = 1200000
        while (keys.size() < 113610) {
            order += 1 + random.nextInt(3)
            (1..(1 + random.nextInt(4))).each { int line -> keys << "M${order}|${String.format('%05d', line * 100)}".toString() }
        }
        keys = keys.take(113610)
        Set<String> open = keys.findAll { random.nextInt(500) == 0 }.take(220) as Set<String>
        Map<String, Map<String, Map>> reasons = [:]
        int built = 0
        keys.each { String key ->
            AuditVerdicts.keepReason(reasons, open, "R10", key) {
                built++
                [conclusionEnumId: "GORJANA_C_BILLED_LATE", diagnosisText: "Billed in NetSuite after the line closed in HotWax",
                 headline: "Line ${key.split('\\|')[1]} of ${key.split('\\|')[0]} is open in NetSuite but cancelled in HotWax".toString()]
            }
        }
        assertEquals(open.size(), built, "a reason is only built for a record that can use it")
        Map verdicts = [scope: keys, statements: [[statementCode: "R10", broken: [], absentKeys: [], cleanReasons: reasons.R10 ?: [:]]]]
        int beside = JsonOutput.toJson(verdicts.statements).length()
        assertTrue(beside < 64 * 1024, "verdicts beside the scope are ${beside} bytes")
        Map idx = index(verdicts)
        assertEquals(keys.size(), AuditVerdicts.seenKeys(idx).size())
    }
}
