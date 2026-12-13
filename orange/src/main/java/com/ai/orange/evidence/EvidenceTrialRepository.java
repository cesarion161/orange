package com.ai.orange.evidence;

import static com.ai.orange.db.jooq.Tables.EVIDENCE_TRIALS;
import static com.ai.orange.db.jooq.Tables.RUNS;

import com.ai.orange.db.jooq.tables.records.EvidenceTrialsRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.stereotype.Repository;

@Repository
public class EvidenceTrialRepository {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DSLContext dsl;

    public EvidenceTrialRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Starts a trial; empty when this project, repo and head was already tried. */
    public Optional<EvidenceTrial> insert(UUID projectId, UUID repoId, String headSha, List<String> commands,
                                          UUID runId, String imageTag) {
        return dsl.insertInto(EVIDENCE_TRIALS)
                .set(EVIDENCE_TRIALS.PROJECT_ID, projectId)
                .set(EVIDENCE_TRIALS.REPO_ID, repoId)
                .set(EVIDENCE_TRIALS.HEAD_SHA, headSha)
                .set(EVIDENCE_TRIALS.COMMANDS, json(commands))
                .set(EVIDENCE_TRIALS.RESULT, EvidenceTrial.RUNNING)
                .set(EVIDENCE_TRIALS.RUN_ID, runId)
                .set(EVIDENCE_TRIALS.IMAGE_TAG, imageTag)
                .onConflictDoNothing()
                .returning().fetchOptional().map(EvidenceTrialRepository::toDomain);
    }

    /**
     * Records how the trial's run {@code runId} ended. False, and nothing written, when the trial is no
     * longer {@code running} under that run: a stale ender (the sweep finishing a run the post-run step
     * finished, or an old run of a trial that was retried since) never overwrites a newer result.
     */
    public boolean finish(UUID id, UUID runId, String result, String outputTail) {
        return dsl.update(EVIDENCE_TRIALS)
                .set(EVIDENCE_TRIALS.RESULT, result)
                .set(EVIDENCE_TRIALS.OUTPUT_TAIL, outputTail)
                .where(EVIDENCE_TRIALS.ID.eq(id).and(EVIDENCE_TRIALS.RUN_ID.isNotDistinctFrom(runId))
                        .and(EVIDENCE_TRIALS.RESULT.eq(EvidenceTrial.RUNNING)))
                .execute() > 0;
    }

    /** The newest trial of a repo of a project. */
    public Optional<EvidenceTrial> latest(UUID projectId, UUID repoId) {
        return dsl.selectFrom(EVIDENCE_TRIALS)
                .where(EVIDENCE_TRIALS.PROJECT_ID.eq(projectId).and(EVIDENCE_TRIALS.REPO_ID.eq(repoId)))
                .orderBy(EVIDENCE_TRIALS.CREATED_AT.desc(), EVIDENCE_TRIALS.ID.desc())
                .limit(1).fetchOptional().map(EvidenceTrialRepository::toDomain);
    }

    /** The trial a run carries out. */
    public Optional<EvidenceTrial> findByRun(UUID runId) {
        return dsl.selectFrom(EVIDENCE_TRIALS).where(EVIDENCE_TRIALS.RUN_ID.eq(runId)).limit(1).fetchOptional()
                .map(EvidenceTrialRepository::toDomain);
    }

    /** The trial of this project, repo, head and image (null: the default image), if there is one. */
    public Optional<EvidenceTrial> findByHead(UUID projectId, UUID repoId, String headSha, String imageTag) {
        return dsl.selectFrom(EVIDENCE_TRIALS).where(EVIDENCE_TRIALS.PROJECT_ID.eq(projectId)
                .and(EVIDENCE_TRIALS.REPO_ID.eq(repoId)).and(EVIDENCE_TRIALS.HEAD_SHA.eq(headSha))
                .and(EVIDENCE_TRIALS.IMAGE_TAG.isNotDistinctFrom(imageTag)))
                .fetchOptional().map(EvidenceTrialRepository::toDomain);
    }

