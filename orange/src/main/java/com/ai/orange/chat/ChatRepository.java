package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static com.ai.orange.db.jooq.Tables.CHAT_MESSAGES;

import com.ai.orange.db.jooq.tables.records.ChatActionsRecord;
import com.ai.orange.db.jooq.tables.records.ChatMessagesRecord;
import com.ai.orange.db.jooq.tables.records.ChatsRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ChatRepository {

    /** A chat for the list: its last line and, while its item is open, the item's urgency. */
    public record ChatListRow(Chat chat, String lastLine, String itemUrgency, boolean needsYou) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DSLContext dsl;

    public ChatRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Chat create(String title, String origin, UUID attentionId, UUID briefId, UUID projectId) {
        return toChat(dsl.insertInto(CHATS)
                .set(CHATS.TITLE, title).set(CHATS.ORIGIN, origin)
                .set(CHATS.ATTENTION_ID, attentionId).set(CHATS.BRIEF_ID, briefId).set(CHATS.PROJECT_ID, projectId)
                .returning().fetchOne());
    }

    public Optional<Chat> find(UUID id) {
        return dsl.selectFrom(CHATS).where(CHATS.ID.eq(id)).fetchOptional().map(ChatRepository::toChat);
    }

    public Optional<Chat> findByAttention(UUID attentionId) {
        return dsl.selectFrom(CHATS).where(CHATS.ATTENTION_ID.eq(attentionId)).fetchOptional().map(ChatRepository::toChat);
    }

    public Optional<Chat> findByBrief(UUID briefId) {
        return dsl.selectFrom(CHATS).where(CHATS.BRIEF_ID.eq(briefId)).fetchOptional().map(ChatRepository::toChat);
    }

    /** Chats needing the user first (critical, urgent, normal), then the most recently written. */
    public List<ChatListRow> list(boolean archived, int limit) {
        Field<String> lastLine = DSL.field(DSL.select(CHAT_MESSAGES.BODY).from(CHAT_MESSAGES)
                .where(CHAT_MESSAGES.CHAT_ID.eq(CHATS.ID))
                .orderBy(CHAT_MESSAGES.CREATED_AT.desc(), CHAT_MESSAGES.ID.desc()).limit(1)).as("last_line");
        Field<String> openRaw = DSL.when(ATTENTION_ITEMS.STATUS.ne("resolved"), ATTENTION_ITEMS.URGENCY);
        Field<String> openUrgency = openRaw.as("open_urgency");
        Field<Integer> rank = DSL.when(openRaw.eq("critical"), 0).when(openRaw.eq("urgent"), 1)
                .when(openRaw.eq("normal"), 2).otherwise(3);
        return dsl.select(CHATS.fields()).select(lastLine, openUrgency)
                .from(CHATS).leftJoin(ATTENTION_ITEMS).on(ATTENTION_ITEMS.ID.eq(CHATS.ATTENTION_ID))
                .where(CHATS.STATUS.eq(archived ? Chat.ARCHIVED : Chat.ACTIVE))
                .orderBy(rank.asc(), CHATS.LAST_MESSAGE_AT.desc(), CHATS.ID.desc())
                .limit(limit)
                .fetch(r -> new ChatListRow(toChat(r.into(CHATS)), r.get(lastLine), r.get(openUrgency),
                        r.get(openUrgency) != null));
    }

    /** The kind of the chat's attention item while that is open (the app's quick answers); empty otherwise. */
    public Optional<String> openItemKind(UUID chatId) {
        return dsl.select(ATTENTION_ITEMS.KIND).from(CHATS)
                .join(ATTENTION_ITEMS).on(ATTENTION_ITEMS.ID.eq(CHATS.ATTENTION_ID))
                .where(CHATS.ID.eq(chatId).and(ATTENTION_ITEMS.STATUS.ne("resolved")))
                .fetchOptional(ATTENTION_ITEMS.KIND);
    }

    public void setTitle(UUID id, String title) {
        dsl.update(CHATS).set(CHATS.TITLE, title).where(CHATS.ID.eq(id)).execute();
    }

    /** Sets the title a chat run chose, once per chat; false when one was set before (or no such chat). */
    public boolean setTitleOnce(UUID id, String title) {
        return dsl.update(CHATS).set(CHATS.TITLE, title).set(CHATS.TITLE_SET, true)
                .where(CHATS.ID.eq(id).and(CHATS.TITLE_SET.isFalse())).execute() == 1;
    }

    /** Marks a chat changed without changing what it shows (its item was resolved): the list hears of it. */
    public void touch(UUID id) {
        dsl.update(CHATS).set(CHATS.UPDATED_AT, OffsetDateTime.now()).where(CHATS.ID.eq(id)).execute();
    }

    public void archive(UUID id) {
        dsl.update(CHATS).set(CHATS.STATUS, Chat.ARCHIVED).where(CHATS.ID.eq(id)).execute();
    }

    public void delete(UUID id) {
        dsl.deleteFrom(CHATS).where(CHATS.ID.eq(id)).execute();
    }

    /** Adds a message and moves the chat's last-message time, in one transaction. */
    @Transactional
    public ChatMessage addMessage(UUID chatId, String author, String body, UUID runId, String status) {
        ChatMessage m = toMessage(dsl.insertInto(CHAT_MESSAGES)
                .set(CHAT_MESSAGES.CHAT_ID, chatId).set(CHAT_MESSAGES.AUTHOR, author).set(CHAT_MESSAGES.BODY, body)
                .set(CHAT_MESSAGES.RUN_ID, runId).set(CHAT_MESSAGES.STATUS, status)
                .returning().fetchOne());
        dsl.update(CHATS).set(CHATS.LAST_MESSAGE_AT, m.createdAt()).where(CHATS.ID.eq(chatId)).execute();
        return m;
    }

    public void finishMessage(UUID messageId, String body, String status) {
        dsl.update(CHAT_MESSAGES).set(CHAT_MESSAGES.BODY, body).set(CHAT_MESSAGES.STATUS, status)
                .where(CHAT_MESSAGES.ID.eq(messageId)).execute();
    }

    /** Finishes a reply with the run that wrote it; the message as it is now, empty when it is gone. */
    public Optional<ChatMessage> finishMessage(UUID messageId, String body, String status, UUID runId) {
        return dsl.update(CHAT_MESSAGES).set(CHAT_MESSAGES.BODY, body).set(CHAT_MESSAGES.STATUS, status)
                .set(CHAT_MESSAGES.RUN_ID, runId)
                .where(CHAT_MESSAGES.ID.eq(messageId)).returning().fetchOptional().map(ChatRepository::toMessage);
    }

    /** A chat's newest {@code n} messages, oldest first. */
    public List<ChatMessage> latestMessages(UUID chatId, int n) {
        List<ChatMessage> newest = dsl.selectFrom(CHAT_MESSAGES).where(CHAT_MESSAGES.CHAT_ID.eq(chatId))
                .orderBy(CHAT_MESSAGES.CREATED_AT.desc(), CHAT_MESSAGES.ID.desc()).limit(n)
                .fetch().map(ChatRepository::toMessage);
        return newest.reversed();
    }

    public List<ChatMessage> messages(UUID chatId) {
        return dsl.selectFrom(CHAT_MESSAGES).where(CHAT_MESSAGES.CHAT_ID.eq(chatId))
                .orderBy(CHAT_MESSAGES.CREATED_AT, CHAT_MESSAGES.ID).fetch().map(ChatRepository::toMessage);
    }

    /**
     * The user's messages after the last reply (an assistant message, finished or not), oldest first.
     * orange's own lines (a tool note, a "now urgent") answer nothing.
     */
    public List<ChatMessage> unanswered(UUID chatId) {
        List<ChatMessage> all = messages(chatId);
        int from = 0;
        for (int i = 0; i < all.size(); i++) {
            if (ChatMessage.ASSISTANT.equals(all.get(i).author())) from = i + 1;
        }
        return all.subList(from, all.size()).stream().filter(m -> ChatMessage.USER.equals(m.author())).toList();
    }

    public List<ChatMessage> streaming() {
        return dsl.selectFrom(CHAT_MESSAGES).where(CHAT_MESSAGES.STATUS.eq(ChatMessage.STREAMING))
                .orderBy(CHAT_MESSAGES.CREATED_AT).fetch().map(ChatRepository::toMessage);
    }

    public ChatAction addAction(UUID chatId, UUID runId, String tool, JsonNode args, String summary) {
        return toAction(dsl.insertInto(CHAT_ACTIONS)
                .set(CHAT_ACTIONS.CHAT_ID, chatId).set(CHAT_ACTIONS.RUN_ID, runId).set(CHAT_ACTIONS.TOOL, tool)
                .set(CHAT_ACTIONS.ARGUMENTS, JSONB.valueOf(args == null ? "{}" : args.toString()))
                .set(CHAT_ACTIONS.SUMMARY, summary)
                .returning().fetchOne());
    }

    /** Moves a pending action to {@code newStatus}; empty when it is not pending any more. */
    public Optional<ChatAction> claimAction(UUID id, String newStatus) {
        return dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.STATUS, newStatus)
                .where(CHAT_ACTIONS.ID.eq(id).and(CHAT_ACTIONS.STATUS.eq(ChatAction.PENDING)))
                .returning().fetchOptional().map(ChatRepository::toAction);
    }

    /**
     * As {@link #claimAction(UUID, String)}, and only while the action is younger than {@code maxAge}:
     * an action past it is expired whether or not the sweep has reached it.
     */
    public Optional<ChatAction> claimAction(UUID id, String newStatus, Duration maxAge) {
        return dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.STATUS, newStatus)
                .where(CHAT_ACTIONS.ID.eq(id).and(CHAT_ACTIONS.STATUS.eq(ChatAction.PENDING))
                        .and(CHAT_ACTIONS.CREATED_AT.ge(OffsetDateTime.now().minus(maxAge))))
                .returning().fetchOptional().map(ChatRepository::toAction);
    }

    /** A chat's actions, pending or not, oldest first. */
    public List<ChatAction> actions(UUID chatId) {
        return dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.CHAT_ID.eq(chatId))
                .orderBy(CHAT_ACTIONS.CREATED_AT, CHAT_ACTIONS.ID).fetch().map(ChatRepository::toAction);
    }

    public Optional<ChatAction> findAction(UUID id) {
        return dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(id)).fetchOptional().map(ChatRepository::toAction);
    }

    public void finishAction(UUID id, String result) {
        dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.RESULT, result).where(CHAT_ACTIONS.ID.eq(id)).execute();
    }

    /** Expires pending actions older than {@code olderThan}; the number expired. */
    public int expireActions(Duration olderThan) {
        return dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.STATUS, ChatAction.EXPIRED)
                .where(CHAT_ACTIONS.STATUS.eq(ChatAction.PENDING)
                        .and(CHAT_ACTIONS.CREATED_AT.lt(OffsetDateTime.now().minus(olderThan))))
                .execute();
    }

    private static Chat toChat(ChatsRecord r) {
        return new Chat(r.getId(), r.getTitle(), r.getOrigin(), r.getStatus(), r.getAttentionId(), r.getBriefId(),
                r.getProjectId(), r.getLastMessageAt(), r.getCreatedAt());
    }

    private static ChatMessage toMessage(ChatMessagesRecord r) {
        return new ChatMessage(r.getId(), r.getChatId(), r.getAuthor(), r.getBody(), r.getRunId(), r.getStatus(),
                r.getCreatedAt());
    }

    private static ChatAction toAction(ChatActionsRecord r) {
        JsonNode args;
        try {
            args = JSON.readTree(r.getArguments().data());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return new ChatAction(r.getId(), r.getChatId(), r.getRunId(), r.getTool(), args, r.getSummary(),
                r.getStatus(), r.getResult(), r.getCreatedAt());
    }
}
