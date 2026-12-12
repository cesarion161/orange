package com.ai.orange.chat;

import com.ai.orange.listener.PgNotificationEvent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * What the chats' open pages hear (steering-chats spec §8.3): in-process fan-out to subscribers.
 * A reply's chunks are only ever published here (they are never in the database); messages,
 * actions and list changes are published by the code that writes them, and also arrive through
 * {@code LISTEN chat_changed / chat_message}, so rows another transaction wrote reach subscribers
 * too. A message is passed on once per state (id, status and body): the same row seen through
 * both paths is published once.
 */
@Component
public class ChatEvents {

    private static final Logger log = LoggerFactory.getLogger(ChatEvents.class);

    /** How many of a chat's newest messages a {@code chat_message} notification looks at. */
    static final int NOTIFIED_MESSAGES = 5;
    /** How many message states are remembered to publish each once. */
    private static final int SEEN = 2_000;

    public sealed interface ChatEvent permits ListChanged, Message, Chunk, Action, Audit {}

    /** A chat appeared, changed (title, status, last message) or went. */
    public record ListChanged(UUID chatId) implements ChatEvent {}

    /** A message was added or finished. */
    public record Message(ChatMessage m) implements ChatEvent {}

    /** A piece of a reply as the model writes it. */
    public record Chunk(UUID chatId, UUID messageId, String text) implements ChatEvent {}

    /** A pending action was proposed, confirmed or declined. */
    public record Action(ChatAction a) implements ChatEvent {}

    /** An audit log entry was written or undone. */
    public record Audit(AuditEntry e) implements ChatEvent {}

    private final ChatRepository chats;
    private final List<Consumer<ChatEvent>> subscribers = new CopyOnWriteArrayList<>();
    private final Map<UUID, Integer> seen = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Integer> eldest) {
            return size() > SEEN;
        }
    };

    public ChatEvents(ChatRepository chats) {
        this.chats = chats;
    }

    /** Subscribes; close the result to stop. {@code subscriber} must not block. */
    public AutoCloseable subscribe(Consumer<ChatEvent> subscriber) {
        subscribers.add(subscriber);
        return () -> subscribers.remove(subscriber);
    }

    public void publish(ChatEvent event) {
        if (event instanceof Message(ChatMessage m) && !firstSight(m)) return;
        for (Consumer<ChatEvent> s : subscribers) {
            try {
                s.accept(event);
            } catch (RuntimeException e) {
                log.warn("a chat subscriber failed: {}", e.toString());
            }
        }
    }

    @EventListener
    void onNotification(PgNotificationEvent n) {
        if (!"chat_changed".equals(n.channel()) && !"chat_message".equals(n.channel())) return;
        UUID chatId;
        try {
            chatId = UUID.fromString(n.payload());
        } catch (IllegalArgumentException | NullPointerException e) {
            return;
        }
        if ("chat_changed".equals(n.channel())) {
            publish(new ListChanged(chatId));
            return;
        }
        if (subscribers.isEmpty()) return;
        try {
            chats.latestMessages(chatId, NOTIFIED_MESSAGES).forEach(m -> publish(new Message(m)));
        } catch (RuntimeException e) {
            log.warn("chat {}: could not read its new messages: {}", chatId, e.toString());
        }
    }

    private boolean firstSight(ChatMessage m) {
        int state = Objects.hash(m.status(), m.body());
        synchronized (seen) {
            Integer before = seen.put(m.id(), state);
            return before == null || before != state;
        }
    }
}
