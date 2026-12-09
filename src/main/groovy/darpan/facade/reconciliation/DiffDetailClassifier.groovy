package darpan.facade.reconciliation

import groovy.json.JsonSlurper

/**
 * Audit 2026-06-11 #21 — server-side diff pagination.
 *
 * Authoritative port of the diff-detail classification, faceting, filtering, and paging that used to
 * live ONLY in darpan-ui (ReconciliationRunResultPage.vue / reconciliationDisplay.ts). Moving it here
 * is what lets the run-result page request a bounded page of differences instead of loading, parsing,
 * and holding the entire diff file in the browser heap — the prior design did
 * {@code JSON.parse(contentText)} on the whole file, which does not scale to enterprise-size runs.
 *
 * Behaviour is kept byte-faithful to the UI helpers; {@code DiffDetailClassifierTests} locks the
 * mapping. If the UI classification/labelling logic changes, re-check parity here.
 *
 * Pure: no EC, no IO. {@link ReconciliationOutputSupport#getGeneratedOutputDifferences} owns access
 * control + file reading and delegates the row math to this class.
 */
class DiffDetailClassifier {

    /**
     * Disjoint, and every row sits in exactly one (S01a): the missing rows of each side, the duplicate-key rows
     * (DUPLICATE_IN_FILE_n and their _PAIRED partners, the compare's duplicateDifferenceCount), and the rule rows.
     */
    static final List<String> BUCKET_ORDER = ['file-1', 'file-2', 'duplicate', 'rule']
    static final String DUPLICATE_BUCKET = 'duplicate'
    static final String ALL_RULE_FILTER_KEY = 'all'
    static final String BASE_RULE_FILTER_KEY = 'base-diff'

    // --- normalize helpers (mirror reconciliationDisplay.ts normalizeDisplayText / normalizeDisplayToken) ---

    static String normalizeText(Object value) {
        return (value instanceof CharSequence) ? value.toString().trim() : ''
    }

    static String normalizeToken(Object value) {
        return normalizeText(value)
                .toLowerCase()
                .replaceAll(/[^a-z0-9]+/, '_')
                .replaceAll(/^_+|_+$/, '')
    }

    // --- per-record classification (mirror ReconciliationRunResultPage.vue helpers) ---

    static String resolveDiffType(Map record) {
        return normalizeText(record.get('diffType') ?: record.get('type'))
    }

    private static Object firstRecordValue(Object record, List<String> keys) {
        if (!(record instanceof Map)) return null
        Map source = (Map) record
        for (String key : keys) {
            Object value = source.get(key)
            if (value != null && value.toString().trim()) return value
        }
        return null
    }

    static Object parseDiffData(Object rawData) {
        if (!(rawData instanceof CharSequence)) return rawData
        try {
            return new JsonSlurper().parseText(rawData.toString())
        } catch (Exception ignored) {
            return rawData
        }
    }

    static String resolveDiffRecordId(Map record, int rowIndex) {
        Object id = record.get('id')
        if (id != null && id.toString().trim()) return id.toString().trim()
        Object primaryId = record.get('primaryId')
        if (primaryId != null && primaryId.toString().trim()) return primaryId.toString().trim()
        Object candidate = firstRecordValue(record.get('data'),
                ['primaryId', 'record_id', 'recordId', 'compare_id', 'compareId', 'id'])
        if (candidate != null) return candidate.toString().trim()
        return "row-${rowIndex + 1}".toString()
    }

