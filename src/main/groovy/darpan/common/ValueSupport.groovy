package darpan.common

import java.sql.Timestamp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.Objects

class ValueSupport {
    static String normalize(Object value) {
        return value?.toString()?.trim()
    }

    /**
     * S99-068: a stored zone id (TenantSetting.timeZone, a request's timeZone, an email's zone), trimmed; a blank or
     * unknown id reads as {@code fallback}. For an automation's own zone use AutomationWindows (a null automation zone
     * is the tenant's zone, not UTC).
     */
    static ZoneId zoneOr(Object rawZoneId, ZoneId fallback) {
        String id = normalize(rawZoneId)
        if (!id) return fallback
        try {
            return ZoneId.of(id)
        } catch (DateTimeException ignored) {
            return fallback
        }
    }

    /** S99-068: {@link #zoneOr} with UTC as the fallback. */
    static ZoneId zoneOrUtc(Object rawZoneId) {
        return zoneOr(rawZoneId, ZoneId.of("UTC"))
    }

    static String normalizeBlankToNull(Object value) {
        String normalized = normalize(value)
        return normalized ?: null
    }

    static String normalizeLower(Object value) {
        return normalize(value)?.toLowerCase(Locale.ROOT)
    }

    static String normalizeUpper(Object value) {
        return normalize(value)?.toUpperCase(Locale.ROOT)
    }

    static boolean normalizeBool(Object value, boolean defaultValue = false) {
        if (value == null) return defaultValue
        if (value instanceof Boolean) return (Boolean) value

        String normalized = normalizeLower(value)
        if (["y", "yes", "true", "1", "on"].contains(normalized)) return true
        if (["n", "no", "false", "0", "off"].contains(normalized)) return false
        return defaultValue
    }

    /**
     * value's text. DAR-BE-416: a decimal is written plain with its scale as written (1.25E+7 is 12500000, 96.90 stays
     * 96.90), unless it is too large to write out (BoundedDecimal, OC242), which keeps its own short text. What is written
     * is BoundedDecimal.exact's value, never the raw one: 0E-999999999 bounds as 0, and its own scale would write a billion
     * zeros.
     */
    static String stringify(Object value) {
        if (value instanceof BigDecimal) {
            BigDecimal bounded = BoundedDecimal.exact(value)
            if (bounded != null) return bounded.toPlainString()
        }
        return value == null ? null : value.toString()
    }

    static boolean valuesDiffer(Object left, Object right) {
        return !Objects.equals(left, right)
    }

    static Integer normalizeInt(Object value, Integer defaultValue = null) {
        if (value == null) return defaultValue
        if (value instanceof Number) return ((Number) value).intValue()

        String normalized = normalize(value)
        if (!normalized) return defaultValue
        try {
            return Integer.parseInt(normalized)
        } catch (NumberFormatException ignored) {
            return defaultValue
        }
    }

    static int boundedInt(Object value, int defaultValue, int minValue, int maxValue) {
        int normalized = normalizeInt(value, defaultValue)
        return Math.max(minValue, Math.min(maxValue, normalized))
    }

    static Long normalizeLong(Object value, Long defaultValue = null) {
        if (value == null) return defaultValue
        if (value instanceof Number) return ((Number) value).longValue()

        String normalized = normalize(value)
        if (!normalized) return defaultValue
        try {
            return Long.parseLong(normalized)
        } catch (NumberFormatException ignored) {
            return defaultValue
        }
    }

    static String sanitizeFileToken(Object value, String fallback) {
        String sanitized = normalize(value)?.replaceAll(/[^A-Za-z0-9._-]/, "_")
        return sanitized ?: fallback
    }

    static String sanitizePathFileName(Object value, String fallback) {
        String normalized = normalize(value)
        if (!normalized) return fallback

        List<String> pathParts = normalized.tokenize("/\\")
        String fileName = pathParts ? pathParts.last() : normalized
        return sanitizeFileToken(fileName, fallback)
    }

