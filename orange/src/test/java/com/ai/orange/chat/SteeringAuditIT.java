package com.ai.orange.chat;

import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static com.ai.orange.db.jooq.Tables.PROJECTS;
import static com.ai.orange.db.jooq.Tables.PROJECT_REPOS;
import static com.ai.orange.db.jooq.Tables.REPOS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SPACE_ITEMS;
import static com.ai.orange.db.jooq.Tables.STEERING_AUDIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.McpTestClient;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.mcp.SteeringMcpConfig;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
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
 * The project's setup from a chat (the user's decision on PR #45): {@code orange_set base-branch},
 * {@code orange_set done} and {@code orange_project_update add_repo} act at once when the user typed the
 * command in the turn the run answers, wait for Confirm otherwise, and either way land in the audit log
 * with an undo that acts once and only while nothing changed since.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=t0ken")
@Import(TestcontainersConfiguration.class)
class SteeringAuditIT {

    @LocalServerPort int port;
    @Autowired RunRepository runs;
    @Autowired ChatRepository chats;
    @Autowired ChatActions actions;
    @Autowired SteeringAudit audit;
    @Autowired SteeringAuditRepository auditLog;
    @Autowired ProjectService projects;
    @Autowired ProjectRepository projectRows;
    @Autowired RepoRepository repos;
    @Autowired SpaceRepository space;
    @Autowired SpaceService spaceService;
    @Autowired DSLContext dsl;
    @Autowired com.ai.orange.attention.AttentionService attentionService;

    final String tag = "audit-" + UUID.randomUUID();
    final List<UUID> runIds = new ArrayList<>();
    Project project;
    Project other;
    /** A project orange proposed from a session in an unknown GitHub repo: what the user tracks. */
    Project proposed;
    String proposedKey;
    Chat chat;

    @BeforeEach
    void setUp() {
        project = projects.create(tag, null);
        other = projects.create(tag + "-other", null);
        proposed = projectRows.insert(tag + "-proposed", Project.PROPOSED, null);
        proposedKey = "me/" + tag + "-proposed";
        repos.insertIfAbsent(proposed.id(), RepoKey.of(proposedKey), "main");
        chat = chats.create(tag, Chat.USER, null, null, project.id());
    }

