package darpan.audit

import darpan.reconciliation.conclusion.ConclusionConditionSupport

/**
 * DAR-BE-349. A statement's hints (AuditStatement.hintsJson) judged on one finding's stored records: plain yes/no facts
 * over fields the check's reads already return, never a new read. Pure: no Moqui, no I/O.
 *
 * An entry is {id, label, why?, system, path, op, value?, match?}. system names whose records it reads, by the report key
 * (OMS, NetSuite, Shopify) or the ROOT system id, either case; path is a conclusion field expression; op is a conclusion
 * operator (IN, NOT_IN, BLANK, NOT_BLANK, GT, LT, WITHIN_HOURS, ...); value is one value or a list; match is "any"
 * (default: a path into a list passes when any value does) or "all". ConclusionConditionSupport judges it, so a hint and
 * a conclusion read a record the same way.
 *
 * passed is true, false, or null when unknown: no record of that system on the finding, or a path the read never returned
 * (ConclusionConditionSupport.pathPresent). Unknown is never no. An entry that cannot be judged as written keeps its place
 * with passed null and a problem (null on every judged hint, so each entry has one shape), so one broken hint never hides
 * the others or the finding.
 */
class AuditHints {

    /** One finding's hints, in the statement's order; [] when the statement has none. */
    static List<Map> evaluate(Object hintsJson, List<Map> recordRows, Long asOfMillis = null) {
        String text = hintsJson?.toString()?.trim()
        if (!text) return []
        Object parsed
        try {
            parsed = new groovy.json.JsonSlurper().parseText(text)
        } catch (groovy.json.JsonException e) {
            return [problem(null, null, "The hints are not JSON: ${e.message}")]
        }
        if (!(parsed instanceof List)) return [problem(null, null, "The hints are not a JSON list")]
        return ((List) parsed).collect { Object entry ->
            entry instanceof Map ? evaluateOne((Map) entry, recordRows ?: [], asOfMillis) : problem(null, null, "A hint is not an object")
        }
    }

    private static Map evaluateOne(Map hint, List<Map> recordRows, Long asOfMillis) {
        String id = hint.id?.toString(), label = hint.label?.toString()
        String path = hint.path?.toString()?.trim(), op = hint.op?.toString()?.trim()
        if (!path || !op) return problem(id, label, "A hint needs a path and an op")
        List<Map> records = recordRows.findAll { isOfSystem(it.systemEnumId as String, hint.system?.toString()) }
                .collect { AuditRecordFacts.recordData(it.recordData) }.findAll { it != null }
        Map out = [id: id, label: label, why: hint.why?.toString() ?: null, problem: null]
        try {
            if (!records.any { ConclusionConditionSupport.pathPresent(it, path) }) return out + [passed: null]
            Object value = hint.value
            List values = value == null ? [] : (value instanceof Collection ? value as List : [value])
            Map condition = [presence: "ANY", keyScope: "FULL", fieldExpression: path, operator: op, conditionValues: values,
                             quantifier: "all".equalsIgnoreCase(hint.match?.toString()) ? "ALL" : "ANY"]
            Map side = [presence: "PRESENT", record: records[0], records: records]
            return out + [passed: ConclusionConditionSupport.check(condition, side, asOfMillis).passed as Boolean]
        } catch (IllegalArgumentException e) {
            return out + [problem: e.message, passed: null]
        }
    }

    private static boolean isOfSystem(String rootEnumId, String system) {
        if (!rootEnumId || !system) return false
        return system.equalsIgnoreCase(rootEnumId) || system.equalsIgnoreCase(AuditRecordFacts.systemKey(rootEnumId))
    }

    private static Map problem(String id, String label, String why) {
        return [id: id, label: label, why: null, passed: null, problem: why]
    }
}
