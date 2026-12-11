package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static com.ai.orange.db.jooq.Tables.CHAT_MESSAGES;
import static com.ai.orange.db.jooq.Tables.WEB_SESSIONS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.web.WebSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Chats, their messages and pending actions, and the web sessions. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ChatRepositoryIT {

    @Autowired ChatRepository chats;
    @Autowired WebSessionRepository sessions;
    @Autowired DSLContext dsl;

    final String tag = "it-" + UUID.randomUUID();

    @AfterEach
    void clean() {
        dsl.deleteFrom(CHATS).where(CHATS.TITLE.like(tag + "%")).execute();
        dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.DEDUPE_KEY.like(tag + "%")).execute();
        dsl.deleteFrom(WEB_SESSIONS).where(WEB_SESSIONS.USER_AGENT.eq(tag)).execute();
    }

    UUID item(String urgency) {
        return dsl.insertInto(ATTENTION_ITEMS)
                .set(ATTENTION_ITEMS.KIND, "task_needs_human")
                .set(ATTENTION_ITEMS.DEDUPE_KEY, tag + UUID.randomUUID())
                .set(ATTENTION_ITEMS.URGENCY, urgency)
                .set(ATTENTION_ITEMS.TITLE, "t")
                .returning(ATTENTION_ITEMS.ID).fetchOne().getId();
    }

    @Test
    void listsNeedsYouFirst() {
        UUID item = item("urgent");
        Chat orange = chats.create(tag + " orange", Chat.ORANGE, item, null, null);
        chats.addMessage(orange.id(), ChatMessage.ORANGE, "old", null, ChatMessage.COMPLETE);
        Chat user = chats.create(tag + " user", Chat.USER, null, null, null);
        chats.addMessage(user.id(), ChatMessage.USER, "newer", null, ChatMessage.COMPLETE);

        var rows = chats.list(false, 1000).stream().filter(r -> r.chat().title().startsWith(tag)).toList();
        assertThat(rows).extracting(r -> r.chat().id()).containsExactly(orange.id(), user.id());
        assertThat(rows.get(0).needsYou()).isTrue();
        assertThat(rows.get(0).itemUrgency()).isEqualTo("urgent");
        assertThat(rows.get(0).lastLine()).isEqualTo("old");
        assertThat(rows.get(1).needsYou()).isFalse();

        dsl.update(ATTENTION_ITEMS).set(ATTENTION_ITEMS.STATUS, "resolved").where(ATTENTION_ITEMS.ID.eq(item)).execute();
        var after = chats.list(false, 1000).stream().filter(r -> r.chat().title().startsWith(tag)).toList();
        assertThat(after).extracting(r -> r.chat().id()).containsExactly(user.id(), orange.id());
        assertThat(after.get(1).needsYou()).isFalse();
        assertThat(chats.findByAttention(item)).isPresent();
    }

    @Test
    void unansweredAreUserMessagesAfterTheLastReply() {
        Chat c = chats.create(tag + " u", Chat.USER, null, null, null);
        chats.addMessage(c.id(), ChatMessage.USER, "one", null, ChatMessage.COMPLETE);
        chats.addMessage(c.id(), ChatMessage.ASSISTANT, "reply", null, ChatMessage.COMPLETE);
        chats.addMessage(c.id(), ChatMessage.USER, "two", null, ChatMessage.COMPLETE);
        chats.addMessage(c.id(), ChatMessage.USER, "three", null, ChatMessage.COMPLETE);

        assertThat(chats.unanswered(c.id())).extracting(ChatMessage::body).containsExactly("two", "three");
        assertThat(chats.messages(c.id())).hasSize(4);
        ChatMessage s = chats.addMessage(c.id(), ChatMessage.ASSISTANT, "", null, ChatMessage.STREAMING);
        assertThat(chats.streaming()).extracting(ChatMessage::id).contains(s.id());
        chats.finishMessage(s.id(), "done", ChatMessage.COMPLETE);
        assertThat(chats.streaming()).extracting(ChatMessage::id).doesNotContain(s.id());
        assertThat(chats.unanswered(c.id())).isEmpty();
    }

    @Test
    void claimActionOnlyOnce() {
        Chat c = chats.create(tag + " a", Chat.USER, null, null, null);
        ChatAction a = chats.addAction(c.id(), null, "orange_cancel", new ObjectMapper().createObjectNode().put("id", "x"), "cancel x");
        assertThat(a.status()).isEqualTo("pending");
        assertThat(a.arguments().get("id").asText()).isEqualTo("x");
        assertThat(chats.claimAction(a.id(), "confirmed")).isPresent();
        assertThat(chats.claimAction(a.id(), "confirmed")).isEmpty();
        chats.finishAction(a.id(), "ok");
        assertThat(dsl.select(CHAT_ACTIONS.RESULT).from(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(a.id())).fetchOne(0)).isEqualTo("ok");
    }

    @Test
    void deletingAChatDeletesItsMessagesAndActions() {
        Chat c = chats.create(tag + " d", Chat.USER, null, null, null);
        chats.addMessage(c.id(), ChatMessage.USER, "m", null, ChatMessage.COMPLETE);
        chats.addAction(c.id(), null, "t", new ObjectMapper().createObjectNode(), "s");
        chats.delete(c.id());
        assertThat(chats.find(c.id())).isEmpty();
        assertThat(dsl.fetchCount(CHAT_MESSAGES, CHAT_MESSAGES.CHAT_ID.eq(c.id()))).isZero();
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(c.id()))).isZero();
    }

    @Test
    void expireActionsFlipsOnlyOlderPendingRows() {
        Chat c = chats.create(tag + " e", Chat.USER, null, null, null);
        var args = new ObjectMapper().createObjectNode();
        ChatAction old = chats.addAction(c.id(), null, "t", args, "old");
        ChatAction fresh = chats.addAction(c.id(), null, "t", args, "fresh");
        dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.CREATED_AT, OffsetDateTime.now().minusHours(25))
                .where(CHAT_ACTIONS.ID.eq(old.id())).execute();
        assertThat(chats.expireActions(Duration.ofHours(24))).isGreaterThanOrEqualTo(1);
        assertThat(chats.claimAction(old.id(), "confirmed")).isEmpty();
        assertThat(chats.claimAction(fresh.id(), "confirmed")).isPresent();
    }

    @Test
    void archiveAndTitle() {
        Chat c = chats.create(tag + " t", Chat.USER, null, null, null);
        chats.archive(c.id());
        assertThat(chats.list(true, 1000)).extracting(r -> r.chat().id()).contains(c.id());
        assertThat(chats.list(false, 1000)).extracting(r -> r.chat().id()).doesNotContain(c.id());
        chats.setTitle(c.id(), tag + " new");
        assertThat(chats.find(c.id()).orElseThrow().title()).isEqualTo(tag + " new");
    }

    @Test
    void webSessionIdleExpiry() {
        String hash = "h-" + UUID.randomUUID();
        sessions.insert(hash, tag);
        assertThat(sessions.touch(hash, Duration.ofMinutes(5))).isTrue();
        dsl.update(WEB_SESSIONS).set(WEB_SESSIONS.LAST_USED_AT, OffsetDateTime.now().minusHours(2))
                .where(WEB_SESSIONS.ID_HASH.eq(hash)).execute();
        assertThat(sessions.touch(hash, Duration.ofHours(1))).isFalse();
        assertThat(sessions.touch("missing", Duration.ofHours(1))).isFalse();
        sessions.delete(hash);
    }
}