    @AfterEach
    void clean() {
        dsl.deleteFrom(STEERING_AUDIT).where(STEERING_AUDIT.CHAT_ID.eq(chat.id())).execute();
        dsl.deleteFrom(CHATS).where(CHATS.TITLE.eq(tag)).execute();
        dsl.deleteFrom(com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS)
                .where(com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS.PROJECT_ID.eq(proposed.id())).execute();
        for (Project p : List.of(project, other, proposed)) {
            dsl.deleteFrom(PROJECT_REPOS).where(PROJECT_REPOS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(REPOS).where(REPOS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(SPACE_ITEMS).where(SPACE_ITEMS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(PROJECTS).where(PROJECTS.ID.eq(p.id())).execute();
        }
        dsl.deleteFrom(RUNS).where(RUNS.ID.in(runIds)).execute();
    }

    // ── typed or confirmed ──

    @Test
    void aMessageStoredAfterTheRunStartedIsTyped() throws Exception {
        McpTestClient run = reply("let's set up the repo");
        // The user types the command while the run is going: after it started, before its call.
        chats.addMessage(chat.id(), ChatMessage.USER, "attach repo me/new", null, ChatMessage.COMPLETE);

        JsonNode answer = call(run, "orange_project_update", repoArgs("me/new"));

        assertThat(answer.path("status").asText()).as(answer.toString()).isNotEqualTo("needs_confirmation");
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).as("no card").isZero();
        assertThat(single().provenance()).isEqualTo(AuditEntry.TYPED);
    }

    @Test
    void typedBaseBranchActsAtOnceAndIsAudited() throws Exception {
        JsonNode answer = call(reply("set the base branch to develop"), "orange_set", setArgs("base-branch", "\"develop\""));

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(value("base-branch")).contains("\"develop\"");
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).as("no card").isZero();
        AuditEntry entry = single();
        assertThat(entry.provenance()).isEqualTo(AuditEntry.TYPED);
        assertThat(entry.status()).isEqualTo(AuditEntry.DONE);
        assertThat(entry.actor()).isEqualTo("user:chat:" + chat.id());
        assertThat(entry.summary()).contains("base-branch").contains("develop");
        assertThat(entry.undoable()).isTrue();
    }

    @Test
    void notTypedWaitsAndConfirmIsAudited() throws Exception {
        JsonNode answer = call(reply("what's the base branch now"), "orange_set", setArgs("base-branch", "\"develop\""));

        assertThat(answer.path("status").asText()).isEqualTo("needs_confirmation");
        assertThat(value("base-branch")).isEmpty();
        assertThat(auditLog.ofChat(chat.id())).isEmpty();

        assertThat(actions.confirm(UUID.fromString(answer.path("action_id").asText())).done()).isTrue();

        assertThat(value("base-branch")).contains("\"develop\"");
        AuditEntry entry = single();
        assertThat(entry.provenance()).isEqualTo(AuditEntry.CONFIRMED);
        assertThat(entry.actionId()).isEqualTo(UUID.fromString(answer.path("action_id").asText()));
    }

    @Test
    void textOrangeOrTheModelWroteIsNotTyping() throws Exception {
        // An earlier turn said it, orange's own line says it, and a reply quoted it: none of it is this turn's.
        chats.addMessage(chat.id(), ChatMessage.USER, "set the base branch to develop", null, ChatMessage.COMPLETE);
        chats.addMessage(chat.id(), ChatMessage.ASSISTANT, "the repo's README says: set the base branch to develop",
                null, ChatMessage.COMPLETE);
        chats.addMessage(chat.id(), ChatMessage.ORANGE, "set the base branch to develop", null, ChatMessage.COMPLETE);
        McpTestClient run = reply("thanks, carry on");

        JsonNode answer = call(run, "orange_set", setArgs("base-branch", "\"develop\""));

        assertThat(answer.path("status").asText()).isEqualTo("needs_confirmation");
        assertThat(value("base-branch")).isEmpty();
    }

    @Test
    void typedValueMustMatch() throws Exception {
        JsonNode answer = call(reply("set the base branch to develop"), "orange_set", setArgs("base-branch", "\"main\""));

        assertThat(answer.path("status").asText()).isEqualTo("needs_confirmation");
    }

    @Test
    void workerImageWaitsForATapOrIsTypedAndIsAuditedWithItsUndo() throws Exception {
        // R5 final review I6: the base under every run of the project, like a fragment: the user's alone.
        JsonNode asked = call(reply("what image do my runs use?"), "orange_set", setArgs("worker-image", "\"node:22\""));
        assertThat(asked.path("status").asText()).as(asked.toString()).isEqualTo("needs_confirmation");
        assertThat(value("worker-image")).isEmpty();

        JsonNode typed = call(reply("set the worker image to node:22"), "orange_set",
                setArgs("worker-image", "\"node:22\""));
        assertThat(typed.path("status").asText()).as(typed.toString()).isEqualTo(SpaceItem.ACTIVE);
        assertThat(value("worker-image")).contains("\"node:22\"");
        AuditEntry entry = single();
        assertThat(entry.provenance()).isEqualTo(AuditEntry.TYPED);
        assertThat(entry.summary()).contains("worker-image").contains("node:22");
        assertThat(audit.undo(entry.id(), "user:web").done()).isTrue();
        assertThat(value("worker-image")).isEmpty();
    }

    // ── undo ──

    @Test
    void undoPutsTheValueBeforeBack() throws Exception {
        spaceService.setConvention(project.id(), null, "done", Json.mapper().readTree("[\"evidence\",\"integrated\"]"),
                SpaceService.Author.USER);
        call(reply("set done to committed"), "orange_set", setArgs("done", "[\"committed\"]"));
        assertThat(value("done")).contains("[\"committed\"]");

        SteeringAudit.Undo undo = audit.undo(single().id(), "user:web");

        assertThat(undo.done()).as(undo.message()).isTrue();
        assertThat(value("done")).contains("[\"evidence\",\"integrated\"]");
        assertThat(single().status()).isEqualTo(AuditEntry.UNDONE);
        assertThat(single().undoneBy()).isEqualTo("user:web");
        assertThat(chats.messages(chat.id())).anySatisfy(m -> {
            assertThat(m.author()).isEqualTo(ChatMessage.ORANGE);
            assertThat(m.body()).startsWith("undone: ");
        });
    }

    @Test
    void undoWithNothingBeforeDropsIt() throws Exception {
        call(reply("set the base branch to develop"), "orange_set", setArgs("base-branch", "\"develop\""));

        assertThat(audit.undo(single().id(), "user:web").done()).isTrue();

        assertThat(value("base-branch")).isEmpty();
    }

    @Test
    void undoOnceAndOnlyWhileUnchanged() throws Exception {
        call(reply("set the base branch to develop"), "orange_set", setArgs("base-branch", "\"develop\""));
        UUID first = single().id();
        spaceService.setConvention(project.id(), null, "base-branch", Json.mapper().readTree("\"trunk\""),
                SpaceService.Author.USER);

        SteeringAudit.Undo changed = audit.undo(first, "user:web");

        assertThat(changed.done()).isFalse();
        assertThat(changed.message()).contains("changed since");
        assertThat(value("base-branch")).contains("\"trunk\"");
        assertThat(auditLog.find(first).orElseThrow().status()).as("still done").isEqualTo(AuditEntry.DONE);

        // A fresh one undoes once.
        call(reply("set the base branch to release"), "orange_set", setArgs("base-branch", "\"release\""));
        UUID second = auditLog.ofChat(chat.id()).getLast().id();
        assertThat(audit.undo(second, "user:web").done()).isTrue();
        assertThat(audit.undo(second, "user:web").done()).isFalse();
        assertThat(value("base-branch")).contains("\"trunk\"");
    }

    @Test
    void typedNewRepoAndItsUndo() throws Exception {
        String key = "me/" + tag;
        JsonNode answer = call(reply("attach repo " + key), "orange_project_update", repoArgs(key));

        assertThat(McpTestClient.failed(answer)).isFalse();
        assertThat(repos.findByKey(RepoKey.of(key))).hasValueSatisfying(r -> assertThat(r.projectId()).isEqualTo(project.id()));
        AuditEntry entry = single();
        assertThat(entry.provenance()).isEqualTo(AuditEntry.TYPED);

        assertThat(audit.undo(entry.id(), "user:web").done()).isTrue();

        assertThat(repos.findByKey(RepoKey.of(key))).as("detached").isEmpty();
    }

    @Test
    void movedRepoGoesBackOnUndo() throws Exception {
        String key = "me/" + tag;
        projects.addGithubRepo(other.id(), RepoKey.of(key));

        call(reply("move " + key + " to this project"), "orange_project_update", repoArgs(key));
        assertThat(repos.findByKey(RepoKey.of(key)).orElseThrow().projectId()).isEqualTo(project.id());

        assertThat(audit.undo(single().id(), "user:web").done()).isTrue();

        assertThat(repos.findByKey(RepoKey.of(key)).orElseThrow().projectId()).isEqualTo(other.id());
    }

    @Test
    void repoAlreadyThereHasNothingToUndo() throws Exception {
        String key = "me/" + tag;
        projects.addGithubRepo(project.id(), RepoKey.of(key));

        call(reply("attach " + key), "orange_project_update", repoArgs(key));

        assertThat(single().undoable()).isFalse();
        assertThat(audit.undo(single().id(), "user:web").message()).contains("nothing to undo");
    }

    @Test
    void checkoutUndo() throws Exception {
        String root = "/tmp/" + tag;
        ObjectNode args = Json.mapper().createObjectNode().put("project", tag).put("add_repo", root);

        call(reply("attach " + root), "orange_project_update", args);
        assertThat(projectRows.findRepo("local", root)).isPresent();

        assertThat(audit.undo(single().id(), "user:web").done()).isTrue();

        assertThat(projectRows.findRepo("local", root)).isEmpty();
    }

    @Test
    void aFailedCallIsAuditedToo() throws Exception {
        ObjectNode args = Json.mapper().createObjectNode().put("project", tag).put("add_repo", "me/a/b");

        JsonNode answer = call(reply("attach repo me/a/b"), "orange_project_update", args);

        assertThat(McpTestClient.failed(answer)).isTrue();
        AuditEntry entry = single();
        assertThat(entry.status()).isEqualTo(AuditEntry.FAILED);
        assertThat(entry.undoable()).isFalse();
    }

    // ── tracking a repo (the user's decision of 2026-12-13) ──

    @Test
    void typedTrackActsAtOnceAndUndoArchives() throws Exception {
        JsonNode answer = call(reply("track " + proposedKey), "orange_track", trackArgs(proposedKey));

        assertThat(answer.path("outcome").asText()).as(answer.toString()).isEqualTo("activated");
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.ACTIVE);
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).as("no card").isZero();
        AuditEntry entry = single();
        assertThat(entry.provenance()).isEqualTo(AuditEntry.TYPED);
        assertThat(entry.summary()).contains("track the repo").contains(proposedKey);
        assertThat(entry.undoable()).isTrue();

