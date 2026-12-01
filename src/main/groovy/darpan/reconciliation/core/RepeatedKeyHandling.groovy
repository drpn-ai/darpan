package darpan.reconciliation.core

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-063 / DAR-BE-165 / DAR-BE-439. A compare side's duplicateKeyHandling: blank or FINDING (every record under a
 * repeated key is a finding and the key leaves the compare, the default), or SUM:<field>[,<field>] (the side's records
 * under one key are added up into one record before that split; see CompareDatasetSupport.sumRepeatedKeys). Pure, so
 * the save validator and the run read the stored value the same way.
 */
class RepeatedKeyHandling {

    /** CompareScopeSource.duplicateKeyHandling is text-short. */
    static final int MAX_LENGTH = 63

    /** [value: the stored form, null when blank] or [error: why, worded to follow "<side>'s repeated-key handling "]. */
    static Map<String, String> check(Object submitted) {
        String value = normalize(submitted)
        if (!value) return [value: null]
        String upper = value.toUpperCase()
        if (upper == "FINDING") return [value: "FINDING"]
        if (upper != "SUM" && !upper.startsWith("SUM:")) {
            return [error: "must be blank, FINDING or SUM:<fields>, got: ${value}".toString()]
        }
        List<String> fields = value.contains(":") ?
                value.substring(value.indexOf(":") + 1).split(",").collect { it.trim() }.findAll { it }.unique() : []
        if (!fields) return [error: "must name the fields to add up, as SUM:amount"]
        String bad = fields.find { !(it ==~ /[A-Za-z0-9_]+/) }
        if (bad) return [error: "a field to add up is a top-level name of letters, digits and _: ${bad}".toString()]
        String stored = "SUM:" + fields.join(",")
        if (stored.length() > MAX_LENGTH) return [error: "is longer than ${MAX_LENGTH} characters".toString()]
        return [value: stored]
    }

    /** The fields a stored SUM handling adds up, or null for any other (or unreadable) handling. */
    static List<String> sumFields(Object stored) {
        String value = check(stored).value
        return value?.startsWith("SUM:") ? (value.substring(4).split(",") as List<String>) : null
    }
}
