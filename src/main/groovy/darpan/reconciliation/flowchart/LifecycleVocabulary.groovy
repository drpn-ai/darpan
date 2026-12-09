package darpan.reconciliation.flowchart

import darpan.facade.reconciliation.AutomationFacadeSupport
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import groovy.json.JsonSlurper

/**
 * DAR-BE-311 (audit 2026-11-18 row 2.14). What a lifecycle is built from, as data on its system's connector row
 * (lifecycleVocabularyJson), set by that system's own component (netsuite-darpan's seed for NETSUITE_SUITEQL), never
 * kept in core. Editable without a deploy; netsuite-darpan still checks every column where the query is built.
 */
class LifecycleVocabulary {

    static final String FIELD = "lifecycleVocabularyJson"
    static final String NOT_LOADED = "The NetSuite lifecycle words are not loaded (lifecycleVocabularyJson on NETSUITE_SUITEQL). Load the upgrade data, then try again."
    private static final String FIELD_NAME = /[A-Za-z][A-Za-z0-9]*/

    /**
     * What every record shows, [record field, SuiteQL column], in order: columns every NetSuite transaction has, list fields
     * by their display names (BUILTIN.DF), the date formatted so it never reads as "8/14/2026". internalId is the key.
     */
    final List<List<String>> columns

    private LifecycleVocabulary(List<List<String>> columns) {
        this.columns = columns.collect { it.asImmutable() }.asImmutable()
    }

    /** The NETSUITE_SUITEQL row's vocabulary. Not loaded or malformed: IllegalArgumentException with what is wrong. */
    static LifecycleVocabulary of(def ec) {
        Map<String, Object> connector = SourceSystemConnectorSupport.resolveBySystemEnumId(ec, AutomationFacadeSupport.NETSUITE_SUITEQL_SYSTEM_ENUM_ID)
        return parse(connector?.get(FIELD) as String)
    }

    /** As of, but the refusal goes to ec.message and the answer is null: for a service that returns [:] on an error. */
    static LifecycleVocabulary orError(def ec) {
        try {
            return of(ec)
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return null
        }
    }

    static LifecycleVocabulary parse(String json) {
        if (!json?.trim()) throw new IllegalArgumentException(NOT_LOADED)
        Object parsed
        try {
            parsed = new JsonSlurper().parseText(json)
        } catch (Exception e) {
            throw new IllegalArgumentException("${FIELD} is not JSON: ${e.message}".toString(), e)
        }
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("${FIELD} must be {columns: [[field, column]]}".toString())
        Object columns = ((Map) parsed).get("columns")
        if (!(columns instanceof List) || ((List) columns).isEmpty()) {
            throw new IllegalArgumentException("${FIELD} columns must list [field, column] pairs".toString())
        }
        Set<String> seen = [] as Set<String>
        List<List<String>> out = ((List) columns).collect { Object c ->
            if (!(c instanceof List) || ((List) c).size() != 2 || ((List) c).any { !(it instanceof String) || !((String) it).trim() }) {
                throw new IllegalArgumentException("${FIELD} column ${c} must be [field, column]".toString())
            }
            String field = ((List) c)[0]
            if (!(field ==~ FIELD_NAME)) throw new IllegalArgumentException("${FIELD} field '${field}' is not a field name".toString())
            if (!seen.add(field)) throw new IllegalArgumentException("${FIELD} names '${field}' twice".toString())
            return [field, ((List) c)[1] as String]
        }
        if (out[0][0] != "internalId") throw new IllegalArgumentException("${FIELD} columns must start with internalId, the record's key".toString())
        return new LifecycleVocabulary(out)
    }
}
