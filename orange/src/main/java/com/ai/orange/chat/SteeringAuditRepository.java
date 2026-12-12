package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.STEERING_AUDIT;

import com.ai.orange.db.jooq.tables.records.SteeringAuditRecord;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.stereotype.Repository;

/** The {@code steering_audit} table. */
@Repository
public class SteeringAuditRepository {

    private final DSLContext dsl;

    public SteeringAuditRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public AuditEntry insert(UUID chatId, UUID runId, UUID actionId, String tool, JsonNode args, String summary,
                             String provenance, String actor, String status, String result, JsonNode undo) {
        return toDomain(dsl.insertInto(STEERING_AUDIT)
                .set(STEERING_AUDIT.CHAT_ID, chatId).set(STEERING_AUDIT.RUN_ID, runId)
                .set(STEERING_AUDIT.ACTION_ID, actionId).set(STEERING_AUDIT.TOOL, tool)
                .set(STEERING_AUDIT.ARGUMENTS, JSONB.valueOf(args == null ? "{}" : args.toString()))
                .set(STEERING_AUDIT.SUMMARY, summary).set(STEERING_AUDIT.PROVENANCE, provenance)
                .set(STEERING_AUDIT.ACTOR, actor).set(STEERING_AUDIT.STATUS, status)
                .set(STEERING_AUDIT.RESULT, result)
                .set(STEERING_AUDIT.UNDO, undo == null || undo.isNull() ? null : JSONB.valueOf(undo.toString()))
                .returning().fetchOne());
    }

    public Optional<AuditEntry> find(UUID id) {
        return dsl.selectFrom(STEERING_AUDIT).where(STEERING_AUDIT.ID.eq(id)).fetchOptional()
                .map(SteeringAuditRepository::toDomain);
    }

    /** A chat's entries, oldest first. */
    public List<AuditEntry> ofChat(UUID chatId) {
        return dsl.selectFrom(STEERING_AUDIT).where(STEERING_AUDIT.CHAT_ID.eq(chatId))
                .orderBy(STEERING_AUDIT.CREATED_AT, STEERING_AUDIT.ID).fetch().map(SteeringAuditRepository::toDomain);
    }

    /** The newest entries of every chat. */
    public List<AuditEntry> recent(int limit) {
        return dsl.selectFrom(STEERING_AUDIT).orderBy(STEERING_AUDIT.CREATED_AT.desc(), STEERING_AUDIT.ID.desc())
                .limit(limit).fetch().map(SteeringAuditRepository::toDomain);
    }

    /**
     * Marks a done, undoable entry undone, once: empty when it is not (any more), so a second undo, or one
     * racing the first, does nothing. Run it in the transaction that undoes, so a failed undo leaves it done.
     */
    public Optional<AuditEntry> claimUndo(UUID id, String by) {
        return dsl.update(STEERING_AUDIT).set(STEERING_AUDIT.STATUS, AuditEntry.UNDONE)
                .set(STEERING_AUDIT.UNDONE_BY, by).set(STEERING_AUDIT.UNDONE_AT, OffsetDateTime.now())
                .where(STEERING_AUDIT.ID.eq(id).and(STEERING_AUDIT.STATUS.eq(AuditEntry.DONE))
                        .and(STEERING_AUDIT.UNDO.isNotNull()))
                .returning().fetchOptional().map(SteeringAuditRepository::toDomain);
    }

    public void setUndoResult(UUID id, String text) {
        dsl.update(STEERING_AUDIT).set(STEERING_AUDIT.UNDO_RESULT, text).where(STEERING_AUDIT.ID.eq(id)).execute();
    }

    private static AuditEntry toDomain(SteeringAuditRecord r) {
        return new AuditEntry(r.getId(), r.getChatId(), r.getRunId(), r.getActionId(), r.getTool(),
                json(r.getArguments()), r.getSummary(), r.getProvenance(), r.getActor(), r.getStatus(), r.getResult(),
                r.getUndo() == null ? null : json(r.getUndo()), r.getUndoneBy(), r.getUndoResult(), r.getUndoneAt(),
                r.getCreatedAt());
    }

    private static JsonNode json(JSONB value) {
        try {
            return Json.mapper().readTree(value.data());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
