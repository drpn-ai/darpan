package darpan.facade.reconciliation

import groovy.json.JsonOutput

import static darpan.facade.reconciliation.DiffDetailClassifier.*

/**
 * DAR-BE-413 parity oracle: the whole-document page, facets, summary and CSV exactly as they were before the streamed
 * reads replaced them (DiffDetailClassifier and OutputDescriptorSupport at darpan 8a3e9fd8), copied verbatim and kept
 * only for ResultStreamParityTests. Do not fix or tidy this code: its job is to stay the old behaviour.
 */
class LegacyWholeDocumentReads {
    // --- facets (mirror diffDetailBucketCounts + ruleSelectorOptions computeds) ---

    static Map<String, Integer> buildBucketCounts(List<Map> rows) {
        Map<String, Integer> counts = BUCKET_ORDER.collectEntries { [(it): 0] } as LinkedHashMap<String, Integer>
        rows.each { Map row ->
            String bucket = (String) row.bucket
            if (counts.containsKey(bucket)) counts.put(bucket, counts.get(bucket) + 1)
        }
        return counts
    }

    /**
     * DAR-BE-299: {@code rules} are the run's Rule rows; a rule with a name (DAR-BE-210) is shown by that name alone
     * (label = name, detail = ''), an unnamed one as "Rule N" over its formula. A difference's ruleId is the DRL rule
     * name, matched as RuleDiffSupport.fieldTally does.
     */
    static List<Map> buildRuleOptions(List<Map> rows, List rules = null) {
        Map<String, Object> ruleByKey = reconciliation.rule.RuleDiffSupport.ruleLookup(rules)
        List<Map> baseRows = rows.findAll { it.ruleFilterKey == BASE_RULE_FILTER_KEY }
        Map<String, Map> ruleEntries = new LinkedHashMap<>()
        rows.each { Map row ->
            if (row.ruleFilterKey == BASE_RULE_FILTER_KEY) return
            Map existing = ruleEntries.get(row.ruleFilterKey)
            if (existing != null) {
                existing.count = ((int) existing.count) + 1
                ((Set) existing.bucketKeys).add(row.bucket)
                if (!existing.detail && row.ruleLabel) existing.detail = row.ruleLabel
                return
            }
            ruleEntries.put((String) row.ruleFilterKey, [
                    key       : row.ruleFilterKey,
                    ruleId    : row.ruleId,
                    detail    : row.ruleLabel,
                    count     : 1,
                    bucketKeys: new LinkedHashSet([row.bucket]),
            ])
        }

        List<Map> options = []
        if (!baseRows.isEmpty()) {
            List<String> baseBuckets = BUCKET_ORDER.findAll { String bucket -> baseRows.any { it.bucket == bucket } }
            options.add([
                    key       : BASE_RULE_FILTER_KEY,
                    label     : 'Rule 0',
                    detail    : 'Base comparison',
                    count     : baseRows.size(),
                    bucketKeys: baseBuckets.isEmpty() ? ['file-1', 'file-2'] : baseBuckets,
            ])
        }
        int index = 0
        ruleEntries.values().each { Map entry ->
            String ruleName = normalizeText(ruleByKey.get(normalizeText(entry.ruleId))?.ruleName)
            options.add([
                    key       : entry.key,
                    label     : ruleName ?: resolveRuleOptionLabel((String) entry.ruleId, index + 1),
                    detail    : ruleName ? '' : (entry.detail ?: humanizeRuleIdentifier((String) entry.ruleId)),
                    count     : entry.count,
                    bucketKeys: BUCKET_ORDER.findAll { String bucket -> ((Set) entry.bucketKeys).contains(bucket) },
            ])
            index++
        }
        return options
    }

    // --- effective summary (mirror buildGeneratedOutputFromPayload summary derivation) ---

    private static Map summarizeMissingCounts(List differences, String file1Label, String file2Label) {
        int onlyInFile1Count = 0
        int onlyInFile2Count = 0
        differences.each { Object raw ->
            Map record = (raw instanceof Map) ? (Map) raw : [:]
            // resolveDiffBucket, not resolveMissingBucket: a duplicate row carries presentIn, which the missing-side
            // read alone would count as a record only that side holds.
            String bucket = resolveDiffBucket(record, file1Label, file2Label)
            if (bucket == 'file-1') onlyInFile2Count++
            else if (bucket == 'file-2') onlyInFile1Count++
        }
        return [onlyInFile1Count: onlyInFile1Count, onlyInFile2Count: onlyInFile2Count]
    }

    static Map buildEffectiveSummary(Map document, String file1Label, String file2Label) {
        List differences = (document?.get('differences') instanceof List) ? (List) document.get('differences') : []
        Map fileSummary = (document?.get('summary') instanceof Map) ? (Map) document.get('summary') : [:]
        Map missingCounts = summarizeMissingCounts(differences, file1Label, file2Label)

        def totalDifferences = (fileSummary.get('totalDifferences') != null)
                ? fileSummary.get('totalDifferences') : differences.size()
        def onlyInFile1Count = (fileSummary.get('onlyInFile1Count') != null)
                ? fileSummary.get('onlyInFile1Count') : missingCounts.onlyInFile1Count
        def onlyInFile2Count = (fileSummary.get('onlyInFile2Count') != null)
                ? fileSummary.get('onlyInFile2Count') : missingCounts.onlyInFile2Count

        return [
                totalDifferences            : totalDifferences,
                onlyInFile1Count            : onlyInFile1Count,
                onlyInFile2Count            : onlyInFile2Count,
                ruleDifferenceCount         : fileSummary.get('ruleDifferenceCount'),
                missingObjectDifferenceCount: fileSummary.get('missingObjectDifferenceCount'),
        ] + ((fileSummary.get('conclusions') instanceof Map) ? [conclusions: fileSummary.get('conclusions')] : [:])
    }