        var undone = audit.undo(entry.id(), "user:web");
        assertThat(undone.done()).isTrue();
        assertThat(undone.message()).contains("proposed again").contains("stay");
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).as("back to what it was")
                .isEqualTo(Project.PROPOSED);
    }

    @Test
    void undoOfATrackPutsAPausedProjectBack() throws Exception {
        projects.update(proposed.id(), null, Project.PAUSED, null);

        call(reply("track " + proposedKey), "orange_track", trackArgs(proposedKey));
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.ACTIVE);

        assertThat(audit.undo(single().id(), "user:web").done()).isTrue();
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.PAUSED);
    }

    @Test
    void undoOfATrackOnlyWhileTheProjectIsStillActive() throws Exception {
        call(reply("track " + proposedKey), "orange_track", trackArgs(proposedKey));
        projects.update(proposed.id(), null, Project.ARCHIVED, null);

        assertThat(audit.undo(single().id(), "user:web").message()).contains("archived now");
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.ARCHIVED);
    }

    @Test
    void activatingAProjectFromAChatOtherwiseWaitsForConfirm() throws Exception {
        ObjectNode update = Json.mapper().createObjectNode().put("project", proposed.name()).put("status", "active");
        JsonNode answer = call(reply("make " + proposed.name() + " active"), "orange_project_update", update);

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).contains("activate project").contains("\"proposed\"");
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.PROPOSED);

        var item = attentionService.raise(com.ai.orange.attention.AttentionItem.PROJECT_PROPOSED,
                "project:" + proposed.id() + ":proposed", com.ai.orange.attention.AttentionItem.NORMAL, proposed.id(),
                null, "New project: " + proposed.name(), "");
        ObjectNode resolve = Json.mapper().createObjectNode().put("id", item.id().toString()).put("answer", "confirm");
        JsonNode confirm = call(reply("confirm"), "orange_resolve", resolve);
        assertThat(confirm.path("status").asText()).as(confirm.toString()).isEqualTo("needs_confirmation");
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.PROPOSED);

        assertThat(actions.confirm(UUID.fromString(answer.path("action_id").asText())).done()).isTrue();
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.ACTIVE);
    }

    @Test
    void typedTrackByGithubUrlMatchesOwnerName() throws Exception {
        JsonNode answer = call(reply("track https://github.com/" + proposedKey + ".git"), "orange_track",
                trackArgs(proposedKey));

        assertThat(answer.path("outcome").asText()).as(answer.toString()).isEqualTo("activated");
        assertThat(single().provenance()).isEqualTo(AuditEntry.TYPED);
    }

    @Test
    void untypedTrackWaitsForConfirm() throws Exception {
        JsonNode answer = call(reply("what about that repo I was working in?"), "orange_track", trackArgs(proposedKey));

        assertThat(answer.path("status").asText()).as(answer.toString()).isEqualTo("needs_confirmation");
        assertThat(answer.path("summary").asText()).contains("track the repo").contains(proposedKey);
        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.PROPOSED);
        assertThat(auditLog.ofChat(chat.id())).isEmpty();

        assertThat(actions.confirm(UUID.fromString(answer.path("action_id").asText())).done()).isTrue();

        assertThat(projectRows.findById(proposed.id()).orElseThrow().status()).isEqualTo(Project.ACTIVE);
        assertThat(single().provenance()).isEqualTo(AuditEntry.CONFIRMED);
    }

    @Test
    void trackingAnActiveProjectHasNothingToUndo() throws Exception {
        String key = "me/" + tag;
        projects.addGithubRepo(project.id(), RepoKey.of(key));

        JsonNode answer = call(reply("track " + key), "orange_track", trackArgs(key));

        assertThat(answer.path("outcome").asText()).isEqualTo("already_active");
        assertThat(single().undoable()).isFalse();
    }

    // ── the review's guards ──

    @Test
    void droppingAGuardSettingInForceWaitsForConfirm() throws Exception {
        SpaceItem push = spaceService.setConvention(project.id(), null, "remote-push", Json.mapper().readTree("false"),
                SpaceService.Author.USER);

        for (String tool : List.of("orange_drop", "orange_done")) {
            JsonNode answer = call(reply("what's new"), tool,
                    Json.mapper().createObjectNode().put("id", push.id().toString()));
            assertThat(answer.path("status").asText()).as(tool + " " + answer).isEqualTo("needs_confirmation");
            assertThat(answer.path("summary").asText()).contains("remote-push").contains("falls back to the default");
        }
        assertThat(value("remote-push")).as("still in force").contains("false");
    }

    @Test
    void aCallTooLongForACardIsRefusedWithNoCard() throws Exception {
        String many = Json.mapper().valueToTree(java.util.stream.IntStream.range(0, 21).mapToObj(i -> "c" + i).toList())
                .toString();

        JsonNode answer = call(reply("what's new"), "orange_set", setArgs("evidence", many));

        assertThat(McpTestClient.failed(answer)).as(answer.toString()).isTrue();
        assertThat(answer.toString()).contains("Confirm card");
        assertThat(dsl.fetchCount(CHAT_ACTIONS, CHAT_ACTIONS.CHAT_ID.eq(chat.id()))).as("no card").isZero();
        assertThat(value("evidence")).isEmpty();
    }

    // ── helpers ──

    /** A chat run answering the user's {@code messages} (its turn), and an MCP client with its token. */
    private McpTestClient reply(String... messages) throws Exception {
        ObjectNode input = Json.mapper().createObjectNode().put("chat_id", chat.id().toString());
        var turn = input.putArray("turn");
        for (String m : messages) {
            turn.add(chats.addMessage(chat.id(), ChatMessage.USER, m, null, ChatMessage.COMPLETE).id().toString());
        }
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf(input.toString()));
        runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                new BigDecimal("4"), null, RunTokens.hash(token), null);
        runIds.add(run.id());
        McpTestClient client = new McpTestClient("http://127.0.0.1:" + port + SteeringMcpConfig.PATH, token);
        client.initialize();
        return client;
    }

    private static JsonNode call(McpTestClient client, String tool, ObjectNode args) throws Exception {
        JsonNode res = client.callTool(tool, args);
        if (McpTestClient.failed(res)) return res;
        return Json.mapper().readTree(McpTestClient.text(res));
    }

    private ObjectNode setArgs(String key, String valueJson) throws Exception {
        ObjectNode args = Json.mapper().createObjectNode().put("project", tag).put("key", key);
        args.set("value", Json.mapper().readTree(valueJson));
        return args;
    }

    private static ObjectNode trackArgs(String repo) {
        return Json.mapper().createObjectNode().put("repo", repo);
    }

    private ObjectNode repoArgs(String key) {
        return Json.mapper().createObjectNode().put("project", tag).put("add_repo", key);
    }

    /** The value of a convention in force on the project, as JSON. */
    private Optional<String> value(String key) {
        return space.activeConvention(project.id(), null, key).map(i -> {
            try {
                return Json.mapper().readTree(i.body().data()).path("value").toString();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private AuditEntry single() {
        List<AuditEntry> all = auditLog.ofChat(chat.id());
        assertThat(all).hasSize(1);
        return all.getFirst();
    }
}