    private static String resolveMissingBucket(Map record, String file1Label, String file2Label) {
        // The verify passes' side first (S99-063): the compare's own diffType, then a label the two sides don't share.
        // Two sides of one system share a label (NetSuite vs NetSuite), so a label match alone would read every row as
        // missing from side 1 (gorjana R12, DAR-BE-120).
        String side = DiffDocumentStreamSupport.missingSide(record, file1Label, file2Label)
        if (side == DiffDocumentStreamSupport.FILE_1) return 'file-1'
        if (side == DiffDocumentStreamSupport.FILE_2) return 'file-2'

        // Display fallback where missingSide declines to guess (shared or blank labels, no missingIn): the page still
        // places the row; the first matching label wins.
        String missingToken = normalizeToken(record.get('missingIn'))
        String file1Token = normalizeToken(file1Label)
        String file2Token = normalizeToken(file2Label)
        String typeToken = normalizeToken(resolveDiffType(record))
        String presentToken = normalizeToken(record.get('presentIn'))
        if (missingToken && missingToken == file1Token) return 'file-1'
        if (missingToken && missingToken == file2Token) return 'file-2'
        if (file1Token && typeToken.contains("missing_in_${file1Token}".toString())) return 'file-1'
        if (file2Token && typeToken.contains("missing_in_${file2Token}".toString())) return 'file-2'
        if (presentToken && presentToken == file1Token) return 'file-2'
        if (presentToken && presentToken == file2Token) return 'file-1'
        return 'rule'
    }

    /** DAR-BE-063: a key the side holds more than once (DUPLICATE_IN_FILE_n), or that key's partner row (_PAIRED, D5). */
    static boolean isDuplicateDiffRecord(Map record) {
        return normalizeToken(resolveDiffType(record)).startsWith('duplicate_in_')
    }

    static boolean isMissingDiffRecord(Map record) {
        // A duplicate-key row carries presentIn, but nothing is missing.
        if (isDuplicateDiffRecord(record)) return false
        String typeToken = normalizeToken(resolveDiffType(record))
        return (normalizeText(record.get('missingIn'))
                || normalizeText(record.get('presentIn'))
                || typeToken.startsWith('missing_in_'))
    }

    static String resolveDiffBucket(Map record, String file1Label, String file2Label) {
        if (isDuplicateDiffRecord(record)) return DUPLICATE_BUCKET
        if (isMissingDiffRecord(record)) return resolveMissingBucket(record, file1Label, file2Label)
        return 'rule'
    }

    static String humanizeRuleIdentifier(String ruleId) {
        String normalized = normalizeText(ruleId)
        if (!normalized) return 'Rule difference'
        return normalized
                .replaceAll(/[_-]+/, ' ')
                .replaceAll(/\s+/, ' ')
                .trim()
                .toLowerCase()
                .replaceAll(/\b\w/) { String match -> match.toUpperCase() }
    }

    static String resolveRuleOptionLabel(String ruleId, int fallbackIndex) {
        String normalized = normalizeText(ruleId)
        // DAR-BE-063 (review I2): the duplicate-key class is not a numbered rule — its type ends in a digit
        // (DUPLICATE_IN_FILE_2) and would otherwise read "Rule 2" beside a real rule numbered 2.
        if (normalizeToken(normalized).startsWith('duplicate_in_')) return 'Duplicates'
        def numbered = (normalized =~ /(?i)(?:^|[_\-\s])rule[_\-\s]*(\d+)$/)
        if (numbered.find()) return "Rule ${new BigInteger(numbered.group(1)).toString()}".toString()
        def trailing = (normalized =~ /(?:^|[_\-\s])(\d+)$/)
        if (trailing.find()) return "Rule ${new BigInteger(trailing.group(1)).toString()}".toString()
        return "Rule ${fallbackIndex}".toString()
    }

    private static String resolveRuleRowDetail(Map record, String fallbackRuleId, String file1Label = null, String file2Label = null) {
        return normalizeText(record.get('ruleLabel')) ?:
                normalizeText(record.get('ruleName')) ?:
                        normalizeText(record.get('ruleDescription')) ?:
                                // DAR-BE-155: a field rule reads both ways, each key beside its system.
                                reconciliation.rule.RuleDiffSupport.twoWayLabel(normalizeText(record.get('field')), file1Label, file2Label) ?:
                                        normalizeText(record.get('message')) ?:
                                                humanizeRuleIdentifier(fallbackRuleId)
    }

