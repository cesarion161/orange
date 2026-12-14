package com.ai.orange.evidence;

import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.EVIDENCE;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SESSIONS;
import static com.ai.orange.db.jooq.Tables.TASKS;

import com.ai.orange.db.jooq.tables.records.EvidenceRecord;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunStatus;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

@Repository
public class EvidenceRepository {

    public static final String DIFF_REVIEW = "diff_review";

    private final DSLContext dsl;

    public EvidenceRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Evidence record(UUID taskId, UUID runId, String headSha, String kind, String command, Integer exitCode,
                           String outputTail, boolean passed) {
        return toDomain(dsl.insertInto(EVIDENCE)
                .set(EVIDENCE.TASK_ID, taskId)
                .set(EVIDENCE.RUN_ID, runId)
                .set(EVIDENCE.HEAD_SHA, headSha)
                .set(EVIDENCE.KIND, kind)
                .set(EVIDENCE.COMMAND, command)
                .set(EVIDENCE.EXIT_CODE, exitCode)
                .set(EVIDENCE.OUTPUT_TAIL, outputTail)
                .set(EVIDENCE.PASSED, passed)
                .returning()
                .fetchOne());
    }

    /** A check of a head of one of the user's sessions. */
    public Evidence recordForSession(UUID sessionId, UUID runId, String headSha, String kind, String command,
                                     Integer exitCode, String outputTail, boolean passed) {
        return toDomain(dsl.insertInto(EVIDENCE)
                .set(EVIDENCE.SESSION_ID, sessionId)
                .set(EVIDENCE.RUN_ID, runId)
                .set(EVIDENCE.HEAD_SHA, headSha)
                .set(EVIDENCE.KIND, kind)
                .set(EVIDENCE.COMMAND, command)
                .set(EVIDENCE.EXIT_CODE, exitCode)
                .set(EVIDENCE.OUTPUT_TAIL, outputTail)
                .set(EVIDENCE.PASSED, passed)
                .returning()
                .fetchOne());
    }

    /** A check of a head a deploy verified itself (R7 spec §5.1: a head nobody verified). */
    public Evidence recordForDeploy(UUID deployId, UUID runId, String headSha, String kind, String command,
                                    Integer exitCode, String outputTail, boolean passed) {
        return toDomain(dsl.insertInto(EVIDENCE)
                .set(EVIDENCE.DEPLOY_ID, deployId)
                .set(EVIDENCE.RUN_ID, runId)
                .set(EVIDENCE.HEAD_SHA, headSha)
                .set(EVIDENCE.KIND, kind)
                .set(EVIDENCE.COMMAND, command)
                .set(EVIDENCE.EXIT_CODE, exitCode)
                .set(EVIDENCE.OUTPUT_TAIL, outputTail)
                .set(EVIDENCE.PASSED, passed)
                .returning()
                .fetchOne());
    }

    /** All evidence of a deploy, oldest first. */
    public List<Evidence> findByDeploy(UUID deployId) {
        return dsl.selectFrom(EVIDENCE)
                .where(EVIDENCE.DEPLOY_ID.eq(deployId))
                .orderBy(EVIDENCE.CREATED_AT.asc(), EVIDENCE.ID.asc())
                .fetch().map(EvidenceRepository::toDomain);
    }

    /** {@link #passedOn(UUID, String, Collection)} with no command required by name. */
    public boolean passedOn(UUID projectId, String sha) {
        return passedOn(projectId, sha, List.of());
    }

