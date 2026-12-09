package darpan.facade.reconciliation

import darpan.facade.common.TenantAccessSupport
import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals

class ReconciliationMappingSupportTests {

    @Test
    void collectMemberIssuesRequiresSavedSchemaForAllMappings() {
        def ec = buildLookupEc([:])

        List<String> issues = ReconciliationMappingSupport.collectMemberIssues(ec, [
                systemEnumId     : "OMS",
                idFieldExpression: "order_id"
        ])

        assertEquals(1, issues.size())
        assertEquals("OMS is missing a saved schema.", issues[0].toString())
    }

    @Test
    void collectMemberIssuesRejectsUnsavedSchemaReferences() {
        def ec = buildLookupEc([
                "orders.schema.json": [
                        jsonSchemaId      : "JS_ORDER",
                        schemaName        : "orders.schema.json",
                        companyUserGroupId: "KREWE",
                        schemaText        : '{"type":"object","properties":{"order_id":{"type":"string"}}}'
                ]
        ])

        List<String> issues = ReconciliationMappingSupport.collectMemberIssues(ec, [
                systemEnumId     : "OMS",
                schemaFileName   : "missing.schema.json",
                idFieldExpression: "order_id"
        ])

        assertEquals(1, issues.size())
        assertEquals("OMS schema 'missing.schema.json' is not saved in Darpan.", issues[0].toString())
    }

    @Test
    void collectMemberIssuesRejectsSchemaOutsideActiveTenant() {
        def ec = buildLookupEc([
                "orders.schema.json": [
                        jsonSchemaId      : "JS_ORDER",
                        schemaName        : "orders.schema.json",
                        companyUserGroupId: "ACME",
                        schemaText        : '{"type":"object","properties":{"order_id":{"type":"string"}}}'
                ]
        ])

        List<String> issues = ReconciliationMappingSupport.collectMemberIssues(ec, [
                systemEnumId     : "OMS",
                schemaFileName   : "orders.schema.json",
                idFieldExpression: "order_id"
        ])

        assertEquals(1, issues.size())
        // DAR-BE-135: another tenant's schema reads exactly as an unsaved one.
        assertEquals("OMS schema 'orders.schema.json' is not saved in Darpan.", issues[0].toString())
    }

    private static Expando buildLookupEc(Map<String, Map<String, Object>> schemasByName) {
        return new Expando(
                entity: new LookupEntityFacadeStub(schemasByName: schemasByName),
                user: new UserStub(preferences: [(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY): "KREWE"]),
                message: new Expando(addError: { String ignored -> }),
                l10n: new Expando()
        )
    }

    static class UserStub {
        String userId = "EX_USER"
        Timestamp nowTimestamp = new Timestamp(System.currentTimeMillis())
        Map<String, Object> preferences = [:]

        Object getPreference(String preferenceKey) {
            return preferences[preferenceKey]
        }
    }

    static class LookupEntityFacadeStub {
        Map<String, Map<String, Object>> schemasByName = [:]

        FinderStub find(String entityName) {
            switch (entityName) {
                case "darpan.reconciliation.JsonSchema":
                    return new SchemaFinderStub(byName: schemasByName)
                case "moqui.security.UserGroupAndMember":
                    return new FinderStub(listResult: [
                            [userGroupId: "KREWE", userId: "EX_USER", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                    ])
                case "moqui.security.UserGroupMember":
                    return new FinderStub()
                case "moqui.basic.Enumeration":
                    return new EnumerationFinderStub()
                default:
                    return new FinderStub()
            }
        }
    }

    static class FinderStub {
        String currentId
        Map<String, Object> conditions = [:]
        List listResult = []

        FinderStub condition(String fieldName, Object value) {
            conditions[fieldName] = value
            return this
        }

        /** The admin-flag read's userGroupId IN (...) (DAR-BE-417); recorded like the 2-arg form, which list() ignores too. */
        FinderStub condition(String fieldName, String operator, Object value) {
            conditions[fieldName] = value
            return this
        }

        // DAR-OPS-029 S31: schema reads go through TenantScopedFinder, which disables authz on its own explicit tenant condition.
        FinderStub disableAuthz() {
            return this
        }

        FinderStub useCache(boolean useCache) {
            return this
        }

        FinderStub conditionDate(String fromField, String thruField, Object moment) {
            return this
        }

        Object one() {
            return null
        }

        List list() {
            return listResult
        }
    }

    static class EnumerationFinderStub extends FinderStub {
        @Override
        Object one() {
            String enumId = conditions.enumId?.toString()
            if (!enumId) return null
            return [enumId: enumId, enumCode: enumId, description: enumId]
        }
    }

    static class SchemaFinderStub extends FinderStub {
        Map<String, Map<String, Object>> byName = [:]

        @Override
        FinderStub condition(String fieldName, Object value) {
            currentId = value?.toString()
            conditions.clear()
            conditions[fieldName] = value
            return this
        }

        @Override
        Object one() {
            if (conditions.containsKey("jsonSchemaId")) {
                return byName.values().find { it.jsonSchemaId == conditions.jsonSchemaId }
            }
            if (conditions.containsKey("schemaName")) {
                return byName[conditions.schemaName]
            }
            return null
        }
    }
}
