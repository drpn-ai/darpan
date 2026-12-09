package darpan.audit

/**
 * DAR-BE-401 (S13 RD1). What one check run says about each (statement, record), as record#CheckOutcome takes it:
 *
 *   verdicts: [scope: keys the run read and judged at all,
 *              absentKeys: keys no statement of this run could judge (DAR-BE-116 old-side rows, hand-off held rows,
 *                          rows a verify pass could not check, DAR-BE-447 (4)),
 *              statements: [[statementCode, judged (default true), broken: [finding maps], absentKeys, cleanReasons:
 *                            [recordKey: [conclusionEnumId, diagnosisText, headline]]]]]
 *
 * A finding is CLEAN, and closes, only when its own statement has an entry that judged it (and is not turned off), its
 * record is in scope, and the record is neither broken nor absent for that statement. A statement with no entry is absent:
 * a producer that forgets one closes none of its findings, where the old set arithmetic (examined - reported - unjudged)
 * closed them all. Pure: the ledger reads the check's statements and passes them in.
 */
class AuditVerdicts {

    /**
     * [error] when the verdicts name a statement the check does not test, one twice, a broken finding under another
     * statement, or a broken finding under a statement that did not judge; else the index isClean and the rest read.
     */
    static Map index(Map verdicts, Map<String, String> statementIdByCode, Collection<String> inactiveStatementIds) {
        Set<String> inactive = new HashSet<String>((inactiveStatementIds ?: [])*.toString())
        Map<String, Map> byStatementId = [:]
        for (Object raw in (List) (verdicts?.get("statements") ?: [])) {
            Map entry = raw instanceof Map ? (Map) raw : [:]
            String code = entry.statementCode as String
            String statementId = code ? statementIdByCode?.get(code) : null
            if (!statementId) return [error: "The check does not test statement ${code}".toString()]
            if (byStatementId.containsKey(statementId)) return [error: "Statement ${code} has two verdicts".toString()]
            boolean judged = entry.judged != false
            List<Map> broken = (List<Map>) (entry.broken ?: [])
            if (!judged && broken) return [error: "Statement ${code} is marked unjudged, so it cannot report findings".toString()]
            Object other = broken.find { it?.statementCode && it.statementCode != code }?.statementCode
            if (other) return [error: "A finding of statement ${other} is filed under ${code}".toString()]
            byStatementId.put(statementId, [code       : code,
                                            judged     : judged && !inactive.contains(statementId),
                                            brokenKeys : broken.collect { it?.recordKey as String } as Set<String>,
                                            absentKeys : ((entry.absentKeys ?: []) as Collection).collect { it as String } as Set<String>,
                                            cleanReasons: (Map) (entry.cleanReasons ?: [:])])
        }
        Set<String> scope = verdicts?.get("scope") instanceof Set ? (Set<String>) verdicts.get("scope") :
                new HashSet<String>(((verdicts?.get("scope") ?: []) as Collection).collect { it as String })
        Set<String> absent = new HashSet<String>(((verdicts?.get("absentKeys") ?: []) as Collection).collect { it as String })
        return [scope: scope, absentKeys: absent, byStatementId: byStatementId]
    }

    /** Whether the open finding of statementId for recordKey is clean in this run (see the class comment). */
    static boolean isClean(Map index, String statementId, String recordKey) {
        Map entry = (Map) ((Map) index.byStatementId).get(statementId)
        if (entry == null || !entry.judged) return false
        if (!((Set) index.scope).contains(recordKey) || ((Set) index.absentKeys).contains(recordKey)) return false
        return !((Set) entry.brokenKeys).contains(recordKey) && !((Set) entry.absentKeys).contains(recordKey)
    }

    /** The statements this run judged: the only ones whose open findings can close. */
    static Set<String> judgedStatementIds(Map index) {
        return ((Map<String, Map>) index.byStatementId).findAll { it.value.judged }.keySet() as Set<String>
    }

    /** The reason this run gives for recordKey under statementId only; null when it gives none there. */
    static Map reasonFor(Map index, String statementId, String recordKey) {
        Map entry = (Map) ((Map) index.byStatementId).get(statementId)
        Object why = entry?.cleanReasons?.get(recordKey)
        return why instanceof Map ? (Map) why : null
    }

    /** Every key the run looked at, judged or not (DAR-BE-444 a: an open finding outside these was not read again). */
    static Set<String> seenKeys(Map index) {
        Set<String> seen = new HashSet<String>((Set<String>) index.scope)
        seen.addAll((Set<String>) index.absentKeys)
        ((Map<String, Map>) index.byStatementId).values().each { seen.addAll((Set<String>) it.absentKeys) }
        return seen
    }

    /** Every broken finding, each carrying its statementCode. */
    static List<Map> brokenFindings(Map verdicts) {
        List<Map> out = []
        ((List) (verdicts?.get("statements") ?: [])).each { Object raw ->
            Map entry = (Map) raw
            ((List<Map>) (entry.broken ?: [])).each { Map f -> out << ([statementCode: entry.statementCode] + f) }
        }
        return out
    }

    /**
     * The producer's side of DAR-BE-294: a statement's reason for a record is built and kept only when the ledger can use it
     * (wanted: the keys of the check's open findings and of its fixed ones with no reason yet; null keeps every reason), so a run that explains
     * 100k records holds a few hundred reasons. The caller decides which row's reason wins (AuditAutomationSupport.keeps).
     */
    static void keepReason(Map<String, Map<String, Map>> reasons, Set<String> wanted, String statementCode, String recordKey,
                           Closure<Map> reason) {
        if (!recordKey || (wanted != null && !wanted.contains(recordKey))) return
        Map<String, Map> own = reasons.computeIfAbsent(statementCode) { new LinkedHashMap<String, Map>() }
        own.put(recordKey, reason.call())
    }

    /**
     * One entry per judged statement: what it broke and the reasons it gives. Every finding comes from a link the run judged, so
     * a finding under any other statement is a bug upstream: refused (the morning reads as not run), never closed by default.
     */
    static List<Map> statementsOf(Set<String> judgedCodes, Map<String, List<Map>> brokenByCode, Map<String, Map<String, Map>> explained) {
        Set<String> stray = (brokenByCode ?: [:]).findAll { it.value && !judgedCodes.contains(it.key) }.keySet()
        if (stray) throw new IllegalStateException("Findings under statement(s) ${stray.sort().join(', ')}, which this run did not judge")
        return judgedCodes.collect { String code ->
            [statementCode: code, broken: brokenByCode?.get(code) ?: [], cleanReasons: explained?.get(code) ?: [:]] as Map
        }
    }
}