    static Map resolveRuleDescriptor(Map record, String bucket, int rowIndex, String file1Label = null, String file2Label = null) {
        // A missing row is the base comparison; a duplicate row keeps its own class (one 'Duplicates' option per side).
        if (bucket == 'file-1' || bucket == 'file-2') {
            return [ruleFilterKey: BASE_RULE_FILTER_KEY, ruleId: BASE_RULE_FILTER_KEY, ruleLabel: 'Base comparison']
        }
        String ruleId = normalizeText(record.get('ruleId')) ?:
                normalizeText(record.get('ruleName')) ?:
                        resolveDiffType(record) ?:
                                "rule-${rowIndex + 1}".toString()
        String ruleFilterKey = normalizeToken(ruleId) ?: "rule_${rowIndex + 1}".toString()
        return [ruleFilterKey: ruleFilterKey, ruleId: ruleId, ruleLabel: resolveRuleRowDetail(record, ruleId, file1Label, file2Label)]
    }

    /** Mirror of normalizeDiffDetailRows() per-row mapping (minus presentational detailValue, kept in the UI). */
    static Map classifyRow(Map record, int index, String file1Label, String file2Label) {
        Object parsedData = parseDiffData(record.get('data'))
        Map recordWithParsedData = new LinkedHashMap(record)
        recordWithParsedData.put('data', parsedData)
        String bucket = resolveDiffBucket(record, file1Label, file2Label)
        Map ruleDescriptor = resolveRuleDescriptor(record, bucket, index, file1Label, file2Label)
        String recordId = resolveDiffRecordId(recordWithParsedData, index)
        return [
                rowKey       : "${bucket}-${recordId}-${index}".toString(),
                recordId     : recordId,
                bucket       : bucket,
                ruleFilterKey: ruleDescriptor.ruleFilterKey,
                ruleId       : ruleDescriptor.ruleId,
                ruleLabel    : ruleDescriptor.ruleLabel,
                // DAR-UI-044: the conclusion the run drew, or null on a run without conclusion rules.
                conclusionCode: (record.get('conclusion') instanceof Map) ? normalizeText(((Map) record.get('conclusion')).get('code')) : null,
        ]
    }

    /**
     * DAR-BE-413: the run result page, its facets and the effective summary from ONE pass over a result's rows, one row
     * in memory at a time (a document runs to GBs). Feed each row to {@link #accept} in document order, then read
     * {@link #page} and {@link #effectiveSummary}. Held: at most two pages of rows (the requested window, and the newest
     * page block for a request past the end, which is clamped to the last page), the bucket counts and one entry per rule.
     *
     * Filters (active buckets / rule selector / record-id search / conclusion) narrow the page; the facets count every row,
     * unfiltered, so the selector counts never shrink with the active filter (as the UI did).
     */
    static class DifferencesPass {
        private final String file1Label
        private final String file2Label
        private final List<String> activeBuckets
        private final String ruleKey
        private final String search
        private final String conclusion
        private final int pageIndex
        private final int pageSize
        private final boolean includeFacets

        private int index = 0
        private int total = 0
        private int totalFiltered = 0
        // DAR-BE-427 (Aditi 2026-12-09): expected rows are listed, marked expected, and counted in no facet but this one.
        private int expectedCount = 0
        private String expectedMode = null
        private final List<Map> window = []
        private List<Map> newestBlock = []
        private final Map<String, Integer> bucketCounts = BUCKET_ORDER.collectEntries { [(it): 0] } as LinkedHashMap<String, Integer>
        private int baseCount = 0
        private final Set<String> baseBuckets = new HashSet<>()
        private final Map<String, Map> ruleEntries = new LinkedHashMap<>()
        // DAR-BE-450: the saved run's acknowledged record keys and the state the page asks for (open, acknowledged, or all).
        private Set<String> acknowledgedKeys = Collections.emptySet()
        private String state = null
        private int acknowledgedCount = 0

