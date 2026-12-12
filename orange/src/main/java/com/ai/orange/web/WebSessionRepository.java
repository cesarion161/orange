package com.ai.orange.web;

import static com.ai.orange.db.jooq.Tables.WEB_SESSIONS;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** The web app's login sessions, by the hash of their cookie's id. */
@Repository
public class WebSessionRepository {

    private final DSLContext dsl;

    public WebSessionRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public void insert(String idHash, String userAgent) {
        dsl.insertInto(WEB_SESSIONS).set(WEB_SESSIONS.ID_HASH, idHash).set(WEB_SESSIONS.USER_AGENT, userAgent).execute();
    }

    /**
     * Marks the session used now and returns when it was last used before; empty when it is unknown
     * or was idle longer than {@code idle}.
     */
    public Optional<OffsetDateTime> use(String idHash, Duration idle) {
        OffsetDateTime before = dsl.select(WEB_SESSIONS.LAST_USED_AT).from(WEB_SESSIONS)
                .where(WEB_SESSIONS.ID_HASH.eq(idHash)).fetchOne(WEB_SESSIONS.LAST_USED_AT);
        if (before == null || !touch(idHash, idle)) return Optional.empty();
        return Optional.of(before);
    }

    /** Marks the session used now; false when it is unknown or was idle longer than {@code idle}. */
    public boolean touch(String idHash, Duration idle) {
        OffsetDateTime now = OffsetDateTime.now();
        return dsl.update(WEB_SESSIONS).set(WEB_SESSIONS.LAST_USED_AT, now)
                .where(WEB_SESSIONS.ID_HASH.eq(idHash).and(WEB_SESSIONS.LAST_USED_AT.gt(now.minus(idle))))
                .execute() > 0;
    }

    public void delete(String idHash) {
        dsl.deleteFrom(WEB_SESSIONS).where(WEB_SESSIONS.ID_HASH.eq(idHash)).execute();
    }

    /** Whether the session exists and was used within {@code idle}, without marking it used. */
    public boolean live(String idHash, Duration idle) {
        return dsl.fetchExists(WEB_SESSIONS, WEB_SESSIONS.ID_HASH.eq(idHash)
                .and(WEB_SESSIONS.LAST_USED_AT.gt(OffsetDateTime.now().minus(idle))));
    }

    /** Deletes the sessions idle longer than {@code idle}; how many went. */
    public int deleteIdle(Duration idle) {
        return dsl.deleteFrom(WEB_SESSIONS).where(WEB_SESSIONS.LAST_USED_AT.le(OffsetDateTime.now().minus(idle)))
                .execute();
    }
}
