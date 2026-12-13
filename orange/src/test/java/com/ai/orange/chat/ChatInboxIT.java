package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.BRIEFS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.PROJECTS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.brief.Brief;
import com.ai.orange.brief.BriefFixtures;
import com.ai.orange.brief.BriefLinks;
import com.ai.orange.brief.BriefRepository;
import com.ai.orange.brief.BriefText;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.json.Json;
import com.ai.orange.notify.AttentionNotifier;
import com.ai.orange.notify.NotifyProperties;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskService;
import com.ai.orange.task.TaskStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * orange's own inbox as chats (steering-chats spec §6.2, §8.5): an attention item about orange's work
 * opens a chat with its text, a session's item opens none, resolving it anywhere moves the chat out
 * of "needs you", and each scheduled brief opens a chat. Pushes link to the chat.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"orange.brief.public-url=https://orange.example/",
                "orange.notify.ntfy.attention-topic=inbox-topic"})
@Import(TestcontainersConfiguration.class)
class ChatInboxIT {

    static final Path RUN_ROOT = tempDir();
    static final List<JsonNode> PUBLISHED = new CopyOnWriteArrayList<>();
    static final HttpServer NTFY = startNtfy();
    static final ZonedDateTime NOON = ZonedDateTime.now(ZoneId.systemDefault()).withHour(12).withMinute(0);

