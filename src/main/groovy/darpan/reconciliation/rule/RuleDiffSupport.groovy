package reconciliation.rule

import darpan.common.BoundedDecimal
import darpan.common.ValueSupport

import java.util.Collections
import java.util.Locale
import java.util.Objects

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.stringify

class RuleDiffSupport {
    private static final Set<String> SUPPORTED_PRE_ACTIONS = Collections.unmodifiableSet([
            "STRING_TO_INT",
            "STRING_TO_INTEGER",
            "TO_INT",
            "TO_INTEGER",
            "STRING_TO_NUMBER",
            "TO_NUMBER"
    ] as Set<String>)
    private static final Map<String, String> PRE_ACTION_ALIASES = Collections.unmodifiableMap([
            "STRING_TO_INTEGER": "STRING_TO_INT",
            "TO_INT"           : "STRING_TO_INT",
            "TO_INTEGER"       : "STRING_TO_INT",
            "TO_NUMBER"        : "STRING_TO_NUMBER"
    ])

    /**
     * DAR-BE-117. The fields of a record a person navigates by, under the names Darpan's sources give them: its own
     * ids (tranId, internalId) and the ids it names in other systems (a NetSuite record's HotWax order and return, a
     * HotWax record's Shopify and NetSuite orders). A diff raised on a matched pair carries these from both records in
     * `ids`, so a finding on it can name every record, not only the compare key. Only these, to keep the document small.
     */
    static final List<String> RECORD_ID_FIELDS = ["tranId", "internalId", "otherRef", "orderName", "orderId", "returnId",
            "etailOrderId", "shopifyOrderId", "orderExternalId", "externalId", "netsuiteOrderId"].asImmutable()

    static boolean valuesDiffer(Object file1Value, Object file2Value) {
        return ValueSupport.valuesDiffer(file1Value, file2Value)
    }

    static boolean matchesOperator(Object file1Value, Object file2Value, String operator) {
        String normalizedOperator = normalize(operator) ?: "="
        switch (normalizedOperator) {
            case "=":
            case "==":
                return equalValues(file1Value, file2Value)
            case "!=":
                return !equalValues(file1Value, file2Value)
            case ">":
                return compareValues(file1Value, file2Value) > 0
            case "<":
                return compareValues(file1Value, file2Value) < 0
            case ">=":
                return compareValues(file1Value, file2Value) >= 0
            case "<=":
                return compareValues(file1Value, file2Value) <= 0
            // DAR-BE-126: one-way presence. The left being true needs the right true; "required by" is the mirror.
            case "requires":
                return !isTrue(file1Value) || isTrue(file2Value)
            case "required by":
                return !isTrue(file2Value) || isTrue(file1Value)
            // DAR-BE-153: every value on the left is among the right's (Shopify payment ids on HotWax OPPs); "contains
            // all" is the mirror. A side that was not read (null) claims nothing.
            case "all in":
                return file2Value == null || valueList(file2Value).containsAll(valueList(file1Value))
            case "contains all":
                return file1Value == null || valueList(file1Value).containsAll(valueList(file2Value))
            default:
                return equalValues(file1Value, file2Value)
        }
    }

    /** A list, or comma-joined text, as its trimmed non-blank values. */
    private static Set<String> valueList(Object value) {
        if (value == null) return [] as Set
        Collection parts = value instanceof Collection ? (Collection) value : value.toString().split(",") as List
        return parts.collect { normalize(it) }.findAll { it } as Set
    }

    /** Y or true, any case. N, blank, null and anything else are not. */
    private static boolean isTrue(Object value) {
        if (value instanceof Boolean) return (Boolean) value
        String text = normalize(value)?.toUpperCase(Locale.ROOT)
        return text == "Y" || text == "TRUE"
    }

    /**
     * DAR-BE-192. An equality that tolerates a difference below `tolerance`: violated when both are numbers at least that far
     * apart, or, when either is not a number, when they are not equal (a missing amount is still a finding).
     */
    static boolean differsByAtLeast(Object file1Value, Object file2Value, String tolerance) {
        BigDecimal a = toBigDecimal(file1Value), b = toBigDecimal(file2Value)
        BigDecimal within = BoundedDecimal.exact(tolerance)
        // OC242: a number BoundedDecimal cannot bound is no number here, so 1E999999999 - 1 never runs; nor is such a tolerance
        if (a == null || b == null || within == null) return violatesOperator(file1Value, file2Value, "=")
        return (a - b).abs() >= within
    }

