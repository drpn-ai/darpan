package darpan.reconciliation.conclusion

/**
 * DAR-BE-063. One conclusion condition against one subject. Pure: no Moqui, no I/O, no system names.
 *
 * Lifted verbatim from DAR-UI-044's ConclusionRuleEvaluator.check/holds, plus two additions that
 * default to the old behaviour:
 *  - quantifier ALL (default) | ANY: every value, or at least one, across every record under the key.
 *  - a DOTTED fieldExpression walks nested maps and fans out across lists; a path yielding nothing
 *    reads as one blank value. An undotted field is record.get(field); a list there reads as its items (DAR-BE-475).
 *  - DAR-BE-454: a segment may filter what it fans out to, name[field OP value] with OP = != > <, so one condition reads
 *    "every open line requires no shipping" (lineItems[unfulfilledQuantity>0].requiresShipping). = and != take
 *    alternatives (a|b) and ignore case; > and < take one number. pathSegments is the one grammar authoring checks too.
 *
 * UNKNOWN presence satisfies no presence condition: "Not found" is a claim, and an unknown is not
 * evidence for it.
 *
 * WITHIN_HOURS is measured back from asOfMillis, the one instant the conclude pass pins (DAR-OPS-029 S03a, lens E3), so a
 * replay concludes as the run did and every row of a pass reads the same "now". Only a caller with no pass (a unit check)
 * falls back to the clock.
 */
class ConclusionConditionSupport {

    /** DAR-BE-349. Every operator holds() judges; anything else is refused. A hint may name these and nothing else. */
    static final List<String> OPERATORS = ["IN", "NOT_IN", "STARTS_WITH_ANY", "NOT_STARTS_WITH_ANY", "GT_ZERO", "GT", "LT",
                                           "WITHIN_HOURS", "BLANK", "NOT_BLANK"].asImmutable()

    /** @return [passed: boolean, value: String] — value is what the condition read. */
    static Map check(Map condition, Map side, Long asOfMillis = null) {
        boolean firstField = "FIRST_FIELD" == text(condition.get("keyScope"))
        String presence = text(firstField ? side?.get("firstFieldPresence") : side?.get("presence"))
        Map record = (Map) (firstField ? side?.get("firstFieldRecord") : side?.get("record"))
        // A side may hold several records under one key (the compare collapsed them to one row).
        List<Map> records = firstField ? [record] : ((List<Map>) side?.get("records") ?: [record])

        String wantedPresence = text(condition.get("presence")) ?: "ANY"
        if (wantedPresence != "ANY" && (presence == null || presence == "UNKNOWN" || presence != wantedPresence)) {
            return [passed: false, value: null]
        }

        String field = text(condition.get("fieldExpression"))
        String operator = text(condition.get("operator"))
        if (!field || !operator) {
            return [passed: true, value: presence?.toLowerCase()]
        }
        List<String> wanted = ((List) (condition.get("conditionValues") ?: [])).collect { it?.toString()?.trim()?.toUpperCase(Locale.ROOT) }
        List<String> values = records.collectMany { Map r -> valuesAt(r, field) }
        boolean any = "ANY" == text(condition.get("quantifier"))
        long asOf = asOfMillis != null ? asOfMillis : System.currentTimeMillis()
        boolean passed = any ? values.any { String v -> holds(operator, v, wanted, asOf) }
                             : values.every { String v -> holds(operator, v, wanted, asOf) }
        List<String> seen = values.findAll { it != null }.unique(false)
        return [passed: passed, value: seen ? seen.join(", ") : null]
    }

    /** The values a field expression yields on one record. Never empty: nothing found is [null]. */
    static List<String> valuesAt(Map record, String path) {
        if (!path.contains(".") && !path.contains("[")) {
            // DAR-BE-475: a list reads as its items, as a dotted leaf does, so an empty one is blank, never "[]".
            Object value = record?.get(path)
            List<String> values = value instanceof Collection ? ((Collection) value).collect { text(it) } : [text(value)]
            return values ? values : [null]
        }
        List<Map> segments = pathSegments(path)
        if (segments == null) throw new IllegalArgumentException("Unsupported conclusion field '${path}'")
        List<Object> current = [record]
        for (int i = 0; i < segments.size(); i++) {
            boolean leaf = i == segments.size() - 1
            Map filter = (Map) segments[i].filter
            List<Object> next = []
            for (Object node : current) {
                if (!(node instanceof Map)) continue
                Object value = ((Map) node).get(segments[i].name)
                List<Object> found = []
                if (value instanceof Collection) found.addAll((Collection) value)
                // A leaf keeps its null: an element that exists but lacks the field is a blank value
                // (a payment preference with no method), not an absent one.
                else if (value != null || leaf) found.add(value)
                next.addAll(filter ? found.findAll { it instanceof Map && matches(filter, (Map) it) } : found)
            }
            current = next
        }
        List<String> values = current.collect { Object v -> text(v) }
        return values ? values : [null]
    }

    /**
     * DAR-BE-349. Whether the read returned the path at all, which valuesAt cannot say: it reads a field the record lacks and
     * a field the read returned blank alike, as [null]. A segment is missing when no node the walk reaches has its name; an
     * empty list, a null, or a filter that keeps nothing still holds the path (the read returned it, with nothing in it).
     */
    static boolean pathPresent(Map record, String path) {
        if (record == null) return false
        List<Map> segments = !path.contains(".") && !path.contains("[") ? [[name: path, filter: null]] : pathSegments(path)
        if (segments == null) throw new IllegalArgumentException("Unsupported conclusion field '${path}'")
        List<Object> current = [record]
        for (Map segment : segments) {
            List<Map> nodes = current.findAll { it instanceof Map } as List<Map>
            if (nodes.isEmpty()) return true
            if (!nodes.any { it.containsKey(segment.name) }) return false
            List<Object> next = []
            for (Map node : nodes) {
                Object value = node.get(segment.name)
                if (value instanceof Collection) next.addAll((Collection) value)
                else if (value != null) next.add(value)
            }
            Map filter = (Map) segment.filter
            current = filter ? next.findAll { it instanceof Map && matches(filter, (Map) it) } : next
        }
        return true
    }

