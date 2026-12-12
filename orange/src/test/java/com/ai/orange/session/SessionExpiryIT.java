package com.ai.orange.session;

import static com.ai.orange.db.jooq.Tables.SESSIONS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.json.Json;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * An item about a session does not outlive the session: when nothing has been heard from it for
 * {@code stale-after}, the sweep resolves its items. A session that finished and sat idle files
 * nothing; the brief mentions it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class SessionExpiryIT {

    @Autowired SessionService sessionService;
    @Autowired SessionRepository sessions;
    @Autowired AttentionRepository attention;
    @Autowired AttentionService attentionService;
    @Autowired DSLContext dsl;

    String sessionId = "sess-" + UUID.randomUUID();

    void event(String type, String payload) throws Exception {
        sessionService.apply(NeutralEvent.parse(Json.mapper().readTree(
                "{\"event_id\":\"" + UUID.randomUUID() + "\",\"harness\":\"claude-code\",\"session_id\":\""
                        + sessionId + "\",\"type\":\"" + type + "\",\"node\":\"test-node\",\"payload\":" + payload + "}")));
    }

    Session session() {
        return sessions.find("claude-code", sessionId).orElseThrow();
    }

    List<AttentionItem> items() {
        return attention.findBySession(session().id());
    }

    void heardFrom(int hoursAgo) {
        dsl.update(SESSIONS).set(SESSIONS.LAST_EVENT_AT, OffsetDateTime.now().minusHours(hoursAgo))
                .where(SESSIONS.ID.eq(session().id())).execute();
    }

    void waitingSession() throws Exception {
        event("user_prompt", "{\"prompt\":\"go\"}");
        attentionService.raise(AttentionItem.SESSION_WAITING, "test:" + sessionId, AttentionItem.NORMAL, null,
                session().id(), "waits", "body");
    }

    @Test
    void aStaleSessionsItemsResolve() throws Exception {
        waitingSession();
        heardFrom(13);
        sessionService.sweep();
        assertThat(items()).singleElement().satisfies(i -> {
            assertThat(i.status()).isEqualTo(AttentionItem.RESOLVED);
            assertThat(i.resolvedBy()).isEqualTo("orange");
            assertThat(i.resolution()).startsWith("stale:").doesNotContain("\n");
        });
    }

    @Test
    void freshSessionKeepsItsItem() throws Exception {
        waitingSession();
        heardFrom(1);
        sessionService.sweep();
        assertThat(items()).singleElement().extracting(AttentionItem::status).isEqualTo(AttentionItem.OPEN);
    }

    @Test
    void noIdleItemIsFiled() throws Exception {
        event("user_prompt", "{\"prompt\":\"go\"}");
        event("stopped", "{\"last_message\":\"Done. All finished.\"}");
        assertThat(session().waitingReason()).isEqualTo(Session.WAIT_FINISHED);
        dsl.update(SESSIONS).set(SESSIONS.WAITING_SINCE, OffsetDateTime.now().minusMinutes(16))
                .where(SESSIONS.ID.eq(session().id())).execute();
        sessionService.sweep();
        assertThat(items()).isEmpty();
    }
}