        DifferencesPass(String file1Label, String file2Label, List<String> requestedBuckets, String ruleFilterKey, String search,
                        int pageIndex, int pageSize, boolean includeFacets, String conclusionCode = null) {
            this.file1Label = file1Label
            this.file2Label = file2Label
            List<String> buckets = (requestedBuckets == null || requestedBuckets.isEmpty())
                    ? new ArrayList<>(BUCKET_ORDER)
                    : BUCKET_ORDER.findAll { requestedBuckets.contains(it) }
            // COMPAT (OC52, until the run result page knows the duplicate bucket; S99 removes it): a page that predates the
            // bucket showed duplicates under "rule", so a request naming "rule" but not "duplicate" still lists them.
            if (buckets.contains('rule') && !buckets.contains(DUPLICATE_BUCKET)) buckets.add(DUPLICATE_BUCKET)
            this.activeBuckets = buckets
            this.ruleKey = normalizeText(ruleFilterKey) ?: ALL_RULE_FILTER_KEY
            this.search = (search == null) ? '' : search.trim().toLowerCase()
            this.conclusion = normalizeText(conclusionCode)
            this.pageIndex = Math.max(0, pageIndex)
            this.pageSize = pageSize < 1 ? 1 : pageSize
            this.includeFacets = includeFacets
        }

        /**
         * DAR-BE-450. The records a person acknowledged on this saved run, and the state filter: 'open' keeps the rest,
         * 'acknowledged' only these, anything else every row. Each row says whether it is acknowledged; the state counts,
         * like the other facets, count every row.
         */
        DifferencesPass withAcknowledged(Set<String> keys, String requestedState) {
            this.acknowledgedKeys = keys ?: Collections.<String>emptySet()
            String wanted = normalizeText(requestedState)
            this.state = (wanted == 'open' || wanted == 'acknowledged') ? wanted : null
            return this
        }

        /**
         * DAR-BE-427. Which rows the page lists: 'exclude' only the rows that count, 'only' only the expected ones (a row
         * its conclusion marks counted false), anything else every row (as before). The facets count the same either way.
         */
        DifferencesPass withExpected(String mode) {
            String wanted = normalizeText(mode)
            this.expectedMode = (wanted == 'exclude' || wanted == 'only') ? wanted : null
            return this
        }

        void accept(Map record) {
            Map row = classifyRow(record, index++, file1Label, file2Label)
            row.put('record', record)
            boolean counted = DiffDocumentStreamSupport.counts(record)
            row.put('expected', !counted)
            boolean acknowledged = acknowledgedKeys.contains((String) row.recordId)
            row.put('acknowledged', acknowledged)
            if (counted) {
                total++
                if (acknowledged) acknowledgedCount++
                String bucket = (String) row.bucket
                if (bucketCounts.containsKey(bucket)) bucketCounts.put(bucket, bucketCounts.get(bucket) + 1)
                if (includeFacets) tallyRule(row)
            } else {
                expectedCount++
            }
            if (!matches(row)) return
            int block = totalFiltered.intdiv(pageSize)
            if (totalFiltered % pageSize == 0) newestBlock = []
            newestBlock.add(row)
            if (block == pageIndex) window.add(row)
            totalFiltered++
        }

        private boolean matches(Map row) {
            if (expectedMode == 'exclude' && row.expected) return false
            if (expectedMode == 'only' && !row.expected) return false
            if (state == 'open' && row.acknowledged) return false
            if (state == 'acknowledged' && !row.acknowledged) return false
            if (conclusion && row.conclusionCode != conclusion) return false
            if (!activeBuckets.contains(row.bucket)) return false
            if (ruleKey != ALL_RULE_FILTER_KEY && row.ruleFilterKey != ruleKey) return false
            return !search || ((String) row.recordId).toLowerCase().contains(search)
        }

