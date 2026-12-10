package darpan.migration

/**
 * DAR-OPS-029 OC186 (Aditi 2026-11-28: "Record it"). A one-shot writer's request is spend on the tenant's ledger, an
 * AgentTurn row with no conversation, so AgentTurn.conversationId is no longer not-null (NullableColumn).
 */
class AgentTurnConversationNullable {

    static final String ENTITY = "darpan.agent.AgentTurn"
    static final String FIELD = "conversationId"

    /** The registered migration: [changed, statement, message, error]. */
    static Map run(def ec, boolean dryRun) {
        return NullableColumn.allowNull(ec, ENTITY, FIELD, dryRun)
    }
}