    private static final String NAME = /[a-zA-Z][a-zA-Z0-9_]{0,59}/
    private static final java.util.regex.Pattern SEGMENT = java.util.regex.Pattern.compile(
            /^(${NAME})(?:\[(${NAME})(!=|=|>|<)([A-Za-z0-9_.\-|]{1,60})\])?$/)

    /**
     * DAR-BE-454. A field expression's segments, [name, filter: [field, op, values] or null], or null when any segment or
     * filter is not one valuesAt reads: at most five segments, one filter each, a number after > or <.
     */
    static List<Map> pathSegments(String path) {
        if (!path) return null
        List<String> parts = []
        int depth = 0, start = 0
        for (int i = 0; i < path.length(); i++) {
            char ch = path.charAt(i)
            if (ch == ('[' as char)) depth++
            else if (ch == (']' as char)) depth--
            else if (ch == ('.' as char) && depth == 0) { parts << path.substring(start, i); start = i + 1 }
            if (depth < 0 || depth > 1) return null
        }
        parts << path.substring(start)
        if (depth != 0 || parts.size() > 5) return null
        List<Map> out = []
        for (String part : parts) {
            java.util.regex.Matcher m = SEGMENT.matcher(part)
            if (!m.matches()) return null
            Map filter = null
            if (m.group(2)) {
                String op = m.group(3)
                List<String> values = m.group(4).split("\\|", -1) as List<String>
                if (values.any { !it }) return null
                if (op in [">", "<"] && !(values.size() == 1 && values[0] ==~ /-?[0-9]{1,15}(\.[0-9]{1,6})?/)) return null
                filter = [field: m.group(2), op: op, values: values]
            }
            out << [name: m.group(1), filter: filter]
        }
        return out
    }

    private static boolean matches(Map filter, Map element) {
        String value = text(element.get(filter.field))
        List<String> wanted = ((List<String>) filter.values)
        switch (filter.op) {
            case "=": return value != null && wanted.any { it.equalsIgnoreCase(value) }
            case "!=": return value == null || !wanted.any { it.equalsIgnoreCase(value) }
            case ">": return isAbove(value, wanted[0])
            default: return isBelow(value, wanted[0])
        }
    }

    private static boolean holds(String operator, String value, List<String> wanted, long asOf) {
        switch (operator) {
            case "IN": return value != null && wanted.contains(value.toUpperCase(Locale.ROOT))
            case "NOT_IN": return value == null || !wanted.contains(value.toUpperCase(Locale.ROOT))
            // DAR-BE-345: a name prefix (a HotWax exchange order's lines carry only its name, EXC-...); case ignored as IN.
            case "STARTS_WITH_ANY": return startsWithAny(value, wanted)
            case "NOT_STARTS_WITH_ANY": return !startsWithAny(value, wanted)
            case "GT_ZERO": return isPositive(value)
            // DAR-BE-094 R4: more than the condition's one number ("more than $5 unapplied"); a blank or non-number is not.
            case "GT": return isAbove(value, wanted ? wanted[0] : null)
            // DAR-BE-327 (Aditi 2026-11-20): less than the one number, e.g. a return date (epoch millis) before go-live.
            case "LT": return isBelow(value, wanted ? wanted[0] : null)
            // Aditi 2026-10-24: a time within the last N hours (a fulfilled item NetSuite bills within 24 hours).
            case "WITHIN_HOURS": return isWithinHours(value, wanted ? wanted[0] : null, asOf)
            case "BLANK": return !value
            case "NOT_BLANK": return value as boolean
            default: throw new IllegalArgumentException("Unsupported conclusion operator '${operator}'")
        }
    }

    private static boolean startsWithAny(String value, List<String> prefixes) {
        if (!value) return false
        String upper = value.toUpperCase(Locale.ROOT)
        return prefixes.any { String p -> p && upper.startsWith(p) }
    }

    private static boolean isAbove(String value, String floor) {
        return compared(value, floor) > 0
    }

    private static boolean isBelow(String value, String ceiling) {
        return compared(value, ceiling) < 0
    }

    /** value compared with bound as numbers; 0 (neither above nor below) when either is blank or not a number. */
    private static int compared(String value, String bound) {
        if (!value || !bound) return 0
        try {
            return new BigDecimal(value) <=> new BigDecimal(bound)
        } catch (NumberFormatException ignored) {
            return 0
        }
    }

    /** An ISO instant or epoch millis no more than `hours` before asOf (and not more than a minute after it). */
    private static boolean isWithinHours(String value, String hours, long asOf) {
        if (!value || !hours) return false
        try {
            long at = value ==~ /-?\d{10,}/ ? Long.parseLong(value) : java.time.Instant.parse(value).toEpochMilli()
            long age = asOf - at
            return age >= -60_000L && age <= (long) (new BigDecimal(hours) * 3_600_000L)
        } catch (Exception ignored) {
            return false
        }
    }

    private static boolean isPositive(String value) {
        if (!value) return false
        try {
            return new BigDecimal(value) > BigDecimal.ZERO
        } catch (NumberFormatException ignored) {
            return false
        }
    }

    private static String text(Object value) {
        String s = value?.toString()?.trim()
        return s ? s : null
    }
}