    static String sanitizeDisplayName(Object value, String fallback) {
        String sanitized = normalize(value)?.replaceAll(/[^A-Za-z0-9 _.-]/, "_")
        return sanitized ?: fallback
    }

    static String fileNameFromPath(Object value) {
        String normalized = normalize(value)
        if (!normalized) return null

        List<String> pathParts = normalized.tokenize("/\\")
        return pathParts ? pathParts.last() : normalized
    }

    /**
     * Whether {@code record} actually carries {@code fieldName} at all.
     *
     * <p>Ask this BEFORE {@link #readField} on anything that might be a Moqui EntityValue:
     * {@code EntityValueBase.get} THROWS an EntityException on a name the entity does not declare,
     * rather than returning null the way a Map does. Two run sources with different shapes reach the
     * same shared code — a saved run passes a Map carrying {@code sourceConfigType}, a scheduled run
     * passes a ReconciliationAutomationSource row that has no such column — so "is there one" and
     * "what is it" are genuinely different questions here.</p>
     */
    static boolean hasField(def record, String fieldName) {
        if (record == null || !fieldName) return false
        if (record instanceof Map) return ((Map) record).containsKey(fieldName)
        if (record.metaClass.respondsTo(record, "isField", String)) return record.isField(fieldName)
        return record.metaClass.hasProperty(record, fieldName) != null
    }

    /** {@link #readString} for a field that may not exist on this record shape; null when absent. */
    static String readOptionalString(def record, String fieldName) {
        return hasField(record, fieldName) ? normalize(readField(record, fieldName)) : null
    }

    static Object readField(def record, String fieldName) {
        if (record == null || !fieldName) return null
        // Map.get, not record[fieldName]: on a Groovy 4 Map, ["properties"] resolves to getProperties().
        if (record instanceof Map) return ((Map) record).get(fieldName)
        if (record.metaClass.respondsTo(record, "get", String)) return record.get(fieldName)
        return record."${fieldName}"
    }

    static String readString(def record, String fieldName) {
        return normalize(readField(record, fieldName))
    }

    /**
     * DAR-OPS-029 S99-045: the one timestamp reader (runSavedRunDiff, AutomationWindows and AutomationFacadeSupport each had
     * their own), taking the union of what they took. A Timestamp, Date, Instant, ZonedDateTime or LocalDateTime is read as
     * itself. Text (trimmed) is tried as an ISO instant ("...Z"), as JDBC "yyyy-mm-dd hh:mm:ss[.f]", the same with a T for the
     * space, then as an ISO local date-time (seconds optional), the last three in the JVM's zone. Blank is null; anything
     * else throws IllegalArgumentException naming the value.
     */
    static Timestamp toTimestamp(Object rawValue) {
        if (rawValue == null) return null
        if (rawValue instanceof Timestamp) return (Timestamp) rawValue
        if (rawValue instanceof Date) return new Timestamp(((Date) rawValue).time)
        if (rawValue instanceof Instant) return Timestamp.from((Instant) rawValue)
        if (rawValue instanceof ZonedDateTime) return Timestamp.from(((ZonedDateTime) rawValue).toInstant())
        if (rawValue instanceof LocalDateTime) return Timestamp.valueOf((LocalDateTime) rawValue)

        String normalized = normalize(rawValue)
        if (!normalized) return null
        List<Closure<Timestamp>> readings = [
                { -> Timestamp.from(Instant.parse(normalized)) },
                { -> Timestamp.valueOf(normalized) },
                { -> Timestamp.valueOf(normalized.replace("T", " ")) },
                { -> Timestamp.valueOf(LocalDateTime.parse(normalized)) },
        ]
        for (Closure<Timestamp> reading in readings) {
            try {
                return reading.call()
            } catch (Exception ignored) {
            }
        }
        throw new IllegalArgumentException("Invalid timestamp '${normalized}'".toString())
    }
}
