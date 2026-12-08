package darpan.agent.pipeline

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/** DAR-OPS-034 (B6): what change show tells a loop about a proposal. Pure: view reads a row's fields, so a Map stands in. */
class AuditChangePlannerViewTests {

    private static Map row(Map overrides) {
        return [proposalId: "P1", kind: "CONCLUSION_ROWS", status: "DRAFT", provenanceStatus: "PASS", targetJson: '{"savedRunId":"R1"}',
                afterJson: '{"rows":[]}'] + overrides
    }

    @Test
    void viewShowsRunTriage() {
        String marked = JsonOutput.toJson([origin: "AGENT", runTriage: true, savedRunId: "R1", runResultId: "RR1"])
        // The run triage's own conversation has no person.
        assertEquals(true, AuditChangePlanner.view(row(conversationId: "C1", evidenceJson: marked)).runTriage)
        assertEquals(true, AuditChangePlanner.view(row(conversationId: "C1", evidenceJson: marked), false).runTriage)
        // Only the boolean: the rest of the evidence stays out of the view.
        assertNull(AuditChangePlanner.view(row(conversationId: "C1", evidenceJson: marked)).runResultId)
        // A chat agent's evidence is its own: a conversation with a person cannot mark itself.
        assertFalse(AuditChangePlanner.view(row(conversationId: "C2", proposedForUserId: "U1", evidenceJson: marked)).containsKey("runTriage"))
        // A person's or loop's proposal, or evidence without the mark, shows none.
        assertFalse(AuditChangePlanner.view(row(evidenceJson: JsonOutput.toJson([origin: "LOOP", runTriage: true]))).containsKey("runTriage"))
        assertFalse(AuditChangePlanner.view(row(conversationId: "C1", evidenceJson: '{"origin":"AGENT"}')).containsKey("runTriage"))
        assertFalse(AuditChangePlanner.view(row(conversationId: "C1", evidenceJson: '{"runTriage":"true"}')).containsKey("runTriage"))
    }
}