    static boolean violatesOperator(Object file1Value, Object file2Value, String operator) {
        return !matchesOperator(file1Value, file2Value, operator)
    }

    static Object applyPreActions(Object value, Object rawPreActions) {
        Object current = value
        normalizePreActions(rawPreActions).each { String preAction ->
            current = applyPreAction(current, preAction)
        }
        return current
    }

    static List<String> normalizePreActions(Object rawPreActions) {
        if (rawPreActions == null) return []
        Collection values = rawPreActions instanceof Collection ? (Collection) rawPreActions : [rawPreActions]

        return values.collect { Object rawValue ->
            normalize(rawValue)?.toUpperCase(Locale.ROOT)
        }.findAll { String value ->
            value in SUPPORTED_PRE_ACTIONS
        }.collect { String value ->
            PRE_ACTION_ALIASES[value] ?: value
        }
    }

    private static Object applyPreAction(Object value, String preAction) {
        switch (normalize(preAction)?.toUpperCase()) {
            case "STRING_TO_INT":
                return toLong(value)
            case "STRING_TO_NUMBER":
                return toBigDecimal(value)
            default:
                return value
        }
    }

    private static boolean equalValues(Object left, Object right) {
        if (left == null || right == null) return Objects.equals(left, right)

        BigDecimal leftNumber = toBigDecimal(left)
        BigDecimal rightNumber = toBigDecimal(right)
        if (leftNumber != null && rightNumber != null) return leftNumber.compareTo(rightNumber) == 0

        return Objects.equals(left, right) || stringify(left) == stringify(right)
    }

    private static int compareValues(Object left, Object right) {
        if (left == null || right == null) return left == right ? 0 : (left == null ? -1 : 1)

        BigDecimal leftNumber = toBigDecimal(left)
        BigDecimal rightNumber = toBigDecimal(right)
        if (leftNumber != null && rightNumber != null) return leftNumber.compareTo(rightNumber)

        return stringify(left) <=> stringify(right)
    }

    static Long toLong(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue()
        }

