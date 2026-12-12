package com.ai.orange.web;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.chat.Chat;
import com.ai.orange.chat.ChatAction;
import com.ai.orange.chat.ChatEvents;
import com.ai.orange.chat.ChatMessage;
import com.ai.orange.chat.ChatRepository;
import com.ai.orange.chat.ChatService;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The web app's JSON API and live stream (steering-chats spec §8), signed in with the cookie. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"orange.api.token=t0ken", "orange.web.stream-heartbeat=PT1S"})
@Import(TestcontainersConfiguration.class)
class AppApiIT {

    static final Path RUN_ROOT = tempDir();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
    }

    @LocalServerPort int port;
    @Autowired ChatRepository chats;
    @Autowired ChatService service;
    @Autowired DSLContext dsl;
    @Autowired ChatEvents events;
    @Autowired com.ai.orange.chat.SteeringAudit audit;
    @Autowired com.ai.orange.project.ProjectService projects;
    @Autowired @Qualifier("resourceHandlerMapping") HandlerMapping resources;

    final String tag = "app-api-" + UUID.randomUUID();
    final List<UUID> created = new CopyOnWriteArrayList<>();
    String cookie;

    @BeforeEach
    void signIn() throws Exception {
        cookie = WebAuthIT.cookie(WebAuthIT.login(port, "t0ken"));
    }

    @AfterEach
    void clean() {
        for (UUID id : created) waitFor(() -> !service.replying(id), Duration.ofSeconds(30));
        dsl.deleteFrom(com.ai.orange.db.jooq.Tables.STEERING_AUDIT)
                .where(com.ai.orange.db.jooq.Tables.STEERING_AUDIT.CHAT_ID.in(created)).execute();
        dsl.deleteFrom(CHATS).where(CHATS.ID.in(created)).execute();
        dsl.deleteFrom(com.ai.orange.db.jooq.Tables.SPACE_ITEMS).where(com.ai.orange.db.jooq.Tables.SPACE_ITEMS.PROJECT_ID
                .in(dsl.select(com.ai.orange.db.jooq.Tables.PROJECTS.ID).from(com.ai.orange.db.jooq.Tables.PROJECTS)
                        .where(com.ai.orange.db.jooq.Tables.PROJECTS.NAME.eq(tag)))).execute();
        dsl.deleteFrom(com.ai.orange.db.jooq.Tables.PROJECTS).where(com.ai.orange.db.jooq.Tables.PROJECTS.NAME.eq(tag))
                .execute();
        dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.DEDUPE_KEY.like(tag + "%")).execute();
    }

    HttpResponse<String> get(String path) throws Exception {
        return WebAuthIT.send(port, "GET", path, null, "Cookie", cookie);
    }

    HttpResponse<String> write(String method, String path, String body) throws Exception {
        return WebAuthIT.send(port, method, path, body, "Cookie", cookie, "X-Orange-Request", "1");
    }

    static JsonNode json(HttpResponse<String> res) throws IOException {
        return Json.mapper().readTree(res.body());
    }

    @Test
    void replyArrivesOnTheStream() throws Exception {
        List<String[]> events = new CopyOnWriteArrayList<>();
        HttpResponse<Stream<String>> stream = WebAuthIT.HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/app/api/stream"))
                        .header("Cookie", cookie).header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> {
            String[] event = {null};
            stream.body().forEach(line -> {
                if (line.startsWith("event:")) event[0] = line.substring(6).strip();
                else if (line.startsWith("data:") && event[0] != null) {
                    events.add(new String[] {event[0], line.substring(5).strip()});
                    event[0] = null;
                }
            });
        });
        try {
            HttpResponse<String> res = write("POST", "/app/api/chats", "{\"text\":\"hello " + tag + "\"}");
            assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
            JsonNode chat = json(res);
            UUID chatId = UUID.fromString(chat.get("id").asText());
            created.add(chatId);
            assertThat(chat.get("title").asText()).startsWith("hello app-api-");
            assertThat(chat.get("origin").asText()).isEqualTo("user");

            String expected = "ok: hello " + tag;
            waitFor(() -> events.stream().anyMatch(e -> e[0].equals("message") && data(e).path("chat_id").asText()
                    .equals(chatId.toString()) && data(e).path("author").asText().equals("assistant")
                    && data(e).path("status").asText().equals("complete")), Duration.ofSeconds(60));

            List<String[]> mine = events.stream().filter(e -> chatId.toString().equals(data(e).path("chat_id").asText()))
                    .toList();
            List<String> kinds = mine.stream().map(e -> e[0]).toList();
            int firstChunk = kinds.indexOf("chunk");
            int lastMessage = kinds.lastIndexOf("message");
            assertThat(firstChunk).isGreaterThanOrEqualTo(0).isLessThan(lastMessage);
            StringBuilder text = new StringBuilder();
            mine.stream().filter(e -> e[0].equals("chunk")).forEach(e -> {
                assertThat(data(e).path("message_id").asText()).isNotBlank();
                text.append(data(e).path("text").asText());
            });
            assertThat(text.toString()).isEqualTo(expected);
            assertThat(data(mine.get(lastMessage)).path("body").asText()).isEqualTo(expected);
            assertThat(events).anyMatch(e -> e[0].equals("list") && data(e).path("chat_id").asText()
                    .equals(chatId.toString()));
            assertThat(events).allMatch(e -> List.of("list", "message", "chunk", "action").contains(e[0]));

            // The chat as the app reads it.
            JsonNode detail = json(get("/app/api/chats/" + chatId));
            assertThat(detail.get("chat").get("id").asText()).isEqualTo(chatId.toString());
            List<String> bodies = new ArrayList<>();
            detail.get("messages").forEach(m -> bodies.add(m.get("body").asText()));
            assertThat(bodies).containsExactly("hello " + tag, expected);
            assertThat(detail.get("messages").get(1).has("created_at")).isTrue();
            assertThat(detail.get("actions").isArray()).isTrue();
        } finally {
            reader.cancel(true);
            stream.body().close();
        }
    }

    @Test
    void streamEndsAfterLogoutEvenWhileBusy() throws Exception {
        HttpResponse<Stream<String>> stream = WebAuthIT.HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/app/api/stream"))
                        .header("Cookie", cookie).GET().build(),
                HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        List<String> lines = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> stream.body().forEach(lines::add));
        // Events keep coming, faster than the heartbeat: the stream is never idle.
        Thread busy = Thread.ofVirtual().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                events.publish(new ChatEvents.ListChanged(UUID.randomUUID()));
                try {
                    TimeUnit.MILLISECONDS.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        try {
            waitFor(() -> lines.stream().filter(l -> l.equals("event:list")).count() >= 3, Duration.ofSeconds(10));
            assertThat(reader).isNotDone();

            assertThat(write("POST", "/app/api/logout", null).statusCode()).isEqualTo(204);

            reader.get(10, TimeUnit.SECONDS);  // the server ended the stream
        } finally {
            busy.interrupt();
            reader.cancel(true);
        }
    }

    @Test
    void indexFallbackIsNotCachedPerPath() throws Exception {
        ResourceHttpRequestHandler app = (ResourceHttpRequestHandler) ((SimpleUrlHandlerMapping) resources)
                .getUrlMap().get("/app/**");
        assertThat(app.getResourceResolvers()).noneMatch(r -> r instanceof CachingResourceResolver);

        for (int i = 0; i < 5; i++) {
            HttpResponse<String> page = WebAuthIT.send(port, "GET", "/app/c/" + UUID.randomUUID(), null);
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.body()).contains("orange-app-test-index");
        }
        // A missing file is a 404, not the page.
        for (String path : List.of("/app/icons/missing.png", "/app/manifest.webmanifest", "/app/assets/missing.js")) {
            assertThat(WebAuthIT.send(port, "GET", path, null).statusCode()).as(path).isEqualTo(404);
        }
    }

    @Test
    void unknownAppPathServesIndex() throws Exception {
        HttpResponse<String> page = WebAuthIT.send(port, "GET", "/app/c/xyz", null);

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");
        assertThat(page.body()).contains("orange-app-test-index");
        // An unknown API path is not the page.
        assertThat(get("/app/api/nothing-here").statusCode()).isEqualTo(404);
    }

    @Test
    void chatCarriesItsOpenItemKind() throws Exception {
        UUID item = dsl.insertInto(ATTENTION_ITEMS)
                .set(ATTENTION_ITEMS.KIND, "plan_approval").set(ATTENTION_ITEMS.DEDUPE_KEY, tag + UUID.randomUUID())
                .set(ATTENTION_ITEMS.URGENCY, "urgent").set(ATTENTION_ITEMS.TITLE, "t")
                .returning(ATTENTION_ITEMS.ID).fetchOne().getId();
        Chat chat = chats.create(tag, Chat.ORANGE, item, null, null);
        created.add(chat.id());
        Chat mine = chats.create(tag, Chat.USER, null, null, null);
        created.add(mine.id());

        assertThat(json(get("/app/api/chats/" + chat.id())).get("chat").get("item_kind").asText())
                .isEqualTo("plan_approval");
        assertThat(json(get("/app/api/chats/" + mine.id())).get("chat").get("item_kind").isNull()).isTrue();

        // A resolved item has no answers left to give: the chips go.
        dsl.update(ATTENTION_ITEMS).set(ATTENTION_ITEMS.STATUS, "resolved").where(ATTENTION_ITEMS.ID.eq(item)).execute();
        assertThat(json(get("/app/api/chats/" + chat.id())).get("chat").get("item_kind").isNull()).isTrue();
    }

    @Test
    void archiveHidesFromDefaultList() throws Exception {
        Chat chat = chats.create(tag, Chat.USER, null, null, null);
        created.add(chat.id());
        chats.addMessage(chat.id(), ChatMessage.USER, "first line\nsecond line", null, ChatMessage.COMPLETE);

        JsonNode row = find(json(get("/app/api/chats")), chat.id());
        assertThat(row).isNotNull();
        assertThat(row.get("title").asText()).isEqualTo(tag);
        assertThat(row.get("origin").asText()).isEqualTo("user");
        assertThat(row.get("needs_you").asBoolean()).isFalse();
        assertThat(row.get("urgency").isNull()).isTrue();
        assertThat(row.get("last_line").asText()).isEqualTo("first line");
        assertThat(row.get("last_message_at").asText()).isNotBlank();

        assertThat(write("POST", "/app/api/chats/" + chat.id() + "/archive", null).statusCode()).isEqualTo(204);

        assertThat(find(json(get("/app/api/chats")), chat.id())).isNull();
        assertThat(find(json(get("/app/api/chats?archived=false")), chat.id())).isNull();
        assertThat(find(json(get("/app/api/chats?archived=true")), chat.id())).isNotNull();
    }

    @Test
    void deleteAndUnknownChats() throws Exception {
        Chat chat = chats.create(tag, Chat.USER, null, null, null);
        created.add(chat.id());

        assertThat(write("DELETE", "/app/api/chats/" + chat.id(), null).statusCode()).isEqualTo(204);

        assertThat(chats.find(chat.id())).isEmpty();
        assertThat(get("/app/api/chats/" + chat.id()).statusCode()).isEqualTo(404);
        assertThat(write("POST", "/app/api/chats/" + chat.id() + "/messages", "{\"text\":\"hi\"}").statusCode())
                .isEqualTo(404);
        assertThat(write("POST", "/app/api/chats/" + chat.id() + "/archive", null).statusCode()).isEqualTo(404);
        assertThat(write("DELETE", "/app/api/chats/" + chat.id(), null).statusCode()).isEqualTo(404);
        assertThat(write("POST", "/app/api/chats", "{\"text\":\"  \"}").statusCode()).isEqualTo(400);
    }

    @Test
    void confirmOfExpiredActionIs409() throws Exception {
        Chat chat = chats.create(tag, Chat.USER, null, null, null);
        created.add(chat.id());
        ChatAction stale = chats.addAction(chat.id(), null, "orange_set",
                Json.mapper().createObjectNode().put("key", "evidence"), "set evidence");
        dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.CREATED_AT, OffsetDateTime.now().minusHours(25))
                .where(CHAT_ACTIONS.ID.eq(stale.id())).execute();

        HttpResponse<String> res = write("POST", "/app/api/actions/" + stale.id() + "/confirm", null);

        assertThat(res.statusCode()).isEqualTo(409);
        assertThat(json(res).get("message").asText()).contains("no longer");
    }

    @Test
    void auditEntryShowsInItsChatAndUndoesOnce() throws Exception {
        var project = projects.create(tag, null);
        Chat chat = chats.create(tag, Chat.USER, null, null, project.id());
        created.add(chat.id());
        audit.setConvention(new com.ai.orange.mcp.SteeringCaller(chat.id(), null), "orange_set",
                Json.mapper().createObjectNode(), "set base-branch of project to \"develop\"", project.id(), null,
                "base-branch", Json.mapper().getNodeFactory().textNode("develop"),
                com.ai.orange.project.SpaceService.Author.USER);

        JsonNode entry = json(get("/app/api/chats/" + chat.id())).path("audit").get(0);
        assertThat(entry.path("provenance").asText()).isEqualTo("typed");
        assertThat(entry.path("undoable").asBoolean()).isTrue();
        assertThat(json(get("/app/api/audit")).findValuesAsText("id")).contains(entry.path("id").asText());

        String undo = "/app/api/audit/" + entry.path("id").asText() + "/undo";
        assertThat(WebAuthIT.send(port, "POST", undo, null, "Cookie", cookie).statusCode())
                .as("a write needs X-Orange-Request").isEqualTo(403);
        HttpResponse<String> first = write("POST", undo, null);
        HttpResponse<String> again = write("POST", undo, null);

        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        assertThat(json(first).path("message").asText()).startsWith("undone: ");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(write("POST", "/app/api/audit/" + UUID.randomUUID() + "/undo", null).statusCode()).isEqualTo(404);
    }

    @Test
    void declineOnce() throws Exception {
        Chat chat = chats.create(tag, Chat.USER, null, null, null);
        created.add(chat.id());
        ChatAction action = chats.addAction(chat.id(), null, "orange_set",
                Json.mapper().createObjectNode().put("key", "evidence"), "set evidence");

        JsonNode detail = json(get("/app/api/chats/" + chat.id()));
        assertThat(detail.get("actions")).singleElement().satisfies(a -> {
            assertThat(a.get("id").asText()).isEqualTo(action.id().toString());
            assertThat(a.get("summary").asText()).isEqualTo("set evidence");
            assertThat(a.get("status").asText()).isEqualTo("pending");
        });

        HttpResponse<String> declined = write("POST", "/app/api/actions/" + action.id() + "/decline", null);
        assertThat(declined.statusCode()).isEqualTo(200);
        assertThat(json(declined).get("message").asText()).isNotBlank();
        assertThat(write("POST", "/app/api/actions/" + action.id() + "/decline", null).statusCode()).isEqualTo(409);
        assertThat(write("POST", "/app/api/actions/" + action.id() + "/confirm", null).statusCode()).isEqualTo(409);
        assertThat(write("POST", "/app/api/actions/" + UUID.randomUUID() + "/confirm", null).statusCode())
                .isEqualTo(404);
    }

    static JsonNode data(String[] event) {
        try {
            return Json.mapper().readTree(event[1]);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode find(JsonNode list, UUID id) {
        for (JsonNode row : list) if (row.get("id").asText().equals(id.toString())) return row;
        return null;
    }

    static void waitFor(java.util.function.BooleanSupplier condition, Duration timeout) {
        Instant end = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(end)) throw new AssertionError("timed out");
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    static Path tempDir() {
        try {
            return Files.createTempDirectory("orange-app-api");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
