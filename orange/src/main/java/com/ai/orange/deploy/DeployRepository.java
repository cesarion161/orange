package com.ai.orange.deploy;

import static com.ai.orange.db.jooq.Tables.DEPLOYS;

import com.ai.orange.db.jooq.tables.records.DeploysRecord;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The {@code deploys} table (R7 spec §5.3). */
@Repository
public class DeployRepository {

    private final DSLContext dsl;

    public DeployRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** A new deploy of {@code headSha}, in {@code status}; {@code approvedBy} when it is approved at once. */
    public Deploy insert(UUID projectId, String headSha, String fromSha, String status, String reason,
                         boolean hasMigration, String approvedBy) {
        return toDomain(dsl.insertInto(DEPLOYS)
                .set(DEPLOYS.APPROVED_BY, approvedBy)
                .set(DEPLOYS.APPROVED_AT, approvedBy == null ? null : OffsetDateTime.now())
                .set(DEPLOYS.PROJECT_ID, projectId)
                .set(DEPLOYS.HEAD_SHA, headSha)
                .set(DEPLOYS.FROM_SHA, fromSha)
                .set(DEPLOYS.STATUS, status)
                .set(DEPLOYS.REASON, reason)
                .set(DEPLOYS.HAS_MIGRATION, hasMigration)
                .returning().fetchOne());
    }