        String normalized = normalize(value)
        if (!normalized || !(normalized ==~ /-?\d+/)) return null
        try {
            return Long.valueOf(normalized)
        } catch (NumberFormatException ignored) {
            return null
        }
    }

    /** A number, or digit text with one optional sign and point, bounded (OC242: NaN, Infinity and 1E999999999 are none). */
    private static BigDecimal toBigDecimal(Object value) {
        if (value instanceof Number) return BoundedDecimal.exact(value)

        String normalized = normalize(value)
        if (!normalized || !(normalized ==~ /-?\d+(\.\d+)?/)) return null
        return BoundedDecimal.exact(normalized)
    }

    static void addFieldMismatch(Map fact, String ruleId, String field, Object file1Value, Object file2Value,
                                 String severity = null, String message = null) {
        String fieldName = normalize(field)
        addDiff(fact, [
                diffType  : "FIELD_MISMATCH",
                field     : fieldName,
                file1Value: stringify(file1Value),
                file2Value: stringify(file2Value),
                ruleId    : normalize(ruleId),
                severity  : normalize(severity),
                message   : normalize(message) ?: (fieldName ? "${fieldName} differs between file 1 and file 2" : "Field values differ between file 1 and file 2")
        ])
    }

    private static void addDiff(Map fact, Map rawDiff) {
        if (fact == null) return
        Map diff = rawDiff instanceof Map ? new LinkedHashMap(rawDiff) : [:]
        List<Map> generatedDiffs = ensureGeneratedDiffList(fact)
        generatedDiffs.add(normalizeDiff(fact, diff))
    }

    static List<Map> extractNormalizedDiffs(Map fact) {
        if (fact == null) return []
        // addDiff stores normalized rows, but a rule can append to _generatedDiffs directly: such a row is normalized
        // here, so its type is pinned too (S99-028). A snapshot copy; the fact's own list is left as it is.
        return ensureGeneratedDiffList(fact).collect { Object row ->
            row instanceof Map && ((Map) row).get("diffType") in RULE_DIFF_TYPES ? (Map) row : normalizeDiff(fact, row instanceof Map ? (Map) row : null)
        }
    }

    /**
     * DAR-BE-155: rule differences per field label, busiest first, for the run notification:
     * [field, count, file1Value, file2Value, sameValues]. The values are kept only when every difference on that
     * field holds the same pair (a status Y against N), so the message can say what differs without guessing.
     *
     * DAR-BE-210: one row per RULE. A difference naming a rule (its ruleId) groups with that rule's other differences;
     * one naming only a field groups by field as before; one naming neither is left out (the voice counts it as
     * "Other"). {@code rules} are the run's Rule rows: a difference's ruleId is the DRL rule name, which is the Rule's
     * ruleId, or the name its stored ruleLogic declares (a FIELD_COMPARISON rule saved before it had an id is
     * "FIELD_COMPARISON_1"). Each row adds ruleId, ruleName (the rule's display name, when set) and label: the name,
     * else the group's field (the formula), else the rule's ruleText, else its id.
     */
    // The operators a field rule's label carries (FieldComparisonRuleLogicGenerator: "<file1 key> <op> <file2 key>").
    private static final java.util.regex.Pattern FIELD_RULE_LABEL =
            ~/^(\S+) (=|==|!=|>=|<=|>|<|requires|required by|all in|contains all) (\S+)$/

    /**
     * DAR-BE-155: a field rule with no typed name reads both ways, each key beside its system ("isCompleted = isFulfilled"
     * from HotWax and Shopify reads "HotWax isCompleted = Shopify isFulfilled"). Any other label, or a missing system,
     * is kept as it is.
     */
    static String twoWayLabel(String label, String file1Label, String file2Label) {
        String text = normalize(label)
        String system1 = normalize(file1Label)
        String system2 = normalize(file2Label)
        if (!text || !system1 || !system2) return text
        def matcher = FIELD_RULE_LABEL.matcher(text)
        return matcher.matches() ?
                "${system1} ${matcher.group(1)} ${matcher.group(2)} ${system2} ${matcher.group(3)}".toString() : text
    }

    static List<Map> fieldTally(List<Map> diffRows, List rules = null) {
        Map<String, Object> ruleByKey = ruleLookup(rules)
        Map<String, List<Map>> groups = new LinkedHashMap<>()
        Map<String, Object> groupRule = [:]
        (diffRows ?: []).each { Map row ->
            String ruleId = normalize(row?.ruleId)
            String field = normalize(row?.field)
            if (!ruleId && !field) return
            Object rule = ruleId ? ruleByKey.get(ruleId) : null
            String key = ruleId ? "R:${normalize(rule?.ruleId) ?: ruleId}".toString() : "F:${field}".toString()
            groups.computeIfAbsent(key) { [] }.add(row)
            if (rule != null) groupRule.put(key, rule)
        }
        return groups.collect { String key, List<Map> rows ->
            Object rule = groupRule.get(key)
            Set pairs = rows.collect { [stringify(it.file1Value), stringify(it.file2Value)] } as Set
            List pair = pairs.size() == 1 ? (List) pairs.first() : [null, null]
            Map<String, Integer> fieldCounts = rows.findAll { normalize(it.field) }.countBy { normalize(it.field) }
            String field = fieldCounts ? fieldCounts.max { it.value }.key : null
            String ruleId = key.startsWith("R:") ? key.substring(2) : null
            String ruleName = normalize(rule?.ruleName)
            String label = ruleName ?: field ?: normalize(rule?.ruleText) ?: ruleId
            [field: field, label: label, ruleId: ruleId, ruleName: ruleName, count: rows.size(), file1Value: pair[0],
             file2Value: pair[1], sameValues: pairs.size() == 1]
        }.sort { -((int) it.count) }
    }

    private static final java.util.regex.Pattern DRL_RULE_NAME = ~/(?m)^\s*rule\s+"((?:[^"\\]|\\.)*)"/

    /** The rule names a DRL text declares, in declaration order, with their string escapes undone. */
    static List<String> drlRuleNames(String drl) {
        List<String> names = []
        if (!drl) return names
        java.util.regex.Matcher m = DRL_RULE_NAME.matcher(drl)
        while (m.find()) {
            String drlName = normalize(m.group(1)?.replace('\\"', '"')?.replace('\\\\', '\\'))
            if (drlName) names.add(drlName)
        }
        return names
    }

    /** ruleId and every DRL rule name a Rule's ruleLogic declares, each to its Rule row. */
    static Map<String, Object> ruleLookup(List rules) {
        Map<String, Object> byKey = [:]
        (rules ?: []).each { Object rule ->
            if (rule == null) return
            String ruleId = normalize(rule.ruleId)
            drlRuleNames(normalize(rule.ruleLogic)).each { String drlName -> byKey.putIfAbsent(drlName, rule) }
            if (ruleId) byKey.put(ruleId, rule)
        }
        return byKey
    }

    private static List<Map> ensureGeneratedDiffList(Map fact) {
        Object existing = fact.get("_generatedDiffs")
        if (existing instanceof List) {
            return (List<Map>) existing
        }
        List<Map> generatedDiffs = []
        fact.put("_generatedDiffs", generatedDiffs)
        return generatedDiffs
    }

    /**
     * S99-028: the types a rule's row may carry. Anything else (MISSING_*, DUPLICATE_*, FINDING…) becomes a
     * BUSINESS_RULE_DIFF, so a rule's row is always counted and bucketed as a rule difference.
     */
    private static final Set<String> RULE_DIFF_TYPES = Collections.unmodifiableSet(["FIELD_MISMATCH", "BUSINESS_RULE_DIFF"] as Set<String>)

    private static Map normalizeDiff(Map fact, Map rawDiff) {
        Map diff = rawDiff instanceof Map ? rawDiff : [:]
        String diffType = normalize(diff.diffType)
        return [
                diffType      : diffType in RULE_DIFF_TYPES ? diffType : "BUSINESS_RULE_DIFF",
                compareScopeId: normalize(diff.compareScopeId) ?: normalize(fact.compareScopeId),
                objectType    : normalize(diff.objectType) ?: normalize(fact.objectType),
                primaryId     : normalize(diff.primaryId) ?: normalize(fact.primaryId),
                field         : normalize(diff.field),
                file1Value    : stringify(diff.file1Value),
                file2Value    : stringify(diff.file2Value),
                presentIn     : normalize(diff.presentIn),
                missingIn     : normalize(diff.missingIn),
                data          : stringify(diff.data),
                ids           : stringify(diff.ids) ?: pairIds(fact),
                sideRecords   : stringify(diff.sideRecords) ?: pairRecords(fact),
                ruleId        : normalize(diff.ruleId),
                severity      : normalize(diff.severity),
                message       : normalize(diff.message)
        ]
    }

    /**
     * DAR-UI-081 (Aditi on R20 F-120759: "the UI on this finding is still empty"). {"file1": {..}, "file2": {..}}: each side
     * of a matched pair whole, as JSON, so the audit finding carries what both reads gave (Shopify's statuses, HotWax's
     * order); the rule engine's own keys (_...) are left out. Null when neither side is a record.
     */
    static String pairRecords(Map fact) {
        Map records = ["file1", "file2"].collectEntries { String side ->
            Object record = fact?.get(side)
            record instanceof Map ? [(side): ((Map) record).findAll { k, v -> !(k as String).startsWith("_") }] : [:]
        }
        return records ? groovy.json.JsonOutput.toJson(records) : null
    }

    /** {"file1": {..}, "file2": {..}}: the RECORD_ID_FIELDS each side of a matched pair holds, as JSON; null when neither has any. */
    static String pairIds(Map fact) {
        Map ids = [:]
        ["file1", "file2"].each { String side ->
            Object record = fact?.get(side)
            if (!(record instanceof Map)) return
            Map picked = RECORD_ID_FIELDS.collectEntries { String field -> [(field): normalize(((Map) record).get(field))] }
                    .findAll { it.value }
            if (picked) ids.put(side, picked)
        }
        return ids ? groovy.json.JsonOutput.toJson(ids) : null
    }
}
