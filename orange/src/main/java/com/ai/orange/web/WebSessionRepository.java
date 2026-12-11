package com.ai.orange.web;

import static com.ai.orange.db.jooq.Tables.WEB_SESSIONS;

import java.time.Duration;
import java.time.OffsetDateTime;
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
}
