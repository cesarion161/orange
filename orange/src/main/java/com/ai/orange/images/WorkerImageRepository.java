package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.WORKER_IMAGES;

import com.ai.orange.db.jooq.tables.records.WorkerImagesRecord;
import com.ai.orange.images.WorkerImage.Variant;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/** The {@code worker_images} table. */
@Repository
public class WorkerImageRepository {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DSLContext dsl;

    public WorkerImageRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /**
     * The row for this project, inputs and variant, made {@code building} when new. An existing row comes
     * back as it is, except that a {@code removed} one starts over ({@code building}, no attempts, the asker's),
     * and a candidate seen again without a task ({@code taskIdOrNull} null) loses its task: it became the base's.
     * A task that asks for inputs another task's candidate (or the base) has already recorded gets that row as
     * it is: the image is the same.
     * Without a task the base asks for these inputs now: the row's {@code current_at} is now, and once it is
     * {@code ready} it is the base's {@link #current} image.
     */
    public WorkerImage ensure(UUID projectId, UUID taskIdOrNull, String hash, Variant v, String tag, String source,
                              String baseRef, String headSha, List<String> notes) {
        Condition removed = WORKER_IMAGES.STATUS.eq(WorkerImage.REMOVED);
        JSONB notesJson = json(notes);
        return toDomain(dsl.insertInto(WORKER_IMAGES)
                .set(WORKER_IMAGES.PROJECT_ID, projectId)
                .set(WORKER_IMAGES.TASK_ID, taskIdOrNull)
                .set(WORKER_IMAGES.INPUTS_HASH, hash)
                .set(WORKER_IMAGES.VARIANT, v.dbValue())
                .set(WORKER_IMAGES.TAG, tag)
                .set(WORKER_IMAGES.SOURCE, source)
                .set(WORKER_IMAGES.BASE_REF, baseRef)
                .set(WORKER_IMAGES.HEAD_SHA, headSha)
                .set(WORKER_IMAGES.NOTES, notesJson)
                .set(WORKER_IMAGES.STATUS, WorkerImage.BUILDING)
                .set(WORKER_IMAGES.CURRENT_AT, taskIdOrNull == null ? DSL.currentOffsetDateTime()
                        : DSL.inline((OffsetDateTime) null))
                .onConflict(WORKER_IMAGES.PROJECT_ID, WORKER_IMAGES.INPUTS_HASH, WORKER_IMAGES.VARIANT)
                .doUpdate()
                .set(WORKER_IMAGES.STATUS, DSL.when(removed, WorkerImage.BUILDING).otherwise(WORKER_IMAGES.STATUS))
                .set(WORKER_IMAGES.ATTEMPTS, DSL.when(removed, 0).otherwise(WORKER_IMAGES.ATTEMPTS))
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, DSL.when(removed, DSL.inline((OffsetDateTime) null))
                        .otherwise(WORKER_IMAGES.NEXT_ATTEMPT_AT))
                .set(WORKER_IMAGES.FAILURE_KIND, DSL.when(removed, DSL.inline((String) null))
                        .otherwise(WORKER_IMAGES.FAILURE_KIND))
                .set(WORKER_IMAGES.LOG_TAIL, DSL.when(removed, DSL.inline((String) null))
                        .otherwise(WORKER_IMAGES.LOG_TAIL))
                .set(WORKER_IMAGES.SOURCE, DSL.when(removed, source).otherwise(WORKER_IMAGES.SOURCE))
                .set(WORKER_IMAGES.BASE_REF, DSL.when(removed, baseRef).otherwise(WORKER_IMAGES.BASE_REF))
                .set(WORKER_IMAGES.HEAD_SHA, DSL.when(removed, headSha).otherwise(WORKER_IMAGES.HEAD_SHA))
                .set(WORKER_IMAGES.NOTES, DSL.when(removed, notesJson).otherwise(WORKER_IMAGES.NOTES))
                // A removed row starts over as the asker's: a candidate of this task, or the base's.
                .set(WORKER_IMAGES.TASK_ID, taskIdOrNull == null ? DSL.inline((UUID) null)
                        : DSL.when(removed, DSL.val(taskIdOrNull)).otherwise(WORKER_IMAGES.TASK_ID))
                .set(WORKER_IMAGES.CURRENT_AT, taskIdOrNull == null
                        ? DSL.currentOffsetDateTime() : WORKER_IMAGES.CURRENT_AT)
                .returning().fetchOne());
    }

    /**
     * A row for inputs no image can be built from ({@code ImageInputs} refused them): {@code failed},
     * deterministic, {@code why} as its log, like a build that failed for good, and the base's now. Empty when
     * the row is there already and not {@code removed} (it was told before); a removed one is failed again.
     */
    public Optional<WorkerImage> refused(UUID projectId, String hash, Variant v, String tag, String source,
                                         String baseRef, String headSha, List<String> notes, String why) {
        JSONB notesJson = json(notes);
        return dsl.insertInto(WORKER_IMAGES)
                .set(WORKER_IMAGES.PROJECT_ID, projectId)
                .set(WORKER_IMAGES.INPUTS_HASH, hash)
                .set(WORKER_IMAGES.VARIANT, v.dbValue())
                .set(WORKER_IMAGES.TAG, tag)
                .set(WORKER_IMAGES.SOURCE, source)
                .set(WORKER_IMAGES.BASE_REF, baseRef)
                .set(WORKER_IMAGES.HEAD_SHA, headSha)
                .set(WORKER_IMAGES.NOTES, notesJson)
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, WorkerImage.DETERMINISTIC)
                .set(WORKER_IMAGES.LOG_TAIL, why)
                .set(WORKER_IMAGES.CURRENT_AT, DSL.currentOffsetDateTime())
                .onConflict(WORKER_IMAGES.PROJECT_ID, WORKER_IMAGES.INPUTS_HASH, WORKER_IMAGES.VARIANT)
                .doUpdate()
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, WorkerImage.DETERMINISTIC)
                .set(WORKER_IMAGES.LOG_TAIL, why)
                .set(WORKER_IMAGES.HEAD_SHA, headSha)
                .set(WORKER_IMAGES.NOTES, notesJson)
                .set(WORKER_IMAGES.TASK_ID, DSL.inline((UUID) null))
                .set(WORKER_IMAGES.CURRENT_AT, DSL.currentOffsetDateTime())
                .where(WORKER_IMAGES.STATUS.eq(WorkerImage.REMOVED))
                .returning().fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /**
     * The base's image of the project and variant (no task): of its {@code ready} images, the one the base's
     * inputs asked for last ({@code current_at}). While the base asks for one that is not built, the last
     * ready one it asked for stays current.
     */
    public Optional<WorkerImage> current(UUID projectId, Variant v) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.VARIANT.eq(v.dbValue()))
                        .and(WORKER_IMAGES.TASK_ID.isNull()).and(WORKER_IMAGES.STATUS.eq(WorkerImage.READY)))
                .orderBy(WORKER_IMAGES.CURRENT_AT.desc().nullsLast(), WORKER_IMAGES.CREATED_AT.desc(),
                        WORKER_IMAGES.ID.desc())
                .limit(1).fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /**
     * The base's row of the project and variant that the base's inputs asked for last (greatest {@code current_at}),
     * whatever its status; {@code removed} rows aside.
     */
    public Optional<WorkerImage> wanted(UUID projectId, Variant v) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.VARIANT.eq(v.dbValue()))
                        .and(WORKER_IMAGES.TASK_ID.isNull()).and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                .orderBy(WORKER_IMAGES.CURRENT_AT.desc().nullsLast(), WORKER_IMAGES.CREATED_AT.desc(),
                        WORKER_IMAGES.ID.desc())
                .limit(1).fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /** The base asks for these inputs now: the base row's {@code current_at} is now. Empty when there is none. */
    public Optional<WorkerImage> want(UUID projectId, String hash, Variant v) {
        return dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.CURRENT_AT, DSL.currentOffsetDateTime())
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.INPUTS_HASH.eq(hash))
                        .and(WORKER_IMAGES.VARIANT.eq(v.dbValue())).and(WORKER_IMAGES.TASK_ID.isNull()))
                .returning().fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /** Whether the base has an image of this variant that is not {@code removed}. */
    public boolean hasBase(UUID projectId, Variant v) {
        return dsl.fetchExists(WORKER_IMAGES, WORKER_IMAGES.PROJECT_ID.eq(projectId)
                .and(WORKER_IMAGES.VARIANT.eq(v.dbValue())).and(WORKER_IMAGES.TASK_ID.isNull())
                .and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)));
    }

    /** Whether the base has images, none of them {@code ready} and not all gone: work waits for one. */
    public boolean held(UUID projectId, Variant v) {
        Condition base = WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.VARIANT.eq(v.dbValue()))
                .and(WORKER_IMAGES.TASK_ID.isNull());
        return dsl.fetchExists(WORKER_IMAGES, base.and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                && !dsl.fetchExists(WORKER_IMAGES, base.and(WORKER_IMAGES.STATUS.eq(WorkerImage.READY)));
    }

    /**
     * The project's row of these inputs and variant, whoever recorded it (the base, or any task's candidate: the
     * image is the same), {@code removed} included.
     */
    public Optional<WorkerImage> byHash(UUID projectId, String hash, Variant v) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.INPUTS_HASH.eq(hash))
                        .and(WORKER_IMAGES.VARIANT.eq(v.dbValue())))
                .fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /**
     * A task's candidate for inputs no image can be built from: {@code failed}, deterministic, {@code why} as
     * its log, never the base's ({@code current_at} null). An existing row is left as it is unless it was
     * {@code removed}: then it is this refusal, the task's.
     */
    public void refusedCandidate(UUID projectId, UUID taskId, String hash, Variant v, String tag, String source,
                                 String baseRef, String headSha, List<String> notes, String why) {
        JSONB notesJson = json(notes);
        dsl.insertInto(WORKER_IMAGES)
                .set(WORKER_IMAGES.PROJECT_ID, projectId)
                .set(WORKER_IMAGES.TASK_ID, taskId)
                .set(WORKER_IMAGES.INPUTS_HASH, hash)
                .set(WORKER_IMAGES.VARIANT, v.dbValue())
                .set(WORKER_IMAGES.TAG, tag)
                .set(WORKER_IMAGES.SOURCE, source)
                .set(WORKER_IMAGES.BASE_REF, baseRef)
                .set(WORKER_IMAGES.HEAD_SHA, headSha)
                .set(WORKER_IMAGES.NOTES, notesJson)
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, WorkerImage.DETERMINISTIC)
                .set(WORKER_IMAGES.LOG_TAIL, why)
                .onConflict(WORKER_IMAGES.PROJECT_ID, WORKER_IMAGES.INPUTS_HASH, WORKER_IMAGES.VARIANT)
                .doUpdate()
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, WorkerImage.DETERMINISTIC)
                .set(WORKER_IMAGES.LOG_TAIL, why)
                .set(WORKER_IMAGES.HEAD_SHA, headSha)
                .set(WORKER_IMAGES.NOTES, notesJson)
                .set(WORKER_IMAGES.TASK_ID, taskId)
                .where(WORKER_IMAGES.STATUS.eq(WorkerImage.REMOVED))
                .execute();
    }

    /**
     * A row that failed without failing for good (its transient tries ran out) is {@code retrying} again at
     * {@code next}, its attempts starting over, and {@code note} is added to its notes. Once only: false unless it
     * was such a row and its notes do not hold {@code note} yet.
     */
    public boolean rearm(UUID id, OffsetDateTime next, String note) {
        JSONB one = json(List.of(note));
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.RETRYING)
                .set(WORKER_IMAGES.ATTEMPTS, 0)
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, next)
                .set(WORKER_IMAGES.NOTES, DSL.field("{0} || {1}", JSONB.class, WORKER_IMAGES.NOTES, DSL.val(one)))
                .where(WORKER_IMAGES.ID.eq(id).and(WORKER_IMAGES.STATUS.eq(WorkerImage.FAILED))
                        .and(WORKER_IMAGES.FAILURE_KIND.isDistinctFrom(WorkerImage.DETERMINISTIC))
                        .and(DSL.condition("not ({0} @> {1})", WORKER_IMAGES.NOTES, DSL.val(one))))
                .execute() > 0;
    }

    /** The task's candidates not yet removed. */
    public List<WorkerImage> candidatesOf(UUID taskId) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.TASK_ID.eq(taskId).and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                .orderBy(WORKER_IMAGES.CREATED_AT.asc()).fetch(WorkerImageRepository::toDomain);
    }

    /** A candidate of {@code from} becomes {@code to}'s, whose head has the same inputs. False when it is not {@code from}'s. */
    public boolean handOver(UUID id, UUID from, UUID to) {
        return dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.TASK_ID, to)
                .where(WORKER_IMAGES.ID.eq(id).and(WORKER_IMAGES.TASK_ID.eq(from))).execute() > 0;
    }

    /** The image a task's change would use: its row by inputs and variant, only while it is the task's. */
    public Optional<WorkerImage> candidate(UUID taskId, String hash, Variant v) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.TASK_ID.eq(taskId).and(WORKER_IMAGES.INPUTS_HASH.eq(hash))
                        .and(WORKER_IMAGES.VARIANT.eq(v.dbValue())))
                .fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /**
     * Starts a build under {@code runId}: the row is {@code building} and no longer due. False unless it
     * was {@code building} or {@code retrying} and no queued or running run still holds it.
     */
    public boolean startBuild(UUID id, UUID runId) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.BUILDING)
                .set(WORKER_IMAGES.ATTEMPTS, WORKER_IMAGES.ATTEMPTS.plus(1))
                .set(WORKER_IMAGES.RUN_ID, runId)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .where(WORKER_IMAGES.ID.eq(id)
                        .and(WORKER_IMAGES.STATUS.in(WorkerImage.BUILDING, WorkerImage.RETRYING))
                        .and(DSL.notExists(dsl.selectOne().from(RUNS).where(RUNS.ID.eq(WORKER_IMAGES.RUN_ID)
                                .and(RUNS.STATUS.in("queued", "running"))))))
                .execute() > 0;
    }

    public void ready(UUID id, String baseDigest) {
        dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.READY)
                .set(WORKER_IMAGES.BASE_DIGEST, baseDigest)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .setNull(WORKER_IMAGES.FAILURE_KIND)
                .setNull(WORKER_IMAGES.LOG_TAIL)
                .where(WORKER_IMAGES.ID.eq(id)).execute();
    }

    /** Waits for another try at {@code next}. */
    public void retrying(UUID id, OffsetDateTime next, String logTail) {
        dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.RETRYING)
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, next)
                .set(WORKER_IMAGES.LOG_TAIL, logTail)
                .where(WORKER_IMAGES.ID.eq(id)).execute();
    }

    /**
     * Waits for another try at {@code next}, remembering how this attempt failed ({@link WorkerImage#TRANSIENT}
     * or {@link WorkerImage#UNKNOWN}): a second unknown failure is final.
     */
    public void retrying(UUID id, OffsetDateTime next, String failureKind, String logTail) {
        dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.RETRYING)
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, next)
                .set(WORKER_IMAGES.FAILURE_KIND, failureKind)
                .set(WORKER_IMAGES.LOG_TAIL, logTail)
                .where(WORKER_IMAGES.ID.eq(id)).execute();
    }

    // ── A build run's own ends: each applies only while the image is building under that run. ──

    /** The condition of the writes of a build run: the image is still {@code building} under {@code runId}. */
    private static Condition building(UUID id, UUID runId) {
        return WORKER_IMAGES.ID.eq(id).and(WORKER_IMAGES.STATUS.eq(WorkerImage.BUILDING))
                .and(WORKER_IMAGES.RUN_ID.eq(runId));
    }

    /** {@link #ready(UUID, String)} by the build run {@code runId}; false when the image is no longer its own. */
    public boolean ready(UUID id, UUID runId, String baseDigest) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.READY)
                .set(WORKER_IMAGES.BASE_DIGEST, baseDigest)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .setNull(WORKER_IMAGES.FAILURE_KIND)
                .setNull(WORKER_IMAGES.LOG_TAIL)
                .where(building(id, runId)).execute() > 0;
    }

    /** {@link #failed(UUID, String, String)} by the build run {@code runId}; false when the image is no longer its own. */
    public boolean failed(UUID id, UUID runId, String kind, String logTail) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, kind)
                .set(WORKER_IMAGES.LOG_TAIL, logTail)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .where(building(id, runId)).execute() > 0;
    }

    /**
     * {@link #retrying(UUID, OffsetDateTime, String, String)} by the build run {@code runId}: the attempt failed
     * ({@link WorkerImage#TRANSIENT} or {@link WorkerImage#UNKNOWN}). False when the image is no longer its own.
     */
    public boolean retrying(UUID id, UUID runId, OffsetDateTime next, String failureKind, String logTail) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.RETRYING)
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, next)
                .set(WORKER_IMAGES.FAILURE_KIND, failureKind)
                .set(WORKER_IMAGES.LOG_TAIL, logTail)
                .where(building(id, runId)).execute() > 0;
    }

    /**
     * The build run {@code runId} ended without an attempt of the image (it was stopped, or orange's repo or docker
     * failed it): {@code retrying} at {@code next} with the attempt given back, and the last failure's kind and
     * log kept. False when the image is no longer its own.
     */
    public boolean giveBack(UUID id, UUID runId, OffsetDateTime next) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.RETRYING)
                .set(WORKER_IMAGES.ATTEMPTS, DSL.greatest(WORKER_IMAGES.ATTEMPTS.minus(1), DSL.inline(0)))
                .set(WORKER_IMAGES.NEXT_ATTEMPT_AT, next)
                .where(building(id, runId)).execute() > 0;
    }

    /** {@link #markRemoved(UUID)} by the build run {@code runId}; false when the image is no longer its own. */
    public boolean markRemoved(UUID id, UUID runId) {
        return dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.STATUS, WorkerImage.REMOVED)
                .where(building(id, runId)).execute() > 0;
    }

    /** Adds {@code note} to the image's notes, once. */
    public void addNote(UUID id, String note) {
        JSONB one = json(List.of(note));
        dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.NOTES, DSL.field("{0} || {1}", JSONB.class, WORKER_IMAGES.NOTES, DSL.val(one)))
                .where(WORKER_IMAGES.ID.eq(id)
                        .and(DSL.condition("not ({0} @> {1})", WORKER_IMAGES.NOTES, DSL.val(one))))
                .execute();
    }

    public void failed(UUID id, String kind, String logTail) {
        dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, kind)
                .set(WORKER_IMAGES.LOG_TAIL, logTail)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .where(WORKER_IMAGES.ID.eq(id)).execute();
    }

    /** Every base image of the project not yet removed becomes {@code removed}; candidates are left. */
    public int retire(UUID projectId) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.REMOVED)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.TASK_ID.isNull())
                        .and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                .execute();
    }

    /** As {@link #retire(UUID)}, for the base's images of one variant only. */
    public int retire(UUID projectId, Variant v) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.REMOVED)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.TASK_ID.isNull())
                        .and(WORKER_IMAGES.VARIANT.eq(v.dbValue()))
                        .and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                .execute();
    }

    /** One row becomes {@code removed}. */
    public void markRemoved(UUID id) {
        dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.STATUS, WorkerImage.REMOVED)
                .where(WORKER_IMAGES.ID.eq(id).and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED))).execute();
    }

    /** A task's candidates become {@code removed}. */
    public int removeCandidates(UUID taskId) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.REMOVED)
                .where(WORKER_IMAGES.TASK_ID.eq(taskId).and(WORKER_IMAGES.STATUS.ne(WorkerImage.REMOVED)))
                .execute();
    }

    /** Rows {@code retrying} whose time has come. */
    public List<WorkerImage> dueRetries(OffsetDateTime now) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.STATUS.eq(WorkerImage.RETRYING).and(WORKER_IMAGES.NEXT_ATTEMPT_AT.le(now)))
                .orderBy(WORKER_IMAGES.NEXT_ATTEMPT_AT.asc()).fetch(WorkerImageRepository::toDomain);
    }

    /** Rows {@code building} whose build run has ended (or is gone) and so never will finish them. */
    public List<WorkerImage> buildingWithEndedRun() {
        return dsl.select(WORKER_IMAGES.fields()).from(WORKER_IMAGES)
                .leftJoin(RUNS).on(RUNS.ID.eq(WORKER_IMAGES.RUN_ID))
                .where(WORKER_IMAGES.STATUS.eq(WorkerImage.BUILDING).and(WORKER_IMAGES.RUN_ID.isNotNull())
                        .and(RUNS.ID.isNull().or(RUNS.STATUS.notIn("queued", "running"))))
                .orderBy(WORKER_IMAGES.CREATED_AT.asc())
                .fetch(r -> toDomain(r.into(WORKER_IMAGES)));
    }

    /** The project's image of this tag that is {@code ready}: the base's, or a task's candidate. */
    public Optional<WorkerImage> readyByTag(UUID projectId, String tag) {
        return dsl.selectFrom(WORKER_IMAGES)
                .where(WORKER_IMAGES.PROJECT_ID.eq(projectId).and(WORKER_IMAGES.TAG.eq(tag))
                        .and(WORKER_IMAGES.STATUS.eq(WorkerImage.READY)))
                .limit(1).fetchOptional().map(WorkerImageRepository::toDomain);
    }

    /**
     * A {@code ready} image that docker no longer has is {@code building} again, as new: no attempts, no failure.
     * False unless it was {@code ready}.
     */
    public boolean backToBuilding(UUID id) {
        return dsl.update(WORKER_IMAGES)
                .set(WORKER_IMAGES.STATUS, WorkerImage.BUILDING)
                .set(WORKER_IMAGES.ATTEMPTS, 0)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT)
                .setNull(WORKER_IMAGES.FAILURE_KIND)
                .setNull(WORKER_IMAGES.LOG_TAIL)
                .where(WORKER_IMAGES.ID.eq(id).and(WORKER_IMAGES.STATUS.eq(WorkerImage.READY)))
                .execute() > 0;
    }

    public void touch(UUID id) {
        Field<OffsetDateTime> now = DSL.currentOffsetDateTime();
        dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.LAST_USED_AT, now).where(WORKER_IMAGES.ID.eq(id)).execute();
    }

    public List<WorkerImage> findAll() {
        return dsl.selectFrom(WORKER_IMAGES).orderBy(WORKER_IMAGES.CREATED_AT.asc(), WORKER_IMAGES.ID.asc())
                .fetch(WorkerImageRepository::toDomain);
    }

    public Optional<WorkerImage> findById(UUID id) {
        return dsl.selectFrom(WORKER_IMAGES).where(WORKER_IMAGES.ID.eq(id)).fetchOptional()
                .map(WorkerImageRepository::toDomain);
    }

    public Optional<WorkerImage> findByRun(UUID runId) {
        return dsl.selectFrom(WORKER_IMAGES).where(WORKER_IMAGES.RUN_ID.eq(runId)).limit(1).fetchOptional()
                .map(WorkerImageRepository::toDomain);
    }

    private static JSONB json(List<String> notes) {
        try {
            return JSONB.jsonb(JSON.writeValueAsString(notes == null ? List.of() : notes));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("notes cannot be written", e);
        }
    }

    private static WorkerImage toDomain(WorkerImagesRecord r) {
        List<String> notes;
        try {
            notes = JSON.readValue(r.getNotes().data(),
                    JSON.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable notes of image " + r.getId(), e);
        }
        return new WorkerImage(r.getId(), r.getProjectId(), r.getTaskId(), r.getInputsHash(),
                Variant.fromDb(r.getVariant()), r.getTag(), r.getSource(), r.getBaseRef(), r.getBaseDigest(),
                r.getHeadSha(), notes, r.getStatus(), r.getAttempts(), r.getNextAttemptAt(), r.getFailureKind(),
                r.getLogTail(), r.getRunId(), r.getLastUsedAt(), r.getCurrentAt(), r.getCreatedAt(), r.getUpdatedAt());
    }
}
