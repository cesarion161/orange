package com.ai.orange.session;

import static com.ai.orange.db.jooq.Tables.SESSIONS;
import static com.ai.orange.db.jooq.Tables.SESSION_EVENTS;

import com.ai.orange.db.jooq.tables.records.SessionsRecord;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

@Repository
public class SessionRepository {

    private final DSLContext dsl;

    public SessionRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Optional<Session> findById(UUID id) {
        return dsl.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).fetchOptional().map(SessionRepository::toDomain);
    }

    /** The session with this harness id, locked for the caller's transaction. */
    public Optional<Session> lock(String harness, String externalId) {
        return dsl.selectFrom(SESSIONS)
                .where(SESSIONS.HARNESS.eq(harness).and(SESSIONS.EXTERNAL_ID.eq(externalId)))
                .forUpdate().fetchOptional().map(SessionRepository::toDomain);
    }

    public Optional<Session> lock(UUID id) {
        return dsl.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).forUpdate().fetchOptional()
                .map(SessionRepository::toDomain);
    }

    public Optional<Session> find(String harness, String externalId) {
        return dsl.selectFrom(SESSIONS)
                .where(SESSIONS.HARNESS.eq(harness).and(SESSIONS.EXTERNAL_ID.eq(externalId)))
                .fetchOptional().map(SessionRepository::toDomain);
    }

    public Session insert(String harness, String externalId, String nodeId) {
        return toDomain(dsl.insertInto(SESSIONS)
                .set(SESSIONS.HARNESS, harness)
                .set(SESSIONS.EXTERNAL_ID, externalId)
                .set(SESSIONS.NODE_ID, nodeId)
                .returning().fetchOne());
    }

    /** Writes the whole mutable state of a session. */
    public void save(Session s) {
        dsl.update(SESSIONS)
                .set(SESSIONS.PROJECT_ID, s.projectId())
                .set(SESSIONS.NODE_ID, s.nodeId())
                .set(SESSIONS.CWD, s.cwd())
                .set(SESSIONS.REPO_ROOT, s.repoRoot())
                .set(SESSIONS.BRANCH, s.branch())
                .set(SESSIONS.WORKTREE, s.worktree())
                .set(SESSIONS.INTENT, s.intent())
                .set(SESSIONS.STATUS, s.status())
                .set(SESSIONS.WAITING_REASON, s.waitingReason())
                .set(SESSIONS.WAITING_SINCE, s.waitingSince())
                .set(SESSIONS.LAST_MESSAGE, s.lastMessage())
                .set(SESSIONS.AUTO_CONTINUES, s.autoContinues())
                .set(SESSIONS.LAST_EVENT_AT, s.lastEventAt())
                .set(SESSIONS.LAST_USER_PROMPT_AT, s.lastUserPromptAt())
                .set(SESSIONS.CLOSED_REASON, s.closedReason())
                .set(SESSIONS.STOP_EVENT_ID, s.stopEventId())
                .set(SESSIONS.HEAD_SHA, s.headSha())
                .set(SESSIONS.DIRTY_FILES, dirtyJson(s.dirtyFiles()))
                .set(SESSIONS.STEERING, s.steering())
                .where(SESSIONS.ID.eq(s.id()))
                .execute();
    }

    public void addEvent(UUID sessionId, String type, JSONB payload, OffsetDateTime occurredAt) {
        dsl.insertInto(SESSION_EVENTS)
                .set(SESSION_EVENTS.SESSION_ID, sessionId)
                .set(SESSION_EVENTS.TYPE, type)
                .set(SESSION_EVENTS.PAYLOAD, payload)
                .set(SESSION_EVENTS.OCCURRED_AT, occurredAt)
                .execute();
    }

    /** One applied event, as the judge's prompt shows it. */
    public record Turn(String type, String payload, java.time.OffsetDateTime at) {}

    /** The session's latest stops, oldest first. */
    public List<Turn> recentStops(UUID sessionId, int limit) {
        return recent(sessionId, NeutralEvent.STOPPED, limit);
    }

    /** The user's latest prompts in the session, oldest first. */
    public List<Turn> recentUserPrompts(UUID sessionId, int limit) {
        return recent(sessionId, NeutralEvent.USER_PROMPT, limit);
    }

    private List<Turn> recent(UUID sessionId, String type, int limit) {
        List<Turn> turns = new java.util.ArrayList<>(dsl.select(SESSION_EVENTS.TYPE, SESSION_EVENTS.PAYLOAD,
                        SESSION_EVENTS.RECEIVED_AT)
                .from(SESSION_EVENTS)
                .where(SESSION_EVENTS.SESSION_ID.eq(sessionId).and(SESSION_EVENTS.TYPE.eq(type)))
                .orderBy(SESSION_EVENTS.ID.desc()).limit(limit)
                .fetch(r -> new Turn(r.value1(), r.value2().data(), r.value3())));
        java.util.Collections.reverse(turns);
        return turns;
    }

    /** Sessions orange is deciding for right now. */
    /** Sessions whose stop orange is still deciding: being judged, or being verified. */
    public List<Session> findJudging() {
        return dsl.selectFrom(SESSIONS).where(SESSIONS.STATUS.in(Session.JUDGING, Session.VERIFYING)).fetch()
                .map(SessionRepository::toDomain);
    }

    public int countEvents(UUID sessionId) {
        return dsl.fetchCount(SESSION_EVENTS, SESSION_EVENTS.SESSION_ID.eq(sessionId));
    }

    /** Sessions that are waiting for someone, longest wait first. */
    public List<Session> findWaiting() {
        return dsl.selectFrom(SESSIONS).where(SESSIONS.WAITING_SINCE.isNotNull())
                .orderBy(SESSIONS.WAITING_SINCE.asc()).fetch().map(SessionRepository::toDomain);
    }

    /** Sessions, most recently heard from first; without the ended ones unless {@code includeEnded}. */
    public List<Session> findRecent(boolean includeEnded, UUID projectId, int limit) {
        Condition where = includeEnded ? DSL.noCondition() : SESSIONS.STATUS.ne(Session.ENDED);
        if (projectId != null) where = where.and(SESSIONS.PROJECT_ID.eq(projectId));
        return dsl.selectFrom(SESSIONS).where(where)
                .orderBy(SESSIONS.LAST_EVENT_AT.desc(), SESSIONS.ID.desc()).limit(limit)
                .fetch().map(SessionRepository::toDomain);
    }

    /** Gives a repo's sessions to the project that now owns the repo. */
    public int moveToProject(String nodeId, String repoRoot, UUID projectId) {
        return dsl.update(SESSIONS).set(SESSIONS.PROJECT_ID, projectId)
                .where(SESSIONS.NODE_ID.eq(nodeId).and(SESSIONS.REPO_ROOT.eq(repoRoot)))
                .execute();
    }

    static Session toDomain(SessionsRecord r) {
        return new Session(r.getId(), r.getProjectId(), r.getHarness(), r.getExternalId(), r.getNodeId(), r.getCwd(),
                r.getRepoRoot(), r.getBranch(), r.getWorktree(), r.getIntent(), r.getStatus(), r.getWaitingReason(),
                r.getWaitingSince(), r.getLastMessage(), r.getAutoContinues(), r.getLastEventAt(),
                r.getLastUserPromptAt(), r.getClosedReason(), r.getCreatedAt(), r.getStopEventId(), r.getHeadSha(),
                dirtyFiles(r.getDirtyFiles()), r.getSteering());
    }

    private static JSONB dirtyJson(java.util.List<String> files) {
        if (files == null) return null;
        com.fasterxml.jackson.databind.node.ArrayNode array = com.ai.orange.json.Json.mapper().createArrayNode();
        files.forEach(array::add);
        return JSONB.valueOf(array.toString());
    }

    private static java.util.List<String> dirtyFiles(JSONB json) {
        if (json == null) return null;
        try {
            java.util.List<String> files = new java.util.ArrayList<>();
            com.ai.orange.json.Json.mapper().readTree(json.data()).forEach(n -> files.add(n.asText()));
            return java.util.List.copyOf(files);
        } catch (Exception e) {
            return null;
        }
    }
}