    static HttpServer startNtfy() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                PUBLISHED.add(Json.mapper().readTree(exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
        r.add("orange.notify.ntfy.url", () -> "http://127.0.0.1:" + NTFY.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        NTFY.stop(0);
    }

    @LocalServerPort int port;
    @Autowired ChatInbox inbox;
    @Autowired ChatService service;
    @Autowired ChatRepository chats;
    @Autowired AttentionService attention;
    @Autowired AttentionRepository items;
    @Autowired AttentionNotifier notifier;
    @Autowired BriefRepository briefs;
    @Autowired BriefLinks links;
    @Autowired NotifyProperties notify;
    @Autowired DSLContext dsl;
    @Autowired PlatformTransactionManager txManager;
    @Autowired TaskService taskService;
    @Autowired TaskRepository tasks;
    @Autowired ProjectService projectService;
    @Autowired ChatActions actions;

    final String tag = "chat-inbox-" + UUID.randomUUID();
    final List<UUID> briefIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void clean() {
        List<UUID> mine = dsl.select(ATTENTION_ITEMS.ID).from(ATTENTION_ITEMS)
                .where(ATTENTION_ITEMS.DEDUPE_KEY.startsWith(tag)).fetch(ATTENTION_ITEMS.ID);
        List<UUID> chatIds = dsl.select(CHATS.ID).from(CHATS)
                .where(CHATS.ATTENTION_ID.in(mine).or(CHATS.BRIEF_ID.in(briefIds))
                        .or(CHATS.PROJECT_ID.in(dsl.select(PROJECTS.ID).from(PROJECTS)
                                .where(PROJECTS.NAME.startsWith(tag)))))
                .fetch(CHATS.ID);
        for (UUID id : chatIds) waitFor(() -> !service.replying(id), Duration.ofSeconds(30));
        dsl.deleteFrom(CHATS).where(CHATS.ID.in(chatIds)).execute();
        dsl.deleteFrom(BRIEFS).where(BRIEFS.ID.in(briefIds)).execute();
        dsl.deleteFrom(PROJECTS).where(PROJECTS.NAME.startsWith(tag)).execute();
        PUBLISHED.clear();
    }

    AttentionItem raise(String kind, String urgency, String title) {
        return attention.raise(kind, tag + ":" + UUID.randomUUID(), urgency, null, null, title, "body of " + title,
                "approve");
    }

    @Test
    void planApprovalOpensAChat() {
        AttentionItem item = raise(AttentionItem.PLAN_APPROVAL, AttentionItem.URGENT, "Plan for " + tag);

        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        assertThat(chat.origin()).isEqualTo(Chat.ORANGE);
        assertThat(chat.title()).isEqualTo(ChatService.title("Plan for " + tag));
        assertThat(chats.messages(chat.id())).singleElement().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.status()).isEqualTo(ChatMessage.COMPLETE);
            assertThat(m.runId()).isNull();
            assertThat(m.body()).contains("Plan for " + tag).contains("body of Plan for " + tag).contains("approve");
        });
        assertThat(row(chat.id())).satisfies(r -> {
            assertThat(r.needsYou()).isTrue();
            assertThat(r.itemUrgency()).isEqualTo(AttentionItem.URGENT);
        });
        assertThat(service.replying(chat.id())).as("orange's own message starts no run").isFalse();
    }

    @Test
    void everyKindAboutOrangesWorkOpensOne() {
        for (String kind : List.of(AttentionItem.PLAN_APPROVAL, AttentionItem.PLAN_FAILED,
                AttentionItem.TASK_NEEDS_HUMAN, "evidence_missing", AttentionItem.PROJECT_PROPOSED,
                "repo_not_on_github", AttentionItem.BRIEF_URGENT)) {
            AttentionItem item = raise(kind, AttentionItem.NORMAL, kind + " " + tag);
            assertThat(chats.findByAttention(item.id())).as(kind).isPresent();
        }
    }

    @Test
    void sessionItemsOpenNone() {
        for (String kind : List.of(AttentionItem.SESSION_QUESTION, AttentionItem.SESSION_WAITING,
                AttentionItem.SESSION_IDLE, AttentionItem.SESSION_LOOP, "session_integration", "test")) {
            AttentionItem item = raise(kind, AttentionItem.URGENT, kind + " " + tag);
            assertThat(chats.findByAttention(item.id())).as(kind).isEmpty();
        }
    }

    @Test
    void sameItemTwiceOneChat() {
        String key = tag + ":twice";
        AttentionItem first = attention.raise(AttentionItem.PLAN_FAILED, key, AttentionItem.NORMAL, null, null,
                "twice", "body");
        AttentionItem second = attention.raise(AttentionItem.PLAN_FAILED, key, AttentionItem.NORMAL, null, null,
                "twice", "body");
        inbox.opened(first);

        assertThat(second.id()).isEqualTo(first.id());
        Chat chat = chats.findByAttention(first.id()).orElseThrow();
        assertThat(chats.messages(chat.id())).hasSize(1);
        assertThat(dsl.fetchCount(CHATS, CHATS.ATTENTION_ID.eq(first.id()))).isEqualTo(1);
    }

    @Test
    void resolvedFromChatMovesToRecent() {
        AttentionItem item = raise(AttentionItem.PLAN_APPROVAL, AttentionItem.URGENT, "Drop me " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        service.post(chat.id(), "drop it [[fake:chat-act:orange_resolve {\"id\":\"" + item.id()
                + "\",\"answer\":\"drop\"}]]");

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(60));
        AttentionItem resolved = items.findById(item.id()).orElseThrow();
        assertThat(resolved.status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(resolved.resolvedBy()).isEqualTo("user:chat:" + chat.id());
        assertThat(row(chat.id()).needsYou()).isFalse();
        assertThat(chats.messages(chat.id())).noneMatch(m -> m.body().startsWith("resolved "));
    }

    @Test
    void resolvedElsewhereDuringAReply() throws Exception {
        AttentionItem item = raise(AttentionItem.PLAN_APPROVAL, AttentionItem.URGENT, "Elsewhere " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();
        service.post(chat.id(), "think about it [[fake:chat-slow]]");
        waitFor(() -> chats.messages(chat.id()).stream().anyMatch(m -> ChatMessage.ASSISTANT.equals(m.author())
                && !m.body().isEmpty()), Duration.ofSeconds(30));

        HttpResponse<String> res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/attention/" + item.id() + "/resolve"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"answer\":\"drop\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(60));
        List<ChatMessage> thread = chats.messages(chat.id());
        assertThat(thread).filteredOn(m -> ChatMessage.ORANGE.equals(m.author()))
                .anySatisfy(m -> assertThat(m.body()).isEqualTo("resolved from the terminal or REST: drop"));
        assertThat(thread).filteredOn(m -> ChatMessage.ASSISTANT.equals(m.author())).singleElement()
                .satisfies(m -> assertThat(m.status()).isEqualTo(ChatMessage.COMPLETE));
        assertThat(row(chat.id()).needsYou()).isFalse();
    }

    @Test
    void aStuckTaskAnsweredFromItsChat() throws Exception {
        Task task = taskService.createGraph(List.of(new TaskDef(tag + "-task", "Stuck in " + tag, "desc",
                "implementer", null, null)), List.of()).getFirst();
        tasks.transitionStatus(task.id(), TaskStatus.READY, TaskStatus.RUNNING);
        tasks.transitionStatus(task.id(), TaskStatus.RUNNING, TaskStatus.NEEDS_HUMAN);
        AttentionItem item = attention.raise(AttentionItem.TASK_NEEDS_HUMAN, tag + ":task", AttentionItem.URGENT,
                null, null, task.id(), "Stuck in " + tag + " needs you", "which database?", null);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        service.post(chat.id(), "use postgres [[fake:chat-act:orange_resolve {\"id\":\"" + item.id()
                + "\",\"answer\":\"use postgres\"}]]");

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(60));
        AttentionItem resolved = items.findById(item.id()).orElseThrow();
        assertThat(resolved.status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(resolved.resolvedBy()).isEqualTo("user:chat:" + chat.id());
        assertThat(resolved.resolution()).isEqualTo("use postgres");
        assertThat(chats.messages(chat.id())).noneMatch(m -> m.body().startsWith("resolved "));
        assertThat(row(chat.id()).needsYou()).isFalse();
        Task reopened = tasks.findById(task.id()).orElseThrow();
        assertThat(reopened.status()).isEqualTo(TaskStatus.READY);
        JsonNode reopen = Json.mapper().readTree(reopened.metadata().data()).path("reopen_reason");
        assertThat(reopen.path("reason").asText()).isEqualTo("use postgres");
        assertThat(reopen.path("reopened_by").asText()).isEqualTo("user:chat:" + chat.id());
    }

    /** Taps Confirm on the chat's one pending action. */
    private void confirmPending(Chat chat) {
        var pending = dsl.selectFrom(com.ai.orange.db.jooq.Tables.CHAT_ACTIONS)
                .where(com.ai.orange.db.jooq.Tables.CHAT_ACTIONS.CHAT_ID.eq(chat.id())).fetch();
        assertThat(pending).hasSize(1);
        assertThat(actions.confirm(pending.getFirst().getId()).done()).isTrue();
    }

    @Test
    void aProposedProjectConfirmedFromItsChat() {
        Project project = projectService.resolve("local", "/tmp/" + tag + "-confirm", null, null);
        // A repo without a GitHub remote is proposed silently; this is the item an older orange filed.
        attention.raise(AttentionItem.PROJECT_PROPOSED, "project:" + project.id() + ":proposed",
                AttentionItem.NORMAL, project.id(), null, "Proposed " + tag, "");
        AttentionItem item = items.findByKey("project:" + project.id() + ":proposed").orElseThrow();
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        service.post(chat.id(), "confirm [[fake:chat-act:orange_resolve {\"id\":\"" + item.id()
                + "\",\"answer\":\"confirm\"}]]");

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(60));
        // Activating a project is on the critical list: a Confirm card first, then the user's tap.
        assertThat(projectService.find(project.id().toString()).orElseThrow().status()).isEqualTo(Project.PROPOSED);
        confirmPending(chat);
        assertThat(projectService.find(project.id().toString()).orElseThrow().status()).isEqualTo(Project.ACTIVE);
        AttentionItem resolved = items.findById(item.id()).orElseThrow();
        assertThat(resolved.resolvedBy()).isEqualTo("user:chat:" + chat.id());
        assertThat(resolved.resolution()).isEqualTo("confirm");
        assertThat(chats.messages(chat.id())).noneMatch(m -> m.body().startsWith("resolved "));
    }

    @Test
    void aProposedProjectActivatedFromItsChat() {
        Project project = projectService.resolve("local", "/tmp/" + tag + "-update", null, null);
        // A repo without a GitHub remote is proposed silently; this is the item an older orange filed.
        attention.raise(AttentionItem.PROJECT_PROPOSED, "project:" + project.id() + ":proposed",
                AttentionItem.NORMAL, project.id(), null, "Proposed " + tag, "");
        AttentionItem item = items.findByKey("project:" + project.id() + ":proposed").orElseThrow();
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        service.post(chat.id(), "track it [[fake:chat-act:orange_project_update {\"project\":\"" + project.id()
                + "\",\"status\":\"active\"}]]");

        waitFor(() -> !service.replying(chat.id()), Duration.ofSeconds(60));
        // Activating a project is on the critical list: a Confirm card first, then the user's tap.
        assertThat(projectService.find(project.id().toString()).orElseThrow().status()).isEqualTo(Project.PROPOSED);
        confirmPending(chat);
        assertThat(projectService.find(project.id().toString()).orElseThrow().status()).isEqualTo(Project.ACTIVE);
        AttentionItem resolved = items.findById(item.id()).orElseThrow();
        assertThat(resolved.resolvedBy()).isEqualTo("user:chat:" + chat.id());
        assertThat(resolved.resolution()).isEqualTo("active");
        assertThat(chats.messages(chat.id())).noneMatch(m -> m.body().startsWith("resolved "));
    }

    @Test
    void resolvedByOrangeSaysSo() {
        AttentionItem item = raise(AttentionItem.PROJECT_PROPOSED, AttentionItem.NORMAL, "Proposed " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        attention.resolveByKey(item.dedupeKey(), "system", "archived");

        assertThat(chats.messages(chat.id())).last()
                .satisfies(m -> assertThat(m.body()).isEqualTo("resolved by orange: archived"));
        assertThat(row(chat.id()).needsYou()).isFalse();
    }

    @Test
    void orangesDecisionPostsWhy() {
        AttentionItem item = raise(AttentionItem.PLAN_APPROVAL, AttentionItem.URGENT, "Plan " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        attention.resolve(item.id(), "approve", "orange", "two small tasks with evidence in force");

        assertThat(chats.messages(chat.id())).last().satisfies(m -> assertThat(m.body())
                .isEqualTo("orange decided: approve. Why: two small tasks with evidence in force. To undo, cancel its tasks."));
    }

    @Test
    void raisedUrgencyPostsALine() {
        AttentionItem item = raise(AttentionItem.TASK_NEEDS_HUMAN, AttentionItem.NORMAL, "Stuck " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();
        dsl.update(ATTENTION_ITEMS).set(ATTENTION_ITEMS.URGENCY, AttentionItem.URGENT)
                .where(ATTENTION_ITEMS.ID.eq(item.id())).execute();

        inbox.raised(items.findById(item.id()).orElseThrow());

        assertThat(chats.messages(chat.id())).last().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).isEqualTo("now urgent: Stuck " + tag);
        });
    }

    @Test
    void aFailingChatNeverFailsTheItem() {
        String key = tag + ":kept";
        new TransactionTemplate(txManager).executeWithoutResult(st -> {
            AttentionItem item = attention.raise(AttentionItem.PLAN_FAILED, key, AttentionItem.NORMAL, null, null,
                    "kept", "body");
            dsl.deleteFrom(CHATS).where(CHATS.ATTENTION_ID.eq(item.id())).execute();
            // A chat for a project that does not exist: the insert fails inside the item's transaction.
            inbox.opened(new AttentionItem(item.id(), UUID.randomUUID(), null, null, item.kind(), key, item.urgency(),
                    item.title(), item.body(), null, item.status(), null, null, null, null, item.createdAt(), null));
            // The transaction is still usable.
            items.ack(item.id());
        });

        AttentionItem kept = items.findByKey(key).orElseThrow();
        assertThat(kept.status()).isEqualTo(AttentionItem.ACKED);
        assertThat(chats.findByAttention(kept.id())).isEmpty();
    }

    @Test
    void backfillCoversOpenItems() {
        AttentionItem open = items.insert(AttentionItem.PLAN_FAILED, tag + ":open", AttentionItem.NORMAL, null, null,
                null, "open before chats", "body", null).orElseThrow();
        AttentionItem done = items.insert(AttentionItem.PLAN_FAILED, tag + ":done", AttentionItem.NORMAL, null, null,
                null, "resolved before chats", "body", null).orElseThrow();
        items.resolve(done.id(), "user", "drop");
        AttentionItem session = items.insert(AttentionItem.SESSION_QUESTION, tag + ":session", AttentionItem.NORMAL,
                null, null, null, "a session asks", "body", null).orElseThrow();

        inbox.backfill();
        inbox.backfill();

        assertThat(chats.findByAttention(open.id())).isPresent();
        assertThat(dsl.fetchCount(CHATS, CHATS.ATTENTION_ID.eq(open.id()))).isEqualTo(1);
        assertThat(chats.findByAttention(done.id())).isEmpty();
        assertThat(chats.findByAttention(session.id())).isEmpty();
    }

    @Test
    void scheduledBriefOpensAChat() {
        Brief brief = brief(OffsetDateTime.parse("2102-03-04T09:00:00Z")
                .plusMinutes(ThreadLocalRandom.current().nextInt(500_000)));

        inbox.brief(brief);
        inbox.brief(brief);

        Chat chat = chats.findByBrief(brief.id()).orElseThrow();
        assertThat(chat.origin()).isEqualTo(Chat.ORANGE);
        assertThat(chat.title()).isEqualTo(ChatInbox.briefTitle(brief, notify.zoneId()));
        assertThat(chat.title()).startsWith("Brief · ");
        assertThat(chats.messages(chat.id())).singleElement().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).startsWith(BriefText.text(brief))
                    .contains("https://orange.example/brief/" + brief.id() + "?k=" + brief.pageKey());
        });
        assertThat(links.chat(chat.id())).isEqualTo("https://orange.example/app/c/" + chat.id());
    }

    @Test
    void askedBriefOpensNone() {
        Brief asked = brief(null);

        inbox.brief(asked);

        assertThat(chats.findByBrief(asked.id())).isEmpty();
    }

    @Test
    void anItemsPushLinksToItsChat() {
        items.find(null, 200).forEach(i -> items.resolve(i.id(), "test", null));
        items.markPushed(items.find(null, 200).stream().map(AttentionItem::id).toList(),
                NOON.minusDays(1).toOffsetDateTime());
        AttentionItem item = raise(AttentionItem.TASK_NEEDS_HUMAN, AttentionItem.URGENT, "Push " + tag);
        Chat chat = chats.findByAttention(item.id()).orElseThrow();

        assertThat(notifier.flush(NOON)).isEqualTo(1);

        assertThat(PUBLISHED).singleElement().satisfies(m -> {
            assertThat(m.path("topic").asText()).isEqualTo("inbox-topic");
            assertThat(m.path("click").asText()).isEqualTo(links.chat(chat.id()))
                    .isEqualTo("https://orange.example/app/c/" + chat.id());
        });
    }

    // ───────────────────────────── helpers ─────────────────────────────

    private Brief brief(OffsetDateTime slot) {
        OffsetDateTime at = slot == null ? OffsetDateTime.now() : slot.plusMinutes(5);
        Brief b = briefs.insert(slot, at,
                BriefFixtures.snapshot(BriefFixtures.project("inbox-project")).build().toJsonb(), null,
                "no model lines (test): facts only", null, slot != null, "key-" + UUID.randomUUID()).orElseThrow();
        briefIds.add(b.id());
        return b;
    }

    private ChatRepository.ChatListRow row(UUID chatId) {
        return chats.list(false, 10_000).stream().filter(r -> r.chat().id().equals(chatId)).findFirst().orElseThrow();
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

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("chat-inbox-it");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
