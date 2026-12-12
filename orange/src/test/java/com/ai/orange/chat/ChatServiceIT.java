package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_MESSAGES;
import static com.ai.orange.db.jooq.Tables.PROJECTS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SPACE_ITEMS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.api.SpaceViews;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.McpTestClient;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.mcp.SteeringMcpConfig;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.SchedulerPause;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A user message starts a {@code chat} run (steering-chats spec §6.3) with the fake claude: its
 * partial text streams to subscribers, its last text lands as the {@code assistant} message, and a
 * failure ends the reply with an {@code orange} message saying why.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ChatServiceIT {

    static final Path RUN_ROOT = tempDir();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
    }

    @LocalServerPort int port;
    @Autowired ChatService service;
    @Autowired ChatRepository chats;
    @Autowired ChatEvents events;
    @Autowired RunRepository runs;
    @Autowired SchedulerPause pause;
    @Autowired ProjectService projects;
    @Autowired SpaceRepository space;
    @Autowired DSLContext dsl;

    final String tag = "chat-service-" + UUID.randomUUID();
    final List<ChatEvents.ChatEvent> seen = new CopyOnWriteArrayList<>();
    final List<UUID> created = new CopyOnWriteArrayList<>();
    AutoCloseable subscription;

    @BeforeEach
    void subscribe() {
        subscription = events.subscribe(seen::add);
    }

    @AfterEach
    void clean() throws Exception {
        subscription.close();
        pause.resume();
        for (UUID id : created) waitFor(() -> !service.replying(id), Duration.ofSeconds(30));
        dsl.deleteFrom(CHATS).where(CHATS.ID.in(created)).execute();
        dsl.deleteFrom(PROJECTS).where(PROJECTS.NAME.eq(tag)).execute();
    }

    @Test
    void replyStreamsAndLands() {
        Chat chat = start("status? " + tag);

        ChatMessage reply = awaitReply(chat.id(), 1);

        assertThat(reply.status()).isEqualTo(ChatMessage.COMPLETE);
        assertThat(reply.body()).isEqualTo("ok: status? " + tag);
        assertThat(chunks(chat.id())).hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(c -> assertThat(c.messageId()).isEqualTo(reply.id()));
        assertThat(String.join("", chunks(chat.id()).stream().map(ChatEvents.Chunk::text).toList()))
                .isEqualTo("ok: status? " + tag);
        assertThat(reply.runId()).isNotNull();
        Run run = runs.findById(reply.runId()).orElseThrow();
        assertThat(run.kind()).isEqualTo(RunKind.CHAT);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        UUID asked = chats.messages(chat.id()).getFirst().id();
        assertThat(turnOf(run)).as("the user's messages it answers, for TypedCommands").containsExactly(asked.toString());
        assertThat(seen).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(ChatEvents.Message.class,
                m -> assertThat(m.m().id()).isEqualTo(reply.id())));
        assertThat(chat.title()).isEqualTo(("status? " + tag).substring(0, Math.min(60, ("status? " + tag).length())));
    }

    @Test
    void secretSplitAcrossChunksNeverStreams() {
        assertSecretNeverStreams("split");
    }

    @Test
    void secretAtChunkBoundary() {
        assertSecretNeverStreams("boundary");
    }

    @Test
    void secretLongerThanAChunk() {
        assertSecretNeverStreams("long");
    }

    /** The plan token streams in pieces; no chunk holds even its start, and the whole reads "see *** done". */
    private void assertSecretNeverStreams(String how) {
        Chat chat = start(tag + " [[fake:chat-secret:" + how + "]]");

        ChatMessage reply = awaitReply(chat.id(), 1);

        assertThat(reply.body()).isEqualTo("see *** done");
        assertThat(chunks(chat.id())).isNotEmpty().allSatisfy(c -> assertThat(c.text()).doesNotContain("tes"));
        assertThat(String.join("", chunks(chat.id()).stream().map(ChatEvents.Chunk::text).toList()))
                .isEqualTo("see *** done");
    }

    private static List<String> turnOf(Run run) {
        try {
            List<String> ids = new java.util.ArrayList<>();
            com.ai.orange.json.Json.mapper().readTree(run.input().data()).path("turn").forEach(n -> ids.add(n.asText()));
            return ids;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void messagesDuringAReplyAreAnsweredNext() throws Exception {
        Chat chat = start(tag + " first [[fake:chat-slow]]");
        waitFor(() -> !chunks(chat.id()).isEmpty(), Duration.ofSeconds(30));

        service.post(chat.id(), "second");
        service.post(chat.id(), "third");

        ChatMessage last = awaitReply(chat.id(), 2);
        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(30));
        List<ChatMessage> replies = replies(chat.id());
        assertThat(replies).hasSize(2).allSatisfy(r -> assertThat(r.status()).isEqualTo(ChatMessage.COMPLETE));
        assertThat(last.body()).isEqualTo("ok: third");
        assertThat(replies.stream().map(ChatMessage::runId).distinct()).hasSize(2);
        String secondPrompt = runFile(last.runId(), "fake-prompt.txt");
        assertThat(secondPrompt).contains("second").contains("third");
    }

    @Test
    void pausedSchedulerStillReplies() {
        pause.pause("test", null);

        Chat chat = start("resume? " + tag);

        assertThat(awaitReply(chat.id(), 1).status()).isEqualTo(ChatMessage.COMPLETE);
    }

    @Test
    void planLimitBecomesAMessage() {
        Chat chat = start(tag + " [[fake:plan-limit]]");

        ChatMessage reply = awaitReply(chat.id(), 1);
        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(30));

        assertThat(reply.status()).isEqualTo(ChatMessage.FAILED);
        assertThat(chats.messages(chat.id())).last().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).contains("limit").contains("until");
        });
    }

    @Test
    void restartFailsTheStreamingReply() {
        Chat chat = create();
        chats.addMessage(chat.id(), ChatMessage.USER, "hello", null, ChatMessage.COMPLETE);
        ChatMessage draft = chats.addMessage(chat.id(), ChatMessage.ASSISTANT, "half a rep", null, ChatMessage.STREAMING);

        service.onStartup();

        List<ChatMessage> thread = chats.messages(chat.id());
        assertThat(thread).filteredOn(m -> m.id().equals(draft.id())).singleElement().satisfies(m -> {
            assertThat(m.status()).isEqualTo(ChatMessage.FAILED);
            assertThat(m.body()).isEqualTo("half a rep");
        });
        assertThat(thread).last().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).isEqualTo("orange restarted before the reply finished");
        });

        service.post(chat.id(), "again");

        ChatMessage reply = awaitReply(chat.id(), 2);
        assertThat(reply.status()).isEqualTo(ChatMessage.COMPLETE);
        assertThat(reply.body()).isEqualTo("ok: again");
    }

    @Test
    void startupLeavesALiveReplyAlone() {
        Chat chat = start(tag + " live [[fake:chat-slow]]");
        waitFor(() -> !chunks(chat.id()).isEmpty(), Duration.ofSeconds(30));

        service.onStartup();

        ChatMessage reply = awaitReply(chat.id(), 1);
        assertThat(reply.status()).isEqualTo(ChatMessage.COMPLETE);
        assertThat(chats.messages(chat.id())).noneMatch(m -> m.body().contains("orange restarted"));
    }

    @Test
    void aMessageItsRunDidNotSeeIsAnsweredNext() {
        Chat chat = start(tag + " first [[fake:chat-slow]]");
        waitFor(() -> !chunks(chat.id()).isEmpty(), Duration.ofSeconds(30));
        ChatMessage draft = replies(chat.id()).getFirst();
        // A post whose transaction began before the draft was written and committed after the prompt was read.
        ChatMessage late = chats.addMessage(chat.id(), ChatMessage.USER, "late", null, ChatMessage.COMPLETE);
        dsl.update(CHAT_MESSAGES).set(CHAT_MESSAGES.CREATED_AT, draft.createdAt().minusNanos(1_000))
                .where(CHAT_MESSAGES.ID.eq(late.id())).execute();

        ChatMessage second = awaitReply(chat.id(), 2);

        assertThat(second.status()).isEqualTo(ChatMessage.COMPLETE);
        assertThat(runFile(second.runId(), "fake-prompt.txt")).contains("late");
    }

    @Test
    void stopKeepsThePartialText() {
        Chat chat = start(tag + " long [[fake:chat-slow]]");
        waitFor(() -> !chunks(chat.id()).isEmpty(), Duration.ofSeconds(30));

        assertThat(service.stop(chat.id())).isTrue();

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(30));
        ChatMessage reply = replies(chat.id()).getFirst();
        assertThat(reply.status()).isEqualTo(ChatMessage.FAILED);
        // What streamed is the partial text minus the end held back for a secret that might be split.
        assertThat(reply.body()).isNotBlank().startsWith(chunks(chat.id()).getFirst().text());
        assertThat(runs.findById(reply.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(service.stop(chat.id())).as("nothing runs any more").isFalse();
    }

    @Test
    void actsThroughSteering() {
        Project project = projects.create(tag, null);
        String args = "{\"project\":\"" + tag + "\",\"kind\":\"note\",\"text\":\"csv export waits for billing\"}";

        Chat chat = start("note it [[fake:chat-act:orange_add " + args + "]]");

        ChatMessage reply = awaitReply(chat.id(), 1);
        assertThat(reply.status()).isEqualTo(ChatMessage.COMPLETE);
        List<SpaceItem> notes = space.find(project.id(), List.of(SpaceItem.ACTIVE, SpaceItem.PROPOSED)).stream()
                .filter(i -> SpaceItem.NOTE.equals(i.kind())).toList();
        assertThat(notes).singleElement().satisfies(n -> {
            assertThat(n.body().data()).contains("csv export waits for billing");
            assertThat(n.status()).isEqualTo(SpaceItem.ACTIVE);
            assertThat(SpaceViews.of(n).get("author")).isEqualTo("user:chat:" + chat.id());
        });
        assertThat(reply.body()).startsWith("Let me note that.\n\nok: note it")
                .contains("csv export waits for billing");
        assertThat(chats.messages(chat.id())).anySatisfy(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).contains("orange_add");
        });
        dsl.deleteFrom(SPACE_ITEMS).where(SPACE_ITEMS.PROJECT_ID.eq(project.id())).execute();
    }

    @Test
    void chatTitleOnce() throws Exception {
        Chat chat = create();
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{\"chat_id\":\"" + chat.id() + "\"}"));
        runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                new BigDecimal("4"), null, RunTokens.hash(token), null);
        McpTestClient fromChat = new McpTestClient(url(), token);
        fromChat.initialize();

        JsonNode tooLong = fromChat.callTool("chat_title", title("x".repeat(61)));
        JsonNode bidi = fromChat.callTool("chat_title", title("csv \u202Etropxe"));
        JsonNode zeroWidth = fromChat.callTool("chat_title", title("csv\u200Bexport"));
        assertThat(McpTestClient.failed(bidi)).as(bidi.toString()).isTrue();
        assertThat(McpTestClient.failed(zeroWidth)).as(zeroWidth.toString()).isTrue();
        JsonNode first = fromChat.callTool("chat_title", title(tag + " csv"));
        JsonNode second = fromChat.callTool("chat_title", title(tag + " other"));

        assertThat(McpTestClient.failed(tooLong)).as(tooLong.toString()).isTrue();
        assertThat(McpTestClient.failed(first)).as(first.toString()).isFalse();
        assertThat(McpTestClient.failed(second)).as(second.toString()).isTrue();
        assertThat(McpTestClient.text(second)).contains("once");
        assertThat(chats.find(chat.id()).orElseThrow().title()).isEqualTo(tag + " csv");

        McpTestClient terminal = new McpTestClient(url(), null);
        terminal.initialize();
        JsonNode fromTerminal = terminal.callTool("chat_title", title(tag + " terminal"));
        assertThat(McpTestClient.failed(fromTerminal)).as(fromTerminal.toString()).isTrue();
        dsl.deleteFrom(RUNS).where(RUNS.ID.eq(run.id())).execute();
    }

    // ───────────────────────────── helpers ─────────────────────────────

    private Chat start(String first) {
        Chat chat = service.start(first);
        created.add(chat.id());
        return chat;
    }

    private Chat create() {
        Chat chat = chats.create(tag, Chat.USER, null, null, null);
        created.add(chat.id());
        return chat;
    }

    private ObjectNode title(String title) {
        return Json.mapper().createObjectNode().put("title", title);
    }

    private List<ChatEvents.Chunk> chunks(UUID chatId) {
        return seen.stream().filter(e -> e instanceof ChatEvents.Chunk c && c.chatId().equals(chatId))
                .map(ChatEvents.Chunk.class::cast).toList();
    }

    private List<ChatMessage> replies(UUID chatId) {
        return chats.messages(chatId).stream().filter(m -> ChatMessage.ASSISTANT.equals(m.author())).toList();
    }

    /** The {@code n}th assistant message once it is no longer streaming. */
    private ChatMessage awaitReply(UUID chatId, int n) {
        waitFor(() -> {
            List<ChatMessage> r = replies(chatId);
            return r.size() >= n && !ChatMessage.STREAMING.equals(r.get(n - 1).status());
        }, Duration.ofSeconds(60));
        return replies(chatId).get(n - 1);
    }

    private static void waitFor(BooleanSupplier condition, Duration max) {
        long deadline = System.nanoTime() + max.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out after " + max);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static String runFile(UUID runId, String name) {
        try {
            return Files.readString(RUN_ROOT.resolve(runId.toString()).resolve("claude-config").resolve(name));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private String url() {
        return "http://127.0.0.1:" + port + SteeringMcpConfig.PATH;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("chat-service-it-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
