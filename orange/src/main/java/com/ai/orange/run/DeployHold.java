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
 * holds nothing, and the drain's sweep and orange's start delete it. A deploy whose rollback failed keeps its hold
 * until the user resumes ({@link #liftFailed}).
 *
 * <p>The hold and the scheduler's claims meet at one advisory lock ({@link #lockShared}, {@link #lockExclusive}): a
 * claim holds it shared while it looks at the hold and claims, setting the hold and counting the running runs hold
 * it exclusively, so a claim either sees the hold or is committed, and counted, before the drain counts.
 */
@Service
public class DeployHold {

    private static final Logger log = LoggerFactory.getLogger(DeployHold.class);
    public static final String KEY = "deploy_hold";
    /**
     * The deploy statuses a hold holds in: {@code built} only inside the transaction that sets it;
     * {@code rollback_failed} until the user resumes (R7 spec §5.6 step 6).
     */
    public static final List<String> HOLDING = List.of("built", "draining", "ready", "deploying", "rollback_failed");
    static final String ROLLBACK_FAILED = "rollback_failed";
    private static final String GATE_LOCK = "orange-run-gate";

    /** @param since when the hold was set: the drain's cap counts from it */
    /**
     * @param since          when the hold was set: the drain's cap counts from it
     * @param rollbackFailed its deploy's rollback failed: it holds until the user resumes, not until a new version
     */
    public record Hold(UUID deployId, OffsetDateTime since, boolean rollbackFailed) {

        public Hold(UUID deployId, OffsetDateTime since) {
            this(deployId, since, false);
        }
    }

    private final DSLContext dsl;

    public DeployHold(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** The hold in effect: empty when there is none, or its deploy is no longer under way. */
    public Optional<Hold> current() {
        Hold h = read().orElse(null);
        if (h == null || h.deployId() == null) return Optional.empty();
        String status = dsl.select(DEPLOYS.STATUS).from(DEPLOYS).where(DEPLOYS.ID.eq(h.deployId()))
                .fetchOptional(DEPLOYS.STATUS).orElse(null);
        if (status == null || !HOLDING.contains(status)) return Optional.empty();
        return Optional.of(new Hold(h.deployId(), h.since(), ROLLBACK_FAILED.equals(status)));
    }

    /** The hold as stored, whatever its deploy's state; a value that cannot be read is a hold of no deploy. */
    public Optional<Hold> stored() {
        return read();
    }

    /**
     * Holds for {@code deployId}; a hold already set for it keeps its {@code since}. Never replaces the hold of a
     * deploy whose rollback failed: only the user's resume lifts that. In the caller's transaction, under the gate's
     * lock.
     *
     * @return whether {@code deployId} holds now
     */
    public synchronized boolean set(UUID deployId) {
        lockExclusive();
        Optional<Hold> existing = read();
        if (existing.isPresent() && deployId.equals(existing.get().deployId())) return true;
        if (existing.isPresent() && failed(existing.get())) {
            log.warn("deploy hold: deploy {} does not replace the hold of deploy {}, whose rollback failed", deployId,
                    existing.get().deployId());
            return false;
        }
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
        return true;
    }

    /** The deploy whose failed rollback holds orange until the user resumes, if one does. */
    public Optional<UUID> failedRollback() {
        return read().filter(this::failed).map(Hold::deployId);
    }

    private boolean failed(Hold h) {
        return h.deployId() != null
                && dsl.fetchExists(DEPLOYS, DEPLOYS.ID.eq(h.deployId()).and(DEPLOYS.STATUS.eq(ROLLBACK_FAILED)));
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

    /**
     * The user's resume: lifts a hold whose deploy's rollback failed, and only such a hold (a deploy that drains or
     * deploys keeps its own).
     *
     * @return the deploy whose hold it lifted
     */
    public synchronized Optional<UUID> liftFailed() {
        Optional<Hold> h = read();
        if (h.isEmpty() || h.get().deployId() == null) return Optional.empty();
        UUID id = h.get().deployId();
        if (!failed(h.get()) || !delete()) return Optional.empty();
        log.info("deploy hold of deploy {} (rollback_failed) lifted by the user's resume", id);
        return Optional.of(id);
    }

    /**
     * Shares the gate's lock until the caller's transaction ends (call it inside one): a claim looks at the hold
     * and claims under it.
     */
    public void lockShared() {
        dsl.execute("select pg_advisory_xact_lock_shared(hashtext(?))", GATE_LOCK);
    }

    /** Takes the gate's lock alone until the caller's transaction ends (call it inside one): no claim is half-way. */
    public void lockExclusive() {
        dsl.execute("select pg_advisory_xact_lock(hashtext(?))", GATE_LOCK);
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