    public Optional<Deploy> findById(UUID id) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.ID.eq(id)).fetchOptional().map(DeployRepository::toDomain);
    }

    /** Reads the deploy and locks its row until the caller's transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Deploy> lock(UUID id) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.ID.eq(id)).forUpdate().fetchOptional()
                .map(DeployRepository::toDomain);
    }

    /**
     * Takes the deploys' own lock until the caller's transaction ends: decisions that look at more than one row
     * (a newer head superseding, the one deploy past approved) are made one at a time.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAll() {
        dsl.execute("select pg_advisory_xact_lock(hashtext(?))", "orange-deploys");
    }

    /** A project's deploys, newest first. */
    public List<Deploy> ofProject(UUID projectId, int limit) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(projectId))
                .orderBy(DEPLOYS.CREATED_AT.desc(), DEPLOYS.ID.desc())
                .limit(Math.clamp(limit, 1, 200))
                .fetch().map(DeployRepository::toDomain);
    }

    /** Every deploy, newest first. */
    public List<Deploy> latest(int limit) {
        return dsl.selectFrom(DEPLOYS).orderBy(DEPLOYS.CREATED_AT.desc(), DEPLOYS.ID.desc())
                .limit(Math.clamp(limit, 1, 200))
                .fetch().map(DeployRepository::toDomain);
    }

    /** The newest {@code healthy} or {@code laptop} row of the project, or of no project (a laptop row). */
    public Optional<Deploy> deployed(UUID projectId) {
        return dsl.selectFrom(DEPLOYS)
                .where(DEPLOYS.STATUS.in(Deploy.DEPLOYED))
                .and(DEPLOYS.PROJECT_ID.eq(projectId).or(DEPLOYS.PROJECT_ID.isNull()))
                .orderBy(DEPLOYS.DEPLOYED_AT.desc().nullsLast(), DEPLOYS.CREATED_AT.desc(), DEPLOYS.ID.desc())
                .limit(1)
                .fetchOptional().map(DeployRepository::toDomain);
    }

    /** The newest {@code healthy} or {@code laptop} row of any project or none. */
    public Optional<Deploy> deployed() {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.STATUS.in(Deploy.DEPLOYED))
                .orderBy(DEPLOYS.DEPLOYED_AT.desc().nullsLast(), DEPLOYS.CREATED_AT.desc(), DEPLOYS.ID.desc())
                .limit(1)
                .fetchOptional().map(DeployRepository::toDomain);
    }

    /** The deploy in any of {@code statuses} that changed last, of any project. */
    public Optional<Deploy> newestIn(java.util.Collection<String> statuses) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.STATUS.in(statuses))
                .orderBy(DEPLOYS.UPDATED_AT.desc(), DEPLOYS.CREATED_AT.desc(), DEPLOYS.ID.desc())
                .limit(1)
                .fetchOptional().map(DeployRepository::toDomain);
    }

    /** Whether the project has a deploy of {@code headSha}, in any status. */
    public boolean hasHead(UUID projectId, String headSha) {
        return dsl.fetchExists(DEPLOYS, DEPLOYS.PROJECT_ID.eq(projectId).and(DEPLOYS.HEAD_SHA.eq(headSha)));
    }

    /** The project's deploys in any of {@code statuses}, oldest first. */
    public List<Deploy> inStatus(UUID projectId, java.util.Collection<String> statuses) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(projectId)).and(DEPLOYS.STATUS.in(statuses))
                .orderBy(DEPLOYS.CREATED_AT.asc(), DEPLOYS.ID.asc())
                .fetch().map(DeployRepository::toDomain);
    }

    /** Every deploy in any of {@code statuses}, oldest first. */
    public List<Deploy> inStatus(java.util.Collection<String> statuses) {
        return dsl.selectFrom(DEPLOYS).where(DEPLOYS.STATUS.in(statuses))
                .orderBy(DEPLOYS.CREATED_AT.asc(), DEPLOYS.ID.asc())
                .fetch().map(DeployRepository::toDomain);
    }

    /** Moves the deploy from {@code from} to {@code to}; false when it was no longer {@code from}. */
    public boolean move(UUID id, String from, String to) {
        return dsl.update(DEPLOYS).set(DEPLOYS.STATUS, to)
                .where(DEPLOYS.ID.eq(id).and(DEPLOYS.STATUS.eq(from)))
                .execute() > 0;
    }

    /** Moves the deploy from {@code from} to {@code to} with a note; false when it was no longer {@code from}. */
    public boolean move(UUID id, String from, String to, String note) {
        return dsl.update(DEPLOYS).set(DEPLOYS.STATUS, to).set(DEPLOYS.NOTE, note)
                .where(DEPLOYS.ID.eq(id).and(DEPLOYS.STATUS.eq(from)))
                .execute() > 0;
    }

    /** A {@code building} deploy whose jar is built: {@code built}, with the jar, its SHA-256 and the build run. */
    public boolean built(UUID id, String jarPath, String jarSha256, UUID runId) {
        return dsl.update(DEPLOYS).set(DEPLOYS.STATUS, Deploy.BUILT).set(DEPLOYS.JAR_PATH, jarPath)
                .set(DEPLOYS.JAR_SHA256, jarSha256).set(DEPLOYS.RUN_ID, runId).set(DEPLOYS.NOTE, (String) null)
                .where(DEPLOYS.ID.eq(id).and(DEPLOYS.STATUS.eq(Deploy.BUILDING)))
                .execute() > 0;
    }

    /** Approves a deploy that is {@code from}: by the rule or by the user's answer to its item. */
    public boolean approve(UUID id, String from, String by) {
        return dsl.update(DEPLOYS).set(DEPLOYS.STATUS, Deploy.APPROVED).set(DEPLOYS.APPROVED_BY, by)
                .set(DEPLOYS.APPROVED_AT, OffsetDateTime.now())
                .where(DEPLOYS.ID.eq(id).and(DEPLOYS.STATUS.eq(from)))
                .execute() > 0;
    }

    /** Records why a deploy is where it is. */
    public void note(UUID id, String note) {
        dsl.update(DEPLOYS).set(DEPLOYS.NOTE, note).where(DEPLOYS.ID.eq(id)).execute();
    }

    public void setAttention(UUID id, UUID attentionId) {
        dsl.update(DEPLOYS).set(DEPLOYS.ATTENTION_ID, attentionId).where(DEPLOYS.ID.eq(id)).execute();
    }

    static Deploy toDomain(DeploysRecord r) {
        return new Deploy(r.getId(), r.getProjectId(), r.getHeadSha(), r.getFromSha(), r.getStatus(), r.getReason(),
                r.getApprovedBy(), r.getAttentionId(), Boolean.TRUE.equals(r.getHasMigration()), r.getJarPath(),
                r.getJarSha256(), r.getRunId(), r.getDumpPath(), r.getNote(), r.getApprovedAt(), r.getDeployedAt(),
                r.getCreatedAt(), r.getUpdatedAt());
    }
}
