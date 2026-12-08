package darpan.reconciliation.conclusion

/**
 * DAR-BE-063. The fact a finding becomes inside the conclusion engine, and the three calls the
 * generated DRL makes on it. Pure: no Moqui, no Drools types, no system names.
 *
 * A fact starts on ROOT. A node's rule moves it onto that node when the node matches (bucket, then
 * every condition); its children are then tried. The deepest node reached is the conclusion; a fact
 * that reached nothing is Unexplained. The path records every node reached, with the checks that
 * held, so "How Darpan concluded" can only ever show conditions that actually ran.
 */
class ConclusionTreeSupport {

    static final String ROOT = "ROOT"
    static final String UNEXPLAINED = "UNEXPLAINED"
    static final String UNEXPLAINED_LABEL = "Unexplained"
    /** DAR-OPS-034 (A6): the fact type a linked record's known cause is inserted as, and the node a borrow moves a row onto. */
    static final String KNOWN_CAUSE = "KnownCause"
    static final String BORROW_NODE = "BORROW"

    /**
     * asOfMillis: the conclude pass's one instant, which WITHIN_HOURS conditions measure back from (null: the clock).
     * rowKey: the row's key, which the KnownCause facts of its linked records name (DAR-OPS-034 A6); null borrows nothing.
     */
    static Map newFact(String bucket, Map sides, Long asOfMillis = null, String rowKey = null) {
        Map fact = new HashMap()
        fact.put("_rowKey", rowKey)
        fact.put("_node", ROOT)
        fact.put("_bucket", bucket)
        fact.put("_sides", sides ?: [:])
        fact.put("_path", [])
        fact.put("_reached", null)
        fact.put("_asOf", asOfMillis)
        return fact
    }

    static boolean matches(Map fact, Map node) {
        String applies = text(node.get("appliesToBucket"))
        if (applies && applies != fact.get("_bucket")) return false
        for (Map condition : ((List<Map>) (node.get("conditions") ?: []))) {
            if (!ConclusionConditionSupport.check(condition, sideFor(fact, condition), (Long) fact.get("_asOf")).passed) return false
        }
        return true
    }

    static void advance(Map fact, Map node) {
        List<Map> checks = ((List<Map>) (node.get("conditions") ?: [])).collect { Map condition ->
            Map r = ConclusionConditionSupport.check(condition, sideFor(fact, condition), (Long) fact.get("_asOf"))
            [label: condition.get("checkLabel"), value: r.value, passed: true]
        }
        ((List) fact.get("_path")).add([code: node.get("conclusionEnumId"), label: node.get("label"), checks: checks])
        fact.put("_node", node.get("nodeId"))
        fact.put("_reached", node)
    }

    static Map result(Map fact) {
        Map node = (Map) fact.get("_reached")
        if (node == null) return [code: UNEXPLAINED, label: UNEXPLAINED_LABEL, checks: [], question: null, path: [], nodeId: null]
        List<Map> path = (List<Map>) fact.get("_path")
        String questionText = text(node.get("questionText"))
        String borrowedFrom = (String) fact.get("_borrowedFrom")
        Map out = [code    : node.get("conclusionEnumId"),
                   label   : node.get("label"),
                   checks  : path.collectMany { Map step -> (List) step.checks },
                   question: questionText ? [text: questionText, suggestedFilter: node.get("suggestedFilter")] : null,
                   path    : path,
                   // DAR-BE-118: which node concluded it, so a lookup can tell which rules it tried. Not written to the document.
                   // A borrowed row was concluded by no node of this tree.
                   nodeId  : borrowedFrom ? null : node.get("nodeId")]
        // DAR-OPS-034 (A6): the finding the cause came from, in memory only, for the conclude step's own trail. Aditi
        // 2026-12-08: the row never says it was borrowed, so this is never written to the document.
        if (borrowedFrom) out.put("borrowedFrom", borrowedFrom)
        return out
    }

    /**
     * DAR-OPS-034 (A6): a KnownCause fact: an open audit finding (findingId) of a record the row (rowKey) links to gives that
     * record the cause code. kind is the tenant's reading of the code (CAUSE, GENERIC, HANDOFF; only CAUSE is borrowed); the
     * highest rank wins. label: the code's catalog label, used when the tree has no node of that code.
     */
    static Map knownCause(String rowKey, String code, String kind, int rank, String findingId, String label = null) {
        Map known = new HashMap()
        known.put("_type", KNOWN_CAUSE)
        known.put("rowKey", rowKey)
        known.put("code", code)
        known.put("kind", kind ?: ConclusionCatalogSupport.CAUSE)
        known.put("rank", rank)
        known.put("findingId", findingId)
        known.put("label", label ?: code)
        return known
    }

    /**
     * DAR-OPS-034 (A6), called by the generated BORROW rule: moves a fact the tree left on ROOT onto a synthetic node for the
     * known cause's code. The row then reads exactly as a row the tree concluded with that code: the tree's own node of the
     * code lends its label and question (fix), else the catalog label and no question; the path holds that one step.
     */
    static void borrow(Map fact, Map known, Map nodes) {
        String code = (String) known.get("code")
        Map treeNode = (Map) (nodes ?: [:]).values().findAll { Object n -> n instanceof Map && ((Map) n).get("conclusionEnumId") == code }
                .min { Map n -> n.get("sequenceNum") as int }
        String label = (String) (treeNode?.get("label") ?: known.get("label") ?: code)
        Map node = [nodeId         : BORROW_NODE,
                    conclusionEnumId: code,
                    label          : label,
                    questionText   : treeNode?.get("questionText"),
                    suggestedFilter: treeNode?.get("suggestedFilter"),
                    conditions     : []]
        ((List) fact.get("_path")).add([code: code, label: label, checks: []])
        fact.put("_node", BORROW_NODE)
        fact.put("_reached", node)
        fact.put("_borrowedFrom", known.get("findingId"))
    }

    private static Map sideFor(Map fact, Map condition) {
        return (Map) (((Map) fact.get("_sides")).get(condition.get("subject")) ?: [:])
    }

    private static String text(Object value) {
        String s = value?.toString()?.trim()
        return s ? s : null
    }
}
