package com.ai.orange.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One row of the audit log ({@link SteeringAudit}): a call of a chat that changed a project's setup, how
 * it came to act ({@code typed} by the user, or {@code confirmed} on a card), and whether it can still be
 * undone ({@code undo} is null when there is nothing to undo).
 */
public record AuditEntry(UUID id, UUID chatId, UUID runId, UUID actionId, String tool, JsonNode arguments,
                         String summary, String provenance, String actor, String status, String result,
                         JsonNode undo, String undoneBy, String undoResult, OffsetDateTime undoneAt,
                         OffsetDateTime createdAt) {
    public static final String TYPED = "typed";
    public static final String CONFIRMED = "confirmed";
    public static final String DONE = "done";
    public static final String FAILED = "failed";
    public static final String UNDONE = "undone";

    public boolean undoable() {
        return DONE.equals(status) && undo != null && !undo.isNull();
    }
}
