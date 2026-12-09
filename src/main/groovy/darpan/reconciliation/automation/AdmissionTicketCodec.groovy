package darpan.reconciliation.automation

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import java.sql.Timestamp

/**
 * DAR-BE-410. execute#Automation's parameters as a ticket keeps them. A JSON number comes back as a Long, which skips Moqui's
 * String-to-Timestamp conversion (architect review 2026-12-09), so a Timestamp (or java.util.Date) is written as its epoch
 * milliseconds in a STRING, which ParameterInfo converts back; a java.sql.Date as yyyy-MM-dd. Nulls are left out.
 */
class AdmissionTicketCodec {
    static String encode(Map params) {
        Map<String, Object> out = new LinkedHashMap<>()
        (params ?: [:]).each { Object key, Object value ->
            if (value == null) return
            out.put(key as String, encodeValue(value))
        }
        return JsonOutput.toJson(out)
    }

    static Map<String, Object> decode(String json) {
        if (!json?.trim()) return [:]
        Object parsed = new JsonSlurper().parseText(json)
        return parsed instanceof Map ? new LinkedHashMap<String, Object>(parsed as Map) : [:]
    }

    private static Object encodeValue(Object value) {
        if (value instanceof java.sql.Date) return value.toString()
        if (value instanceof Timestamp || value instanceof java.util.Date) return String.valueOf(((java.util.Date) value).time)
        if (value instanceof Collection) return (value as Collection).collect { it == null ? null : encodeValue(it) }
        return value
    }
}
