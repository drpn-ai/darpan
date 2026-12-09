package darpan.reconciliation.core

import groovy.json.JsonSlurper

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-421: JSON id expressions read against a saved JSON schema. Moved out of ReconciliationMappingSupport, which goes
 * with the mapping path, because the rule-set run services (create#RuleSetRun, save#RuleSetRun, the run editor) and the
 * saved-run list use them too. Pure: no ec, no entities.
 */
class JsonIdPathSupport {

    static boolean isResolvableJsonIdExpression(String idFieldExpression, String schemaText) {
        String normalizedExpression = normalizeMappingJsonIdExpression(idFieldExpression)
        if (!normalizedExpression || !schemaText?.trim()) return false

        // DAR-OPS-029 S99-023: a malformed saved schema is not resolvable; it used to throw through list#SavedRuns/list#Mappings.
        def schemaDocument
        try {
            schemaDocument = new JsonSlurper().parseText(schemaText)
        } catch (groovy.json.JsonException ignored) {
            return false
        }
        if (!normalizedExpression.startsWith('$')) {
            String propertyName = extractJsonPropertyName(normalizedExpression)
            return propertyName ? schemaContainsProperty(schemaDocument, propertyName, [] as Set<Integer>) : false
        }

        List<String> pathTokens = tokenizeJsonPath(normalizedExpression)
        if (pathTokens.isEmpty()) return false
        return pathExistsInSchema(schemaDocument, schemaDocument, pathTokens, 0, [] as Set<String>)
    }

    static String normalizeBaseIdFieldExpression(String rawExpression) {
        String normalized = normalize(rawExpression)
        if (!normalized) return null
        int separatorIndex = normalized.indexOf("|")
        return separatorIndex >= 0 ? normalize(normalized.substring(0, separatorIndex)) : normalized
    }

    static String normalizeMappingJsonIdExpression(String rawExpression) {
        String normalized = normalizeBaseIdFieldExpression(rawExpression)
        if (!normalized) return null

        String normalizedArraySegments = normalized
                .replaceAll(/\[(\d+)\]/, "[*]")
                .replace(".[*]", "[*]")
        if (normalizedArraySegments.startsWith('$')) return normalizedArraySegments
        if (!normalizedArraySegments.contains(".") && !normalizedArraySegments.contains("[")) return normalizedArraySegments

        List<String> segments = normalizedArraySegments.tokenize(".")
                .collect { segment -> segment?.trim() }
                .findAll { segment -> segment }
        if (segments.isEmpty()) return normalizedArraySegments

        StringBuilder builder = new StringBuilder("\$")
        segments.each { String segment ->
            if (segment.startsWith("[")) {
                builder.append(segment)
            } else {
                builder.append(".").append(segment)
            }
        }
        return builder.toString()
    }

    static String normalizeEditableFieldPath(Object rawExpression) {
        String rawValue = rawExpression?.toString()
        return normalizeMappingJsonIdExpression(rawValue) ?: normalizeBaseIdFieldExpression(rawValue)
    }

    static String extractJsonPropertyName(String rawExpression) {
        String normalized = normalizeMappingJsonIdExpression(rawExpression)
        if (!normalized) return null
        if (!normalized.startsWith('$')) return normalized

        String withoutArrayHints = normalized.replace("[*]", "")
        List<String> segments = withoutArrayHints.tokenize(".")
                .collect { segment -> segment?.trim() }
                .findAll { segment -> segment && segment != '$' }
                .collect { segment -> segment.startsWith('$') ? segment.substring(1) : segment }
                .findAll { segment -> segment }
        return segments ? segments.last() : null
    }

    protected static List<String> tokenizeJsonPath(String rawExpression) {
        String normalized = normalizeMappingJsonIdExpression(rawExpression)
        if (!normalized?.startsWith('$')) return []

        String path = normalized.substring(1).trim()
        if (!path) return []

        String normalizedPath = path.replace("[*]", ".[*]")
        return normalizedPath.tokenize(".")
                .collect { segment -> segment?.trim() }
                .findAll { segment -> segment }
    }

    protected static boolean pathExistsInSchema(Object rootSchema, Object node, List<String> pathTokens, int index, Set<String> visited) {
        if (index >= pathTokens.size()) return true
        if (node == null) return false

        Object actualNode = dereferenceSchemaNode(rootSchema, node)
        String visitKey = "${System.identityHashCode(actualNode)}:${index}"
        if (!visited.add(visitKey)) return false

        if (actualNode instanceof Map) {
            Map nodeMap = (Map) actualNode
            String token = pathTokens[index]
            Object itemsNode = nodeMap.get("items")

            if (token == "[*]") {
                if (itemsNode == null) return false
                return pathExistsInSchema(rootSchema, itemsNode, pathTokens, index + 1, visited)
            }

            Object properties = nodeMap.get("properties")
            if (properties instanceof Map && ((Map) properties).containsKey(token)) {
                return pathExistsInSchema(rootSchema, ((Map) properties).get(token), pathTokens, index + 1, visited)
            }

            // Spark path expressions in existing mappings are often written relative to each row object,
            // even when the source schema root is an array.
            if (itemsNode != null && pathExistsInSchema(rootSchema, itemsNode, pathTokens, index, visited)) {
                return true
            }

            for (String compositeKey in ["allOf", "anyOf", "oneOf"]) {
                Object variants = nodeMap.get(compositeKey)
                if (variants instanceof List && ((List) variants).any { child ->
                    pathExistsInSchema(rootSchema, child, pathTokens, index, visited)
                }) {
                    return true
                }
            }
            return false
        }

        if (actualNode instanceof List) {
            return ((List) actualNode).any { child -> pathExistsInSchema(rootSchema, child, pathTokens, index, visited) }
        }

        return false
    }

    protected static Object dereferenceSchemaNode(Object rootSchema, Object node) {
        if (!(node instanceof Map)) return node

        Object ref = ((Map) node).get('$ref')
        if (!(ref instanceof CharSequence)) return node

        String refValue = ref.toString()
        if (!refValue.startsWith("#/")) return node

        Object current = rootSchema
        for (String rawPart in refValue.substring(2).split("/")) {
            String part = rawPart.replace("~1", "/").replace("~0", "~")
            if (!(current instanceof Map)) return node
            current = ((Map) current).get(part)
        }
        return current ?: node
    }

    protected static boolean schemaContainsProperty(Object node, String propertyName, Set<Integer> visited) {
        if (node == null || !propertyName) return false

        int nodeIdentity = System.identityHashCode(node)
        if (!visited.add(nodeIdentity)) return false

        if (node instanceof Map) {
            Map nodeMap = (Map) node
            Object properties = nodeMap.get("properties")
            if (properties instanceof Map) {
                Map propertyMap = (Map) properties
                if (propertyMap.containsKey(propertyName)) return true
                if (propertyMap.values().any { child -> schemaContainsProperty(child, propertyName, visited) }) return true
            }

            Object items = nodeMap.get("items")
            if (items != null && schemaContainsProperty(items, propertyName, visited)) return true

            for (String compositeKey in ["allOf", "anyOf", "oneOf"]) {
                Object variants = nodeMap.get(compositeKey)
                if (variants instanceof List && ((List) variants).any { child -> schemaContainsProperty(child, propertyName, visited) }) {
                    return true
                }
            }
        } else if (node instanceof List) {
            return ((List) node).any { child -> schemaContainsProperty(child, propertyName, visited) }
        }

        return false
    }
}