    // --- paging (mirror activeBucket/activeRule/filtered chain + useListPagination) ---

    private static int pageCountFor(int totalItems, int pageSize) {
        int normalizedTotal = Math.max(0, totalItems)
        int normalizedSize = pageSize < 1 ? 1 : pageSize
        return Math.max(1, (int) Math.ceil(normalizedTotal / (double) normalizedSize))
    }

    private static int clampPageIndex(int pageIndex, int pageCount) {
        int maxPageIndex = Math.max(0, pageCount - 1)
        int normalized = pageIndex < 0 ? 0 : pageIndex
        return Math.min(normalized, maxPageIndex)
    }

    /**
     * Classify every difference, apply the active bucket / rule / record-id-search filters, and return
     * the requested page plus (optionally) whole-document facets. Facets are computed over ALL rows
     * (unfiltered) to mirror the UI, where the selector counts never shrink with the active filter.
     */
    static Map buildDifferencesPage(Map document, String file1Label, String file2Label,
                                    List<String> requestedBuckets, String ruleFilterKey, String search,
                                    int pageIndex, int pageSize, boolean includeFacets, String conclusionCode = null,
                                    List rules = null) {
        List rawDifferences = (document?.get('differences') instanceof List) ? (List) document.get('differences') : []

        List<Map> classified = new ArrayList<>(rawDifferences.size())
        rawDifferences.eachWithIndex { Object rawRecord, int idx ->
            Map record = (rawRecord instanceof Map) ? (Map) rawRecord : [:]
            Map row = classifyRow(record, idx, file1Label, file2Label)
            row.put('record', record)
            classified.add(row)
        }

        List<String> activeBuckets = (requestedBuckets == null || requestedBuckets.isEmpty())
                ? new ArrayList<>(BUCKET_ORDER)
                : BUCKET_ORDER.findAll { requestedBuckets.contains(it) }
        // COMPAT (OC52, until the run result page knows the duplicate bucket; S99 removes it): a page that predates the
        // bucket showed duplicates under "rule", so a request naming "rule" but not "duplicate" still lists them.
        if (activeBuckets.contains('rule') && !activeBuckets.contains(DUPLICATE_BUCKET)) activeBuckets.add(DUPLICATE_BUCKET)
        String normalizedSearch = (search == null) ? '' : search.trim().toLowerCase()
        String effectiveRuleKey = normalizeText(ruleFilterKey) ?: ALL_RULE_FILTER_KEY

        String wantedConclusion = normalizeText(conclusionCode)
        List<Map> filtered = classified.findAll { Map row ->
            if (wantedConclusion && row.conclusionCode != wantedConclusion) return false
            if (!activeBuckets.contains(row.bucket)) return false
            if (effectiveRuleKey != ALL_RULE_FILTER_KEY && row.ruleFilterKey != effectiveRuleKey) return false
            if (normalizedSearch && !((String) row.recordId).toLowerCase().contains(normalizedSearch)) return false
            return true
        }

        int total = classified.size()
        int totalFiltered = filtered.size()
        int normalizedSize = pageSize < 1 ? 1 : pageSize
        int pageCount = pageCountFor(totalFiltered, normalizedSize)
        int safePageIndex = clampPageIndex(pageIndex, pageCount)
        int start = safePageIndex * normalizedSize
        int end = Math.min(start + normalizedSize, totalFiltered)
        List<Map> pageRows = (start < end) ? new ArrayList<>(filtered.subList(start, end)) : []

        Map result = [
                differences     : pageRows,
                pageIndex       : safePageIndex,
                pageSize        : normalizedSize,
                pageCount       : pageCount,
                totalDifferences: total,
                totalFiltered   : totalFiltered,
        ]
        if (includeFacets) {
            result.put('bucketCounts', buildBucketCounts(classified))
            result.put('ruleOptions', buildRuleOptions(classified, rules))
        }
        return result
    }

    static String renderDifferencesCsv(Map<String, Object> diffDocument) {
        List<Map<String, Object>> differences = ((diffDocument?.differences ?: []) as List)
                .collect { it instanceof Map ? (Map<String, Object>) it : [:] }
        List<String> csvColumns = legacySelectCsvColumns(differences)

        StringBuilder csv = new StringBuilder(csvColumns.join(","))
        if (!differences.isEmpty()) csv.append("\n")

        differences.eachWithIndex { Map<String, Object> difference, int index ->
            List<String> values = csvColumns.collect { String columnName ->
                Object rawValue = OutputDescriptorSupport.extractCsvValue(difference, columnName)
                if (columnName == "data" && rawValue != null && !(rawValue instanceof CharSequence)) {
                    rawValue = JsonOutput.toJson(rawValue)
                }
                OutputDescriptorSupport.csvEscape(rawValue?.toString() ?: "")
            }
            csv.append(values.join(","))
            if (index + 1 < differences.size()) csv.append("\n")
        }

        return csv.toString()
    }

    static List<String> legacySelectCsvColumns(List<Map<String, Object>> differences) {
        Map<String, Object> firstDifference = differences ? (differences[0] ?: [:]) : [:]
        if (firstDifference.containsKey("diffType") || firstDifference.containsKey("primaryId")) {
            return ReconciliationOutputSupport.RULESET_CSV_COLUMNS
        }
        return ReconciliationOutputSupport.LEGACY_CSV_COLUMNS
    }
}
