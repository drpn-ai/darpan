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

    static final int MAX_HINTS = 20
    static final int MAX_STORED_CHARS = 8000
    static final List<String> FIELDS = ["id", "label", "why", "system", "path", "op", "value", "match"].asImmutable()
    private static final List<String> LIST_OPS = ["IN", "NOT_IN", "STARTS_WITH_ANY", "NOT_STARTS_WITH_ANY"].asImmutable()
    private static final List<String> NUMBER_OPS = ["GT", "LT", "WITHIN_HOURS"].asImmutable()
    private static final String SYSTEMS = "OMS, NetSuite or Shopify"

    /**
     * DAR-BE-349. Hints as written (a list, or its JSON text) checked for saving: [hints (the stored form), hintsJson, errors].
     * Each entry is an object with id, label, system, path and op, plus why, value and match where they fit; ids are unique.
     * The stored form is trimmed, names the system by its report key, the op in capitals, a value as a list (one number
     * for GT, LT and WITHIN_HOURS) and match in small letters. An empty value (null, blank, []) clears: hints and hintsJson
     * null. Every bad entry is named in errors (its first fault); with any error nothing is stored.
     */
    static Map validate(Object written) {
        Object parsed = written
        if (written instanceof CharSequence) {
            String text = written.toString().trim()
            if (!text) return cleared()
            try {
                parsed = new groovy.json.JsonSlurper().parseText(text)
            } catch (groovy.json.JsonException e) {
                return refused("The hints are not JSON: ${e.message}".toString())
            }
        }
        if (parsed == null) return cleared()
        if (!(parsed instanceof List)) return refused("The hints must be a list of objects.")
        List entries = (List) parsed
        if (entries.isEmpty()) return cleared()
        if (entries.size() > MAX_HINTS) return refused("A statement takes at most ${MAX_HINTS} hints; this has ${entries.size()}.".toString())

        List<String> errors = []
        List<Map> hints = []
        Map<String, Integer> seen = [:]
        entries.eachWithIndex { Object entry, int i ->
            int n = i + 1
            if (!(entry instanceof Map)) { errors << "Hint ${n} is not an object.".toString(); return }
            Map h = (Map) entry
            String id = text(h.id)
            String name = id ? "Hint \"${id}\"" : "Hint ${n}"
            String fault = faultOf(h, id, name)
            if (fault == null && seen.containsKey(id)) fault = "Hint ${n}: id \"${id}\" is already used by hint ${seen[id]}."
            if (id) seen.putIfAbsent(id, n)   // a faulty entry still holds its id, so a later repeat is named too
            if (fault != null) { errors << fault; return }
            hints << storedForm(h, id)
        }
        if (errors) return [hints: null, hintsJson: null, errors: errors]
        String json = groovy.json.JsonOutput.toJson(hints)
        if (json.length() > MAX_STORED_CHARS)
            return refused(String.format(Locale.US, "The hints are %,d characters stored; at most %,d fit.", json.length(), MAX_STORED_CHARS))
        return [hints: hints, hintsJson: json, errors: []]
    }

    /** The first fault of one entry, or null. name is how the message calls it: its id, or its place when it has none. */
    private static String faultOf(Map h, String id, String name) {
        List<String> unknown = h.keySet().collect { it as String }.findAll { !(it in FIELDS) }
        if (unknown) return "${name} has a field Darpan does not read: ${unknown.join(', ')} (it reads ${FIELDS.join(', ')}).".toString()
        if (!id) return "${name} needs an id.".toString()
        if (!text(h.label)) return "${name} needs a label.".toString()
        if (!text(h.path)) return "${name} needs a path.".toString()
        if (!text(h.op)) return "${name} needs an op.".toString()
        if (!text(h.system)) return "${name} needs a system: ${SYSTEMS}.".toString()
        if (systemKeyOf(text(h.system)) == null) return "${name}: system ${text(h.system)} is not ${SYSTEMS}.".toString()
        String op = text(h.op).toUpperCase(Locale.ROOT)
        if (!(op in ConclusionConditionSupport.OPERATORS))
            return "${name}: op ${text(h.op)} is not one of ${ConclusionConditionSupport.OPERATORS.join(', ')}.".toString()
        String path = text(h.path)
        if ((path.contains(".") || path.contains("[")) ? ConclusionConditionSupport.pathSegments(path) == null : !(path ==~ /[a-zA-Z][a-zA-Z0-9_]{0,59}/))
            return "${name}: path ${path} is not a field expression Darpan reads.".toString()
        List values = valuesOf(h.value)
        Object notScalar = values.find { it != null && !(it instanceof CharSequence || it instanceof Number || it instanceof Boolean) }
        if (notScalar != null) return "${name}: a value is text or a number, not ${notScalar}.".toString()
        List<String> given = values.collect { text(it) }.findAll { it }
        if (op in LIST_OPS && !given) return "${name}: ${op} needs at least one value.".toString()
        if (op in NUMBER_OPS && !(given.size() == 1 && values.size() == 1 && given[0] ==~ /-?[0-9]{1,15}(\.[0-9]{1,6})?/))
            return "${name}: ${op} needs one number as its value.".toString()
        if (!(op in LIST_OPS) && !(op in NUMBER_OPS) && given) return "${name}: ${op} takes no value.".toString()
        String match = text(h.match)
        if (match && !(match.toLowerCase(Locale.ROOT) in ["any", "all"])) return "${name}: match must be any or all, not ${match}.".toString()
        return null
    }

    /** One checked entry as stored: fixed key order, trimmed, nothing empty kept. */
    private static Map storedForm(Map h, String id) {
        Map out = [id: id, label: text(h.label)]
        if (text(h.why)) out.why = text(h.why)
        out.system = systemKeyOf(text(h.system))
        out.path = text(h.path)
        String op = text(h.op).toUpperCase(Locale.ROOT)
        out.op = op
        List<String> given = valuesOf(h.value).collect { text(it) }.findAll { it }
        if (op in NUMBER_OPS) out.value = given[0]
        else if (given) out.value = given
        if (text(h.match)) out.match = text(h.match).toLowerCase(Locale.ROOT)
        return out
    }

    /** The report key (OMS, NetSuite, Shopify) a system names, by key or root id in any case; null when it names none. */
    private static String systemKeyOf(String system) {
        return AuditRecordFacts.SYSTEM_KEYS.find { root, key -> system.equalsIgnoreCase(root) || system.equalsIgnoreCase(key) }?.value
    }

    private static List valuesOf(Object value) {
        return value == null ? [] : (value instanceof Collection ? (value as List) : [value])
    }

    private static String text(Object value) {
        return value == null ? null : value.toString().trim()
    }

    private static Map cleared() { [hints: null, hintsJson: null, errors: []] }

    private static Map refused(String error) { [hints: null, hintsJson: null, errors: [error]] }

    private static boolean isOfSystem(String rootEnumId, String system) {
        if (!rootEnumId || !system) return false
        return system.equalsIgnoreCase(rootEnumId) || system.equalsIgnoreCase(AuditRecordFacts.systemKey(rootEnumId))
    }

    private static Map problem(String id, String label, String why) {
        return [id: id, label: label, why: null, passed: null, problem: why]
    }
}
