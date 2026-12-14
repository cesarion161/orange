package com.ai.orange.run;

import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.SETTINGS;

import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The deploy hold (R7 spec §5.5, builder's call R7-2): while a built deploy drains, and until the supervisor has
 * the new version up, nothing new starts. It is its own {@code settings} row ({@code deploy_hold}: the deploy and
 * since when), apart from {@link SchedulerPause}'s, so a plan limit or the user's pause is never overwritten or
 * lifted by a deploy. The supervisor deletes only this row (psql) once the deploy is healthy or rolled back.
 *
 * <p>A hold counts only while its deploy is still under way ({@link #HOLDING}): one whose deploy is over, or gone,
 * holds nothing, and the drain's sweep and orange's start delete it.
 */
@Service
public class DeployHold {

    private static final Logger log = LoggerFactory.getLogger(DeployHold.class);
    public static final String KEY = "deploy_hold";
    /** The deploy statuses a hold holds in; {@code built} only inside the transaction that sets it. */
    public static final List<String> HOLDING = List.of("built", "draining", "ready", "deploying");

    /** @param since when the hold was set: the drain's cap counts from it */
    public record Hold(UUID deployId, OffsetDateTime since) {}

    private final DSLContext dsl;

    public DeployHold(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** The hold in effect: empty when there is none, or its deploy is no longer under way. */
    public Optional<Hold> current() {
        return read().filter(h -> h.deployId() != null && holding(h.deployId()));
    }

    /** The hold as stored, whatever its deploy's state; a value that cannot be read is a hold of no deploy. */
    public Optional<Hold> stored() {
        return read();
    }

    /** Holds for {@code deployId}; a hold already set for it keeps its {@code since}. */
    public synchronized void set(UUID deployId) {
        Optional<Hold> existing = read();
        if (existing.isPresent() && deployId.equals(existing.get().deployId())) return;
        existing.ifPresent(h -> log.warn("deploy hold: deploy {} replaces the hold of deploy {}", deployId,
                h.deployId()));
        JSONB value = JSONB.valueOf(Json.mapper().createObjectNode().put("deploy_id", deployId.toString())
                .put("since", OffsetDateTime.now().toString()).toString());
        dsl.insertInto(SETTINGS)
                .set(SETTINGS.KEY, KEY)
                .set(SETTINGS.VALUE, value)
                .onConflict(SETTINGS.KEY)
                .doUpdate()
                .set(SETTINGS.VALUE, value)
                .execute();
        log.info("deploy hold set for deploy {}: nothing new starts", deployId);
    }

    /** Lifts the hold when it is {@code deployId}'s (never another deploy's, never the pause). */
    public synchronized boolean clear(UUID deployId) {
        Optional<Hold> h = read();
        if (h.isEmpty() || !deployId.equals(h.get().deployId())) return false;
        return delete();
    }

    /**
     * Deletes a stored hold that holds nothing: its deploy is over or gone, or the value cannot be read. Called at
     * start and by the drain's sweep, so a hold the supervisor did not clear never stops orange for good.
     *
     * @return whether it deleted one
     */
    public synchronized boolean clearStale() {
        Optional<Hold> h = read();
        if (h.isEmpty() || h.get().deployId() != null && holding(h.get().deployId())) return false;
        log.info("deploy hold of deploy {} is stale (its deploy is not under way): cleared", h.get().deployId());
        return delete();
    }

    private boolean holding(UUID deployId) {
        return dsl.fetchExists(DEPLOYS, DEPLOYS.ID.eq(deployId).and(DEPLOYS.STATUS.in(HOLDING)));
    }

    private boolean delete() {
        return dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(KEY)).execute() > 0;
    }

    private Optional<Hold> read() {
        return dsl.select(SETTINGS.VALUE).from(SETTINGS).where(SETTINGS.KEY.eq(KEY))
                .fetchOptional(SETTINGS.VALUE)
                .map(DeployHold::parse);
    }

    private static Hold parse(JSONB value) {
        try {
            JsonNode node = Json.mapper().readTree(value.data());
            return new Hold(UUID.fromString(node.path("deploy_id").asText()),
                    OffsetDateTime.parse(node.path("since").asText()));
        } catch (Exception e) {
            log.warn("unreadable deploy hold setting; it holds nothing and is cleared: {}", e.getMessage());
            return new Hold(null, OffsetDateTime.now());
        }
    }
}