    /**
     * Whether {@code sha} has passing evidence in the project (R7 spec §5.1, builder's call R7-1): one {@code verify}
     * run of a task, a session or a deploy of the project that succeeded, checked that exact head, ran every command
     * of {@code commands} (and at least one), and recorded no check that failed. Passing is what a verify's passing
     * is: every check of one run, never checks gathered from several. Diff reviews are not commands.
     */
    public boolean passedOn(UUID projectId, String sha, Collection<String> commands) {
        if (projectId == null || sha == null || sha.isBlank()) return false;
        Field<UUID> project = DSL.coalesce(TASKS.PROJECT_ID, SESSIONS.PROJECT_ID, DEPLOYS.PROJECT_ID);
        Map<UUID, List<Check>> byRun = new LinkedHashMap<>();
        dsl.select(EVIDENCE.RUN_ID, EVIDENCE.COMMAND, EVIDENCE.PASSED)
                .from(EVIDENCE)
                .join(RUNS).on(RUNS.ID.eq(EVIDENCE.RUN_ID))
                .leftJoin(TASKS).on(TASKS.ID.eq(EVIDENCE.TASK_ID))
                .leftJoin(SESSIONS).on(SESSIONS.ID.eq(EVIDENCE.SESSION_ID))
                .leftJoin(DEPLOYS).on(DEPLOYS.ID.eq(EVIDENCE.DEPLOY_ID))
                .where(EVIDENCE.HEAD_SHA.eq(sha))
                .and(project.eq(projectId))
                .and(EVIDENCE.KIND.ne(DIFF_REVIEW))
                .and(RUNS.KIND.eq(RunKind.VERIFY.dbValue()))
                .and(RUNS.STATUS.eq(RunStatus.SUCCEEDED.dbValue()))
                .fetch()
                .forEach(r -> byRun.computeIfAbsent(r.value1(), k -> new ArrayList<>())
                        .add(new Check(r.value2(), Boolean.TRUE.equals(r.value3()))));
        return byRun.values().stream().anyMatch(checks -> !checks.isEmpty()
                && checks.stream().allMatch(Check::passed)
                && checks.stream().map(Check::command).toList().containsAll(commands));
    }

    private record Check(String command, boolean passed) {}

    /** All evidence of a session, newest first. */
    public List<Evidence> findBySession(UUID sessionId) {
        return dsl.selectFrom(EVIDENCE)
                .where(EVIDENCE.SESSION_ID.eq(sessionId))
                .orderBy(EVIDENCE.CREATED_AT.desc(), EVIDENCE.ID.desc())
                .fetch().map(EvidenceRepository::toDomain);
    }

    /** Whether a session's head has a passing diff review (its own, or one carried over by a clean rebase). */
    public boolean sessionHasPassingDiffReview(UUID sessionId, String headSha) {
        return dsl.fetchExists(EVIDENCE, EVIDENCE.SESSION_ID.eq(sessionId)
                .and(EVIDENCE.HEAD_SHA.eq(headSha))
                .and(EVIDENCE.KIND.eq(DIFF_REVIEW))
                .and(EVIDENCE.PASSED.isTrue()));
    }

    /** Evidence for one head of a task, oldest first. */
    public List<Evidence> findByTaskAndHead(UUID taskId, String headSha) {
        return dsl.selectFrom(EVIDENCE)
                .where(EVIDENCE.TASK_ID.eq(taskId).and(EVIDENCE.HEAD_SHA.eq(headSha)))
                .orderBy(EVIDENCE.CREATED_AT.asc(), EVIDENCE.ID.asc())
                .fetch().map(EvidenceRepository::toDomain);
    }

    /** Whether the head has a passing diff review (its own, or one carried over by a clean rebase). */
    public boolean hasPassingDiffReview(UUID taskId, String headSha) {
        return dsl.fetchExists(EVIDENCE, EVIDENCE.TASK_ID.eq(taskId)
                .and(EVIDENCE.HEAD_SHA.eq(headSha))
                .and(EVIDENCE.KIND.eq(DIFF_REVIEW))
                .and(EVIDENCE.PASSED.isTrue()));
    }

    /** Whether the task's most recent diff review, of any head, found gaps. */
    public boolean lastDiffReviewFoundGaps(UUID taskId) {
        Boolean passed = dsl.select(EVIDENCE.PASSED).from(EVIDENCE)
                .where(EVIDENCE.TASK_ID.eq(taskId).and(EVIDENCE.KIND.eq(DIFF_REVIEW)))
                .orderBy(EVIDENCE.CREATED_AT.desc(), EVIDENCE.ID.desc())
                .limit(1)
                .fetchOne(EVIDENCE.PASSED);
        return Boolean.FALSE.equals(passed);
    }

    /** All evidence of a task, newest first. */
    public List<Evidence> findByTask(UUID taskId) {
        return dsl.selectFrom(EVIDENCE)
                .where(EVIDENCE.TASK_ID.eq(taskId))
                .orderBy(EVIDENCE.CREATED_AT.desc(), EVIDENCE.ID.desc())
                .fetch().map(EvidenceRepository::toDomain);
    }

    static Evidence toDomain(EvidenceRecord r) {
        return new Evidence(r.getId(), r.getTaskId(), r.getRunId(), r.getHeadSha(), r.getKind(), r.getCommand(),
                r.getExitCode(), r.getOutputTail(), Boolean.TRUE.equals(r.getPassed()), r.getCreatedAt(), r.getSessionId(),
                r.getDeployId());
    }
}
