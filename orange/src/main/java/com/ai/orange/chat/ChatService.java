package com.ai.orange.chat;

import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.billing.PlanLimit;
import com.ai.orange.brief.BriefRepository;
import com.ai.orange.brief.BriefText;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.RunEvent;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.EventLines;
import com.ai.orange.notify.NotifyProperties;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunSecrets;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.status.StatusService;
import com.ai.orange.status.StatusText;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Chat replies (steering-chats spec §6.2–6.3). A user message starts a {@code chat} run unless the
 * chat has one running; that run answers every message that waits, and when it ends the next run
 * answers whatever came meanwhile. The run's partial text goes to {@link ChatEvents} as chunks, its
 * tool calls go into the thread as one quiet {@code orange} line each, and its last text becomes the
 * {@code assistant} message. A failed run ends the reply with an {@code orange} message saying why
 * in words; nothing is retried on its own.
 *
 * <p>Runs are started directly ({@link WorkerRunner#runDirect}): no queue, no slot, and not held
 * by the scheduler's pause, so the user can resume orange from a chat. One run per chat at a time:
 * the claim is this process's ({@link #replying}), which a restart starts empty, and
 * {@link #onStartup()} fails the replies a previous instance left streaming.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    public static final String ROLE = "chat";
    /** The first message, cut to this, is a new chat's title. */
    public static final int TITLE_MAX = 60;
    static final String RESTARTED = "orange restarted before the reply finished";
    private static final String TOOL_PREFIX = "mcp__orange__";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private final ChatRepository chats;
    private final ChatEvents events;
    private final WorkerRunner runner;
    private final RunRepository runs;
    private final RunsProperties runsProps;
    private final HarnessProperties harness;
    private final StatusService status;
    private final AttentionRepository attention;
    private final BriefRepository briefs;
    private final NotifyProperties notify;
    private final RunSecrets secrets;
    private final TransactionTemplate tx;

    /** Chats with a reply loop running here: the per-chat claim. */
    private final Map<UUID, Boolean> replying = new ConcurrentHashMap<>();
    /** The reply being written, per chat. */
    private final Map<UUID, Reply> current = new ConcurrentHashMap<>();

    /**
     * One reply as it is written: its draft message, every text the model finished (redacted by the
     * runner), the turn it is writing now (redacted here, as a whole, while the run's secrets are
     * known), and whether the user stopped it.
     */
    private static final class Reply {
        final UUID chatId;
        final UUID messageId;
        private final List<String> texts = new ArrayList<>();
        private final StringBuilder turn = new StringBuilder();
        private String turnSafe = "";
        /** How much of {@code turnSafe} has been streamed. */
        private int emitted;
        volatile UUID runId;
        volatile boolean stopped;
        volatile boolean killed;

        Reply(UUID chatId, UUID messageId) {
            this.chatId = chatId;
            this.messageId = messageId;
        }

        /**
         * Adds a piece and returns what may be streamed now. Redacting the whole turn catches a secret split
         * across deltas once all of it is there, but the start of one can stream before the rest arrives; so
         * the last (longest secret - 1) characters wait for the next delta or the end of the turn. Until the
         * run is known nothing streams.
         */
        synchronized String delta(String piece, RunSecrets secrets) {
            turn.append(piece);
            if (runId == null) {
                turnSafe = "";
                return "";
            }
            turnSafe = secrets.redact(runId, turn.toString());
            int upTo = Math.max(emitted, turnSafe.length() - Math.max(0, secrets.maxLength(runId) - 1));
            String out = turnSafe.substring(emitted, upTo);
            emitted = upTo;
            return out;
        }

        /** What the turn still held back: the end of the turn lets it go. */
        synchronized String rest() {
            String out = emitted < turnSafe.length() ? turnSafe.substring(emitted) : "";
            emitted = turnSafe.length();
            return out;
        }

        synchronized void finished(String text) {
            if (text != null && !text.isBlank()) texts.add(text.strip());
            turn.setLength(0);
            turnSafe = "";
            emitted = 0;
        }

        /** Every finished text, blank lines between. */
        synchronized String texts() {
            return String.join("\n\n", texts);
        }

        /** The finished texts and what was written of the turn that did not finish. */
        synchronized String partial() {
            List<String> all = new ArrayList<>(texts);
            if (!turnSafe.isBlank()) all.add(turnSafe.strip());
            return String.join("\n\n", all);
        }
    }

    /** What one reply's prompt held: its draft and the user's messages it saw. */
    private record Seen(UUID draftId, Set<UUID> userMessages) {}

    public ChatService(ChatRepository chats, ChatEvents events, WorkerRunner runner, RunRepository runs,
                       RunsProperties runsProps, HarnessProperties harness, StatusService status,
                       AttentionRepository attention, BriefRepository briefs, NotifyProperties notify,
                       RunSecrets secrets, PlatformTransactionManager txManager) {
        this.chats = chats;
        this.events = events;
        this.runner = runner;
        this.runs = runs;
        this.runsProps = runsProps;
        this.harness = harness;
        this.status = status;
        this.attention = attention;
        this.briefs = briefs;
        this.notify = notify;
        this.secrets = secrets;
        this.tx = new TransactionTemplate(txManager);
    }

    /** A new chat with the user's first message, titled by it; its reply starts at once. */
    public Chat start(String firstMessage) {
        String text = message(firstMessage);
        record Started(Chat chat, ChatMessage first) {}
        Started s = tx.execute(st -> {
            Chat chat = chats.create(title(text), Chat.USER, null, null, null);
            return new Started(chat, chats.addMessage(chat.id(), ChatMessage.USER, text, null, ChatMessage.COMPLETE));
        });
        events.publish(new ChatEvents.ListChanged(s.chat().id()));
        events.publish(new ChatEvents.Message(s.first()));
        startReply(s.chat().id());
        return s.chat();
    }

    /** Adds the user's message to a chat and starts a reply unless one is running, which then answers it next. */
    public ChatMessage post(UUID chatId, String text) {
        String body = message(text);
        if (chats.find(chatId).isEmpty()) throw new IllegalArgumentException("no such chat: " + chatId);
        ChatMessage m = chats.addMessage(chatId, ChatMessage.USER, body, null, ChatMessage.COMPLETE);
        events.publish(new ChatEvents.Message(m));
        startReply(chatId);
        return m;
    }

    /**
     * Stops the chat's running reply: its run is killed, and the text written so far stays, marked
     * {@code failed}. False when no reply is running here.
     */
    public boolean stop(UUID chatId) {
        Reply r = current.get(chatId);
        if (r == null) return false;
        r.stopped = true;
        kill(r);
        log.info("chat {}: reply stopped by the user", chatId);
        return true;
    }

    /** Whether a reply loop runs for the chat here. */
    public boolean replying(UUID chatId) {
        return replying.containsKey(chatId);
    }

    /**
     * A reply a previous instance left streaming will not finish: it becomes {@code failed}, with an
     * {@code orange} line saying so. Chats this instance is replying in are left alone: their claim is
     * taken before their draft is written, and such a loop fails a leftover draft itself.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        for (ChatMessage m : chats.streaming()) {
            if (replying.containsKey(m.chatId())) continue;
            failLeftover(m);
        }
    }

    private void failLeftover(ChatMessage m) {
        try {
            ChatMessage line = tx.execute(st -> {
                chats.finishMessage(m.id(), m.body(), ChatMessage.FAILED);
                return chats.addMessage(m.chatId(), ChatMessage.ORANGE, RESTARTED, null, ChatMessage.COMPLETE);
            });
            events.publish(new ChatEvents.Message(new ChatMessage(m.id(), m.chatId(), m.author(), m.body(),
                    m.runId(), ChatMessage.FAILED, m.createdAt())));
            events.publish(new ChatEvents.Message(line));
            log.info("chat {}: a reply left streaming by an earlier start failed", m.chatId());
        } catch (RuntimeException e) {
            log.warn("chat {}: could not fail its streaming reply {}: {}", m.chatId(), m.id(), e.toString());
        }
    }

    // ─────────────────────────── the reply loop ───────────────────────────

    private void startReply(UUID chatId) {
        if (replying.putIfAbsent(chatId, Boolean.TRUE) != null) return;  // the running loop answers it next
        Thread.ofVirtual().name("chat-reply-" + chatId).start(() -> loop(chatId));
    }

    private void loop(UUID chatId) {
        Seen last = null;
        try {
            while (waits(chatId, last)) {
                last = reply(chatId);
                if (last == null) break;
            }
        } catch (RuntimeException e) {
            log.warn("chat {}: the reply loop failed: {}", chatId, e.toString());
        } finally {
            replying.remove(chatId);
        }
        // A message that came between the last look and the release found the claim taken.
        try {
            if (waits(chatId, last)) startReply(chatId);
        } catch (RuntimeException e) {
            log.warn("chat {}: could not look for unanswered messages: {}", chatId, e.toString());
        }
    }

    /**
     * Whether a user message waits for a reply: one after the last reply, or one that sorts before
     * the last run's draft but was not in its prompt (its transaction began before the draft was
     * written and committed after the prompt was read).
     */
    private boolean waits(UUID chatId, Seen last) {
        if (!chats.unanswered(chatId).isEmpty()) return true;
        if (last == null) return false;
        for (ChatMessage m : chats.messages(chatId)) {
            if (m.id().equals(last.draftId())) return false;
            if (ChatMessage.USER.equals(m.author()) && !last.userMessages().contains(m.id())) return true;
        }
        return false;
    }

    /** One run answering what waits; what its prompt saw, null when the chat is gone. */
    private Seen reply(UUID chatId) {
        Optional<Chat> chat = chats.find(chatId);
        if (chat.isEmpty()) return null;
        // This loop holds the chat's claim, so a draft still streaming here is an earlier start's.
        chats.messages(chatId).stream().filter(m -> ChatMessage.STREAMING.equals(m.status()))
                .forEach(this::failLeftover);
        // The draft first: the thread is what stands before it, and what comes after it waits for the next run.
        ChatMessage draft = chats.addMessage(chatId, ChatMessage.ASSISTANT, "", null, ChatMessage.STREAMING);
        events.publish(new ChatEvents.Message(draft));
        Reply r = new Reply(chatId, draft.id());
        current.put(chatId, r);
        RunResult result = null;
        Path cwd = null;
        Set<UUID> seen = new HashSet<>();
        try {
            List<ChatMessage> thread = chats.messages(chatId).stream().takeWhile(m -> !m.id().equals(draft.id()))
                    .filter(m -> !ChatMessage.STREAMING.equals(m.status())).toList();
            thread.stream().filter(m -> ChatMessage.USER.equals(m.author())).forEach(m -> seen.add(m.id()));
            String fence = "chat-thread-" + UUID.randomUUID();
            String prompt = ChatPrompt.build(context(), about(chat.get()), thread, fence, ChatPrompt.CAP);
            cwd = Files.createDirectories(harness.runRoot().resolve("chat").resolve(UUID.randomUUID().toString()));
            ObjectNode input = Json.mapper().createObjectNode().put("chat_id", chatId.toString());
            // The user's messages this run started with (after the last reply), for the record: TypedCommands
            // reads the turn again from the chat at call time (SteeringTools.turn), so later messages count.
            var turn = input.putArray("turn");
            int from = 0;
            for (int i = 0; i < thread.size(); i++) {
                if (ChatMessage.ASSISTANT.equals(thread.get(i).author())) from = i + 1;
            }
            thread.subList(from, thread.size()).stream().filter(m -> ChatMessage.USER.equals(m.author()))
                    .forEach(m -> turn.add(m.id().toString()));
            result = runner.runDirect(RunKind.CHAT, ROLE, cwd, prompt, runsProps.timeout(RunKind.CHAT),
                    JSONB.valueOf(input.toString()), e -> onEvent(r, e));
        } catch (IOException | RuntimeException e) {
            log.warn("chat {}: its reply could not run: {}", chatId, e.toString());
        } finally {
            current.remove(chatId);
            delete(cwd);
        }
        finish(r, result);
        return new Seen(draft.id(), seen);
    }

    private void onEvent(Reply r, RunEvent event) {
        if (r.runId == null && event instanceof RunEvent.Init) runningRun(r.chatId).ifPresent(run -> r.runId = run.id());
        if (r.stopped && !r.killed) kill(r);
        switch (event) {
            case RunEvent.TextDelta d -> {
                String out = r.delta(d.text(), secrets);
                if (!out.isEmpty()) events.publish(new ChatEvents.Chunk(r.chatId, r.messageId, out));
            }
            case RunEvent.AssistantText t -> {
                String rest = r.rest();
                if (!rest.isEmpty()) events.publish(new ChatEvents.Chunk(r.chatId, r.messageId, rest));
                r.finished(t.text());
            }
            case RunEvent.ToolUse u -> toolNote(r, u);
            default -> { }
        }
    }

    /** A tool call as one quiet line in the thread, worded like {@code orange_tail}'s. */
    private void toolNote(Reply r, RunEvent.ToolUse u) {
        String tool = u.name() == null ? "?" : u.name().startsWith(TOOL_PREFIX) ? u.name().substring(TOOL_PREFIX.length())
                : u.name();
        if ("chat_title".equals(tool)) return;
        ObjectNode payload = Json.mapper().createObjectNode().put("tool", tool);
        payload.set("input", u.input());
        String line = EventLines.text("tool_use", payload.toString());
        try {
            events.publish(new ChatEvents.Message(
                    chats.addMessage(r.chatId, ChatMessage.ORANGE, line, null, ChatMessage.COMPLETE)));
        } catch (RuntimeException e) {
            log.warn("chat {}: could not note a tool call: {}", r.chatId, e.toString());
        }
    }

    /** The reply's end: the run's last text, or what was written of it plus orange's word on why it stopped. */
    private void finish(Reply r, RunResult result) {
        String reason = result == null ? "start_failed" : result.reason();
        UUID runId = result == null ? null : result.runId();
        String body;
        String failure = null;
        if (reason == null) {
            body = firstNonBlank(r.texts(), result.lastAssistantText(), result.resultText());
        } else {
            body = r.partial();
            if (!"cancelled".equals(reason)) failure = failureText(reason, result);
        }
        String status = reason == null ? ChatMessage.COMPLETE : ChatMessage.FAILED;
        String note = failure;
        try {
            record Finished(Optional<ChatMessage> reply, ChatMessage note) {}
            Finished f = tx.execute(s -> new Finished(chats.finishMessage(r.messageId, body, status, runId),
                    note == null ? null : chats.addMessage(r.chatId, ChatMessage.ORANGE, note, null, ChatMessage.COMPLETE)));
            f.reply().ifPresent(m -> events.publish(new ChatEvents.Message(m)));
            if (f.note() != null) events.publish(new ChatEvents.Message(f.note()));
        } catch (RuntimeException e) {
            log.warn("chat {}: could not finish its reply: {}", r.chatId, e.toString());
        }
        log.info("chat {}: reply {} (run {})", r.chatId, reason == null ? "done" : reason, runId);
    }

    /** Why a reply failed, in words (spec §6.3). */
    String failureText(String reason, RunResult result) {
        return switch (reason) {
            case "plan_limit" -> {
                String text = result == null ? null : firstNonBlank(result.resultText(), result.lastAssistantText());
                ZonedDateTime now = ZonedDateTime.now(notify.zoneId());
                yield PlanLimit.resetsAt(text, now)
                        .map(t -> "the Max plan's limit is reached until " + t.withZoneSameInstant(notify.zoneId()).format(CLOCK))
                        .orElse("the Max plan's limit is reached");
            }
            case "subscription_token_missing", "auth_failed" -> "the token was refused";
            case "coordinator_restart" -> RESTARTED;
            default -> "the reply failed (" + reason + ")";
        };
    }

    private void kill(Reply r) {
        UUID runId = r.runId != null ? r.runId : runningRun(r.chatId).map(Run::id).orElse(null);
        if (runId != null && runner.cancelRun(runId)) r.killed = true;
    }

    /** The chat's running run, found by the chat id it was started with. */
    private Optional<Run> runningRun(UUID chatId) {
        String id = chatId.toString();
        return runs.findRunning().stream()
                .filter(run -> run.kind() == RunKind.CHAT && run.input() != null)
                .filter(run -> {
                    try {
                        return id.equals(Json.mapper().readTree(run.input().data()).path("chat_id").asText());
                    } catch (Exception e) {
                        return false;
                    }
                })
                .findFirst();
    }

    // ───────────────────────────── the prompt ─────────────────────────────

    private String context() {
        try {
            return StatusText.startContext(status.report());
        } catch (RuntimeException e) {
            log.warn("chat: could not read orange's status: {}", e.toString());
            return "(orange's status could not be read)";
        }
    }

    /** The attention item or brief the chat is about, in full. */
    private Optional<String> about(Chat chat) {
        try {
            if (chat.attentionId() != null) {
                return attention.findById(chat.attentionId()).map(i -> "Attention item " + i.id() + " (" + i.kind()
                        + ", " + i.urgency() + ", " + i.status() + "): " + i.title()
                        + (i.body() == null || i.body().isBlank() ? "" : "\n\n" + i.body())
                        + (i.proposedAnswer() == null || i.proposedAnswer().isBlank() ? ""
                        : "\n\nProposed answer: " + i.proposedAnswer()));
            }
            if (chat.briefId() != null) return briefs.findById(chat.briefId()).map(BriefText::text);
        } catch (RuntimeException e) {
            log.warn("chat {}: could not read what it is about: {}", chat.id(), e.toString());
        }
        return Optional.empty();
    }

    // ───────────────────────────── helpers ─────────────────────────────

    static String title(String firstMessage) {
        String flat = firstMessage.strip().replaceAll("\\s+", " ");
        return flat.length() <= TITLE_MAX ? flat : flat.substring(0, TITLE_MAX);
    }

    private static String message(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("a message needs text");
        return text.strip();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) if (c != null && !c.isBlank()) return c;
        return "";
    }

    private static void delete(Path dir) {
        if (dir == null) return;
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | RuntimeException e) {
            log.debug("could not delete {}: {}", dir, e.toString());
        }
    }
}