        private void tallyRule(Map row) {
            if (row.ruleFilterKey == BASE_RULE_FILTER_KEY) {
                baseCount++
                baseBuckets.add((String) row.bucket)
                return
            }
            Map existing = ruleEntries.get(row.ruleFilterKey)
            if (existing == null) {
                ruleEntries.put((String) row.ruleFilterKey, [key: row.ruleFilterKey, ruleId: row.ruleId, detail: row.ruleLabel, count: 1,
                                                            bucketKeys: new HashSet([row.bucket])])
                return
            }
            existing.count = ((int) existing.count) + 1
            ((Set) existing.bucketKeys).add(row.bucket)
            if (!existing.detail && row.ruleLabel) existing.detail = row.ruleLabel
        }

        /**
         * The requested page; a page past the end is clamped to the last one. With facets: bucketCounts, and ruleOptions
         * (DAR-BE-299: {@code rules} are the run's Rule rows; a rule with a name (DAR-BE-210) is shown by that name alone,
         * label = name and detail = '', an unnamed one as "Rule N" over its formula; a difference's ruleId is the DRL rule
         * name, matched as RuleDiffSupport.fieldTally does).
         */
        Map page(List rules = null) {
            int pageCount = Math.max(1, (int) Math.ceil(totalFiltered / (double) pageSize))
            int safePageIndex = Math.min(pageIndex, pageCount - 1)
            Map result = [
                    differences     : safePageIndex == pageIndex ? new ArrayList<>(window) : new ArrayList<>(newestBlock),
                    pageIndex       : safePageIndex,
                    pageSize        : pageSize,
                    pageCount       : pageCount,
                    totalDifferences: total,
                    totalFiltered   : totalFiltered,
            ]
            if (includeFacets) {
                result.put('bucketCounts', new LinkedHashMap<>(bucketCounts))
                result.put('ruleOptions', ruleOptions(rules))
                result.put('stateCounts', [open: total - acknowledgedCount, acknowledged: acknowledgedCount, all: total])
                result.put('expectedCount', expectedCount)
            }
            return result
        }

        private List<Map> ruleOptions(List rules) {
            Map<String, Object> ruleByKey = reconciliation.rule.RuleDiffSupport.ruleLookup(rules)
            List<Map> options = []
            if (baseCount > 0) {
                options.add([key: BASE_RULE_FILTER_KEY, label: 'Rule 0', detail: 'Base comparison', count: baseCount,
                             bucketKeys: BUCKET_ORDER.findAll { baseBuckets.contains(it) }])
            }
            int index = 0
            ruleEntries.values().each { Map entry ->
                String ruleName = normalizeText(ruleByKey.get(normalizeText(entry.ruleId))?.ruleName)
                options.add([
                        key       : entry.key,
                        label     : ruleName ?: resolveRuleOptionLabel((String) entry.ruleId, index + 1),
                        detail    : ruleName ? '' : (entry.detail ?: humanizeRuleIdentifier((String) entry.ruleId)),
                        count     : entry.count,
                        bucketKeys: BUCKET_ORDER.findAll { ((Set) entry.bucketKeys).contains(it) },
                ])
                index++
            }
            return options
        }

        /**
         * The page's summary: the document's own summary counts where it has them, else the rows' (a row missing from side 1
         * is a record only side 2 holds, and vice versa; duplicate rows are neither).
         */
        Map effectiveSummary(Map fileSummary) {
            Map s = fileSummary ?: [:]
            return [
                    totalDifferences            : s.get('totalDifferences') != null ? s.get('totalDifferences') : total,
                    onlyInFile1Count            : s.get('onlyInFile1Count') != null ? s.get('onlyInFile1Count') : bucketCounts.get('file-2'),
                    onlyInFile2Count            : s.get('onlyInFile2Count') != null ? s.get('onlyInFile2Count') : bucketCounts.get('file-1'),
                    ruleDifferenceCount         : s.get('ruleDifferenceCount'),
                    missingObjectDifferenceCount: s.get('missingObjectDifferenceCount'),
            ] + ((s.get('conclusions') instanceof Map) ? [conclusions: s.get('conclusions')] : [:])
        }
    }
}