    /**
     * Starts an {@code unavailable} trial again with a new run: it said nothing about the commands. False
     * when the trial is no longer {@code unavailable}.
     */
    public boolean retry(UUID id, List<String> commands, UUID runId) {
        return dsl.update(EVIDENCE_TRIALS)
                .set(EVIDENCE_TRIALS.RESULT, EvidenceTrial.RUNNING)
                .set(EVIDENCE_TRIALS.COMMANDS, json(commands))
                .setNull(EVIDENCE_TRIALS.OUTPUT_TAIL)
                .set(EVIDENCE_TRIALS.RUN_ID, runId)
                .where(EVIDENCE_TRIALS.ID.eq(id).and(EVIDENCE_TRIALS.RESULT.eq(EvidenceTrial.UNAVAILABLE)))
                .execute() > 0;
    }

    /** Whether a trial of the project is still {@code running} and its run queued or running. */
    public boolean pending(UUID projectId) {
        return dsl.fetchExists(dsl.selectOne().from(EVIDENCE_TRIALS).join(RUNS).on(RUNS.ID.eq(EVIDENCE_TRIALS.RUN_ID))
                .where(EVIDENCE_TRIALS.PROJECT_ID.eq(projectId)
                        .and(EVIDENCE_TRIALS.RESULT.eq(EvidenceTrial.RUNNING))
                        .and(RUNS.STATUS.in("queued", "running"))));
    }

    /** The run of the project's pending trial (still {@code running}, its run queued or running), newest first. */
    public Optional<UUID> pendingRun(UUID projectId) {
        return dsl.select(EVIDENCE_TRIALS.RUN_ID).from(EVIDENCE_TRIALS).join(RUNS).on(RUNS.ID.eq(EVIDENCE_TRIALS.RUN_ID))
                .where(EVIDENCE_TRIALS.PROJECT_ID.eq(projectId)
                        .and(EVIDENCE_TRIALS.RESULT.eq(EvidenceTrial.RUNNING))
                        .and(RUNS.STATUS.in("queued", "running")))
                .orderBy(RUNS.QUEUED_AT.desc()).limit(1).fetchOptional(EVIDENCE_TRIALS.RUN_ID);
    }

    /** A trial left {@code running} whose run has ended, and how the run ended. */
    public record Ended(EvidenceTrial trial, String runError) {}

    /**
     * Trials still {@code running} whose run ended without finishing them: a run the reaper ended (its
     * lease ran out, a previous coordinator left it), or one that is gone.
     */
    public List<Ended> runningWithEndedRun() {
        return dsl.select(EVIDENCE_TRIALS.fields()).select(RUNS.ERROR, RUNS.STATUS).from(EVIDENCE_TRIALS)
                .leftJoin(RUNS).on(RUNS.ID.eq(EVIDENCE_TRIALS.RUN_ID))
                .where(EVIDENCE_TRIALS.RESULT.eq(EvidenceTrial.RUNNING)
                        .and(RUNS.ID.isNull().or(RUNS.STATUS.notIn("queued", "running"))))
                .orderBy(EVIDENCE_TRIALS.CREATED_AT.asc())
                .fetch(r -> new Ended(toDomain(r.into(EVIDENCE_TRIALS)),
                        r.get(RUNS.STATUS) == null ? "gone" : r.get(RUNS.ERROR) != null ? r.get(RUNS.ERROR)
                                : r.get(RUNS.STATUS)));
    }

    private static JSONB json(List<String> commands) {
        try {
            return JSONB.jsonb(JSON.writeValueAsString(commands));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("commands cannot be written", e);
        }
    }

    private static EvidenceTrial toDomain(EvidenceTrialsRecord r) {
        List<String> commands;
        try {
            commands = JSON.readValue(r.getCommands().data(),
                    JSON.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable commands of trial " + r.getId(), e);
        }
        return new EvidenceTrial(r.getId(), r.getProjectId(), r.getRepoId(), r.getHeadSha(), commands,
                r.getResult(), r.getOutputTail(), r.getRunId(), r.getCreatedAt(), r.getImageTag());
    }
}
