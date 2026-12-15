package com.ai.orange.deploy;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.CHATS;
import static com.ai.orange.db.jooq.Tables.CHAT_ACTIONS;
import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.chat.Chat;
import com.ai.orange.chat.ChatAction;
import com.ai.orange.chat.ChatRepository;
import com.ai.orange.inbox.InboxDecisions;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.McpTestClient;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.mcp.SteeringMcpConfig;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The deploy record, head detection and asking (R7 spec §5.1–§5.3): a new head of the self-deploy project's
 * base branch on GitHub becomes a deploy, approved by the rule or held for the user's tap. A directory of
 * bare repositories stands in for GitHub; the deployed head is a {@code laptop} row or the DEPLOYED file.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=t0ken")
@Import({TestcontainersConfiguration.class, DeployServiceIT.Steps.class})
class DeployServiceIT {

    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("deploy-gh-"));
    static final Path DEPLOYED = RunTestSupport.tempDir("deploy-file-").resolve("DEPLOYED");
    static final String MIGRATION = "orange/src/main/resources/db/migration/V99__x.sql";
    /** What the test step does with an approved deploy: nothing ("off"), build, or throw. */
    static final AtomicReference<String> STEP = new AtomicReference<>("off");
    /** Whether a building deploy stays building (the default) or goes to the real build step. */
    static final java.util.concurrent.atomic.AtomicBoolean HOLD_BUILDING = new java.util.concurrent.atomic.AtomicBoolean(true);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RunTestSupport.tempDir("deploy-runs-"), RunTestSupport.baseRepo(),
                RunTestSupport.tempDir("deploy-wt-"));
        r.add("orange.repos.root", () -> RunTestSupport.tempDir("deploy-mirrors-").toString());
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.deploy.deployed-file", DEPLOYED::toString);
    }

    /**
     * Stands in for the steps after approval: approved → building, when switched on. It comes first, ahead of the
     * real verify step ({@link DeployEvidence}), which {@link DeployEvidenceIT} covers.
     */
    @TestConfiguration
    static class Steps {
        @Bean
        @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
        DeployStep testBuild() {
            return new DeployStep() {
                @Override
                public String from() {
                    return Deploy.APPROVED;
                }

                @Override
                public Optional<String> start(Deploy deploy) {
                    return switch (STEP.get()) {
                        case "build" -> Optional.of(Deploy.BUILDING);
                        case "throw" -> throw new IllegalStateException("the build queue is broken");
                        default -> Optional.empty();
                    };
                }
            };
        }

        /**
         * Holds a deploy in {@code building} (advance now goes on to the next step at once), ahead of the real build
         * step ({@link DeployBuilder}), unless {@link #HOLD_BUILDING} is off: then the real one decides.
         */
        @Bean
        @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
        DeployStep holdBuilding(org.springframework.beans.factory.ObjectProvider<DeployBuilder> real) {
            return new DeployStep() {
                @Override
                public String from() {
                    return Deploy.BUILDING;
                }

                @Override
                public Optional<String> start(Deploy deploy) {
                    return HOLD_BUILDING.get() ? Optional.empty() : real.getObject().start(deploy);
                }

                @Override
                public String failedStatus() {
                    return Deploy.BUILD_FAILED;
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired DeployService service;
    @Autowired DeployRepository deploys;
    @Autowired com.ai.orange.repo.Mirrors mirrors;
    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired AttentionService attention;
    @Autowired AttentionRepository items;
    @Autowired ChatRepository chats;
    @Autowired com.ai.orange.chat.ChatActions chatActions;
    @Autowired RunRepository runs;
    @Autowired DSLContext dsl;
    @Autowired DeployHold hold;
    @Autowired DeployDrain drain;
    @Autowired DeployProperties deployProps;

    final List<Project> made = new ArrayList<>();
    final List<UUID> runIds = new ArrayList<>();

    @AfterEach
    void clean() throws Exception {
        STEP.set("off");
        HOLD_BUILDING.set(true);
        Files.deleteIfExists(DEPLOYED);
        for (Project p : made) {
            dsl.deleteFrom(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.PROJECT_ID.eq(p.id())).execute();
            projects.update(p.id(), null, Project.ARCHIVED, null);
        }
        dsl.deleteFrom(RUNS).where(RUNS.ID.in(runIds)).execute();
    }

    record Self(Project project, RepoKey key, String deployed) {}

    /** A project on a fake GitHub repo with {@code self-deploy} set; its first head is the deployed one. */
    Self self(String selfDeploy, boolean laptopRow) throws Exception {
        return self(selfDeploy, laptopRow, true);
    }

    /** As above; without {@code riskPaths} the project has no {@code risk-paths} of its own. */
    Self self(String selfDeploy, boolean laptopRow, boolean riskPaths) throws Exception {
        String name = "deploy-" + UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("me/" + name);
        Project p = projects.create(name, null);
        made.add(p);
        projects.addGithubRepo(p.id(), key);
        if (selfDeploy != null) {
            space.setConvention(p.id(), null, "self-deploy", Json.mapper().valueToTree(selfDeploy),
                    SpaceService.Author.USER);
        }
        if (riskPaths) {
            space.setConvention(p.id(), null, "risk-paths", Json.mapper().readTree("[\"deploy/**\"]"),
                    SpaceService.Author.USER);
        }
        String head = GITHUB.head(key, "main");
        if (laptopRow) laptop(p, head);
        return new Self(p, key, head);
    }

    void laptop(Project p, String head) {
        dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, p.id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, Deploy.LAPTOP).execute();
    }

    List<Deploy> rows(Self s) {
        return deploys.ofProject(s.project().id(), 50);
    }

    Deploy fresh(Deploy d) {
        return deploys.findById(d.id()).orElseThrow();
    }

    List<AttentionItem> openItems(Self s) {
        return items.findUnresolved(List.of(AttentionItem.DEPLOY_APPROVAL)).stream()
                .filter(i -> s.project().id().equals(i.projectId())).toList();
    }

    @Test
    void inProcessModeABuildIsRefused() throws Exception {
        Self s = self("auto", true);
        String head = GITHUB.commit(s.key(), "main", "README.md", "# changed\n");
        UUID id = dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, s.project().id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, Deploy.BUILDING).returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
        HOLD_BUILDING.set(false);

        Deploy d = service.advance(id).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.BUILD_FAILED);
        assertThat(d.note()).contains("container mode only");
        assertThat(runs.findDetached(RunKind.DEPLOY_BUILD, DeployBuilder.INPUT_KEY, id)).as("no run").isEmpty();
        assertThat(items.findUnresolved(List.of(AttentionItem.DEPLOY_FAILED)).stream()
                .filter(i -> s.project().id().equals(i.projectId()))).hasSize(1);
    }

    @Test
    void newHeadHarmlessDeploysByRule() throws Exception {
        Self s = self("auto", false);
        Files.writeString(DEPLOYED, s.deployed() + "\n");
        assertThat(service.deployedHead(s.project().id())).contains(s.deployed());
        String head = GITHUB.commit(s.key(), "main", "README.md", "# changed\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.headSha()).isEqualTo(head);
        assertThat(d.fromSha()).isEqualTo(s.deployed());
        assertThat(d.status()).isEqualTo(Deploy.APPROVED);
        assertThat(d.reason()).isEqualTo("auto");
        assertThat(d.approvedBy()).isEqualTo(Deploy.BY_RULE);
        assertThat(d.hasMigration()).isFalse();
        assertThat(openItems(s)).isEmpty();
        assertThat(service.check(s.project().id())).as("a head is requested once").isEmpty();
        assertThat(rows(s)).hasSize(1);
    }

    @Test
    void migrationAsks() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");

        Deploy asked = service.check(s.project().id()).orElseThrow();

        assertThat(asked.status()).isEqualTo(Deploy.ASKING);
        assertThat(asked.reason()).isEqualTo("migration");
        assertThat(asked.hasMigration()).isTrue();
        AttentionItem item = openItems(s).getFirst();
        assertThat(openItems(s)).hasSize(1);
        assertThat(item.urgency()).isEqualTo(AttentionItem.URGENT);
        assertThat(item.body()).contains("V99__x.sql").contains(asked.headSha().substring(0, 12))
                .contains("gh: " + MIGRATION);
        assertThat(asked.attentionId()).isEqualTo(item.id());

        attention.resolve(item.id(), "approve", "user");
        Deploy approved = fresh(asked);
        assertThat(approved.status()).isEqualTo(Deploy.APPROVED);
        assertThat(approved.approvedBy()).isEqualTo(Deploy.BY_ITEM);
        assertThat(approved.approvedAt()).isNotNull();

        GITHUB.commit(s.key(), "main", "a.txt", "a\n");
        Deploy second = service.check(s.project().id()).orElseThrow();
        assertThat(second.status()).isEqualTo(Deploy.ASKING);
        attention.resolve(openItems(s).getFirst().id(), "drop", "user");
        assertThat(fresh(second).status()).isEqualTo(Deploy.DROPPED);

        GITHUB.commit(s.key(), "main", "b.txt", "b\n");
        Deploy third = service.check(s.project().id()).orElseThrow();
        attention.resolve(openItems(s).getFirst().id(), "not before the release on Monday", "user");
        assertThat(fresh(third).status()).isEqualTo(Deploy.DROPPED);
        assertThat(fresh(third).note()).isEqualTo("not before the release on Monday");
        assertThat(fresh(approved).status()).as("the approved one stays").isEqualTo(Deploy.APPROVED);
    }

    @Test
    void unknownBaseAsks() throws Exception {
        Self s = self("auto", false);
        laptop(s.project(), "0123456789abcdef0123456789abcdef01234567");
        GITHUB.commit(s.key(), "main", "README.md", "# changed\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.ASKING);
        assertThat(d.reason()).isEqualTo("unknown_base");
        assertThat(d.hasMigration()).as("an unread diff may hold one").isTrue();
        assertThat(openItems(s)).singleElement().satisfies(i -> assertThat(i.body()).contains("0123456789ab"));
    }

    @Test
    void newerHeadSupersedes() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", "deploy/run.sh", "echo\n");
        Deploy first = service.check(s.project().id()).orElseThrow();
        assertThat(first.reason()).isEqualTo("guard");
        AttentionItem firstItem = openItems(s).getFirst();

        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy second = service.check(s.project().id()).orElseThrow();

        assertThat(fresh(first).status()).isEqualTo(Deploy.SUPERSEDED);
        assertThat(items.findById(firstItem.id()).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(second.status()).isEqualTo(Deploy.ASKING);
        assertThat(second.fromSha()).as("read from the deployed head").isEqualTo(s.deployed());
        assertThat(second.reason()).isEqualTo("migration");
        assertThat(openItems(s)).singleElement().satisfies(i -> {
            assertThat(i.id()).isNotEqualTo(firstItem.id());
            assertThat(i.body()).contains("deploy/run.sh").contains("V99__x.sql")
                    .contains("migration").contains("guard");
        });
    }

    @Test
    void onlyOnePastApproved() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", "a.txt", "a\n");
        Deploy first = service.check(s.project().id()).orElseThrow();
        assertThat(first.status()).isEqualTo(Deploy.APPROVED);
        STEP.set("build");
        service.advance(first.id());
        assertThat(fresh(first).status()).isEqualTo(Deploy.BUILDING);

        GITHUB.commit(s.key(), "main", "b.txt", "b\n");
        Deploy second = service.check(s.project().id()).orElseThrow();
        service.advance(second.id());

        assertThat(fresh(second).status()).as("waits while one is building").isEqualTo(Deploy.APPROVED);
        dsl.update(DEPLOYS).set(DEPLOYS.STATUS, Deploy.HEALTHY).where(DEPLOYS.ID.eq(first.id())).execute();
        assertThat(service.deployedHead(s.project().id())).contains(first.headSha());
        service.advance(second.id());
        assertThat(fresh(second).status()).isEqualTo(Deploy.BUILDING);
    }

    @Test
    void offDoesNothing() throws Exception {
        Self off = self("off", true);
        Self unset = self(null, true);
        GITHUB.commit(off.key(), "main", "a.txt", "a\n");
        GITHUB.commit(unset.key(), "main", "a.txt", "a\n");

        assertThat(service.check(off.project().id())).isEmpty();
        assertThat(service.check(unset.project().id())).isEmpty();
        assertThatThrownBy(() -> service.request(off.project().id(), GITHUB.head(off.key(), "main")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(rows(off)).extracting(Deploy::status).containsOnly(Deploy.LAPTOP);
        assertThat(rows(unset)).extracting(Deploy::status).containsOnly(Deploy.LAPTOP);
    }

    @Test
    void otherProjectsIgnored() throws Exception {
        Self mine = self("auto", true);
        Self other = self(null, true);
        GITHUB.commit(mine.key(), "main", "a.txt", "a\n");
        GITHUB.commit(other.key(), "main", "a.txt", "a\n");

        service.sweep();

        assertThat(rows(mine)).extracting(Deploy::status).containsExactlyInAnyOrder(Deploy.LAPTOP, Deploy.APPROVED);
        assertThat(rows(other)).extracting(Deploy::status).containsOnly(Deploy.LAPTOP);
    }

    @Test
    void aChatsConfirmCardApprovesADeployAndTheSteeringTabCannot() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asked = service.check(s.project().id()).orElseThrow();
        AttentionItem item = openItems(s).getFirst();
        Chat chat = chats.create("deploy-chat-" + UUID.randomUUID(), Chat.USER, null, null, null);
        try {
            ObjectNode args = Json.mapper().createObjectNode().put("id", item.id().toString()).put("answer", "approve");

            McpTestClient terminal = new McpTestClient(url(), "t0ken");
            terminal.initialize();
            JsonNode direct = terminal.callTool("orange_resolve", args);
            assertThat(McpTestClient.failed(direct)).as("the steering tab is refused").isTrue();
            assertThat(McpTestClient.text(direct)).contains(com.ai.orange.chat.CriticalActions.DEPLOY_IN_WEB_APP);
            assertThat(fresh(asked).status()).isEqualTo(Deploy.ASKING);

            // The user typed it (the chip's word): a typed approve still needs the card.
            chats.addMessage(chat.id(), com.ai.orange.chat.ChatMessage.USER, "approve", null,
                    com.ai.orange.chat.ChatMessage.COMPLETE);
            String token = RunTokens.newToken();
            Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                    JSONB.valueOf("{\"chat_id\":\"" + chat.id() + "\"}"));
            runIds.add(run.id());
            runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                    new BigDecimal("4"), null, RunTokens.hash(token), null);
            McpTestClient fromChat = new McpTestClient(url(), token);
            fromChat.initialize();

            JsonNode res = fromChat.callTool("orange_resolve", args);

            assertThat(McpTestClient.failed(res)).isFalse();
            assertThat(McpTestClient.text(res)).as("a Confirm card, never acted on the typed line")
                    .contains("needs_confirmation");
            assertThat(fresh(asked).status()).as("nothing acted yet").isEqualTo(Deploy.ASKING);
            List<ChatAction> pending = dsl.selectFrom(CHAT_ACTIONS).where(CHAT_ACTIONS.CHAT_ID.eq(chat.id()))
                    .fetch(r -> chats.findAction(r.getId()).orElseThrow());
            assertThat(pending).hasSize(1);

            // The user's tap on the card approves it.
            assertThat(chatActions.confirm(pending.getFirst().id()).done()).isTrue();
            assertThat(fresh(asked).status()).isEqualTo(Deploy.APPROVED);
        } finally {
            dsl.deleteFrom(CHATS).where(CHATS.ID.eq(chat.id())).execute();
        }
    }

    @Test
    void theSteeringTabMayDropADeploy() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asked = service.check(s.project().id()).orElseThrow();
        AttentionItem item = openItems(s).getFirst();

        JsonNode res = steer("orange_resolve", Json.mapper().createObjectNode().put("id", item.id().toString())
                .put("answer", "drop"));

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        assertThat(fresh(asked).status()).isEqualTo(Deploy.DROPPED);
    }

    @Test
    void inboxNeverDecidesDeploy() throws Exception {
        assertThat(InboxDecisions.decides(AttentionItem.DEPLOY_APPROVAL)).isFalse();
        assertThat(InboxDecisions.decides(AttentionItem.PLAN_APPROVAL)).isTrue();

        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asked = service.check(s.project().id()).orElseThrow();
        AttentionItem item = openItems(s).getFirst();

        assertThatThrownBy(() -> attention.resolve(item.id(), "approve", InboxDecisions.ORANGE, "sure"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(fresh(asked).status()).isEqualTo(Deploy.ASKING);
        assertThat(items.findById(item.id()).orElseThrow().status()).isNotEqualTo(AttentionItem.RESOLVED);
    }

    @Test
    void aFailedRollbackHoldsApprovedDeploysUntilTheUserResumes() throws Exception {
        Self s = self("auto", true);
        UUID failed = dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, s.project().id()).set(DEPLOYS.HEAD_SHA, "1".repeat(40))
                .set(DEPLOYS.STATUS, Deploy.ROLLBACK_FAILED).set(DEPLOYS.REASON, "auto").returning(DEPLOYS.ID)
                .fetchOne(DEPLOYS.ID);
        hold.set(failed);
        try {
            GITHUB.commit(s.key(), "main", "a.txt", "a\n");
            STEP.set("build");
            Deploy d = service.check(s.project().id()).orElseThrow();

            assertThat(fresh(d).status()).isEqualTo(Deploy.APPROVED);
            assertThat(fresh(d).note()).isEqualTo(DeployService.FAILED_ROLLBACK_WAIT);
            service.sweep();
            assertThat(fresh(d).status()).isEqualTo(Deploy.APPROVED);
            assertThat(hold.stored()).hasValueSatisfying(h -> assertThat(h.deployId()).isEqualTo(failed));

            assertThat(hold.liftFailed()).contains(failed);
            service.advance(d.id());
            assertThat(fresh(d).status()).as("the user resumed: it proceeds").isEqualTo(Deploy.BUILDING);
            assertThat(fresh(d).note()).isNull();
        } finally {
            dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        }
    }

    @Test
    void approvedBehindTheDeployedHeadIsSuperseded() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", "a.txt", "a\n");
        Deploy behind = service.check(s.project().id()).orElseThrow();
        assertThat(behind.status()).isEqualTo(Deploy.APPROVED);
        String later = GITHUB.commit(s.key(), "main", "b.txt", "b\n");
        mirrors.fetch(s.key());
        laptop(s.project(), later);
        STEP.set("build");

        service.advance(behind.id());

        assertThat(fresh(behind).status()).as("nothing started").isEqualTo(Deploy.SUPERSEDED);
        assertThat(fresh(behind).note()).contains(later.substring(0, 12));
    }

    @Test
    void theOlderOfTwoApprovedIsSuperseded() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", "a.txt", "a\n");
        Deploy older = service.check(s.project().id()).orElseThrow();
        GITHUB.commit(s.key(), "main", "b.txt", "b\n");
        Deploy newer = service.check(s.project().id()).orElseThrow();
        assertThat(newer.status()).isEqualTo(Deploy.APPROVED);
        STEP.set("build");

        service.sweep();

        assertThat(fresh(older).status()).isEqualTo(Deploy.SUPERSEDED);
        assertThat(fresh(newer).status()).isEqualTo(Deploy.BUILDING);
    }

    @Test
    void aFailingStepKeepsTheApproval() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asked = service.check(s.project().id()).orElseThrow();
        AttentionItem item = openItems(s).getFirst();
        STEP.set("throw");

        attention.resolve(item.id(), "approve", "user");

        assertThat(items.findById(item.id()).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
        Deploy after = fresh(asked);
        assertThat(after.status()).isEqualTo(Deploy.APPROVED);
        assertThat(after.approvedBy()).isEqualTo(Deploy.BY_ITEM);
        assertThat(after.note()).contains("the build queue is broken");
    }

    @Test
    void workerAndVpsChangesNeedTheLaptop() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", "orange/worker/Dockerfile", "FROM debian\n");
        String head = GITHUB.commit(s.key(), "main", "a.txt", "a\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).as("the jar still deploys").isEqualTo(Deploy.APPROVED);
        AttentionItem laptop = items.findByKey(AttentionItem.DEPLOY_NEEDS_LAPTOP + ":" + head).orElseThrow();
        assertThat(laptop.urgency()).isEqualTo(AttentionItem.NORMAL);
        assertThat(laptop.projectId()).isEqualTo(s.project().id());
        assertThat(laptop.body()).contains("orange/worker/Dockerfile").contains("deploy/deploy.sh")
                .doesNotContain("a.txt");
        assertThat(InboxDecisions.decides(AttentionItem.DEPLOY_NEEDS_LAPTOP)).isFalse();

        Self t = self("auto", true);
        GITHUB.commit(t.key(), "main", "deploy/vps/setup.sh", "echo\n");
        Deploy asked = service.check(t.project().id()).orElseThrow();
        assertThat(asked.status()).isEqualTo(Deploy.ASKING);
        assertThat(items.findByKey(AttentionItem.DEPLOY_NEEDS_LAPTOP + ":" + asked.headSha()).orElseThrow().body())
                .contains("deploy/vps/setup.sh");
    }

    @Test
    void aDeployedFileThatIsNoFullShaIsUnknown() throws Exception {
        Self s = self("auto", false);
        Files.writeString(DEPLOYED, s.deployed().substring(0, 7) + "\n");
        assertThat(service.deployedHead(s.project().id())).isEmpty();
        GITHUB.commit(s.key(), "main", "README.md", "# changed\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.ASKING);
        assertThat(d.reason()).isEqualTo("unknown_base");
    }

    // ───────────── what the user sees (R7 spec §5.7) ─────────────

    @Autowired com.ai.orange.status.StatusService status;

    UUID row(Project p, String head, String status, String note) {
        return dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, p.id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, status).set(DEPLOYS.NOTE, note).set(DEPLOYS.REASON, "auto")
                .returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
    }

    static String sha(int i) {
        return String.format("%040x", i + 0xabc000L);
    }

    JsonNode steer(String tool, ObjectNode args) throws Exception {
        McpTestClient client = new McpTestClient(url(), "t0ken");
        client.initialize();
        return client.callTool(tool, args);
    }

    @Test
    void factsTellTheDeployedHeadWhatIsUnderWayAndTheLastFailure() throws Exception {
        Self s = self("auto", false);
        row(s.project(), sha(1), Deploy.BUILD_FAILED, "an old failure");
        laptop(s.project(), s.deployed());
        row(s.project(), sha(2), Deploy.BUILD_FAILED, "gradle exited 1");
        row(s.project(), sha(3), Deploy.ASKING, null);

        DeployFacts f = service.facts().orElseThrow();

        assertThat(f.deployed().head()).isEqualTo(s.deployed());
        assertThat(f.deployed().status()).isEqualTo(Deploy.LAPTOP);
        assertThat(f.open()).extracting(DeployFacts.Line::head).containsExactly(sha(3));
        assertThat(f.failed().head()).as("the newest failure since the deployed head").isEqualTo(sha(2));
        assertThat(f.failed().note()).isEqualTo("gradle exited 1");
        String text = com.ai.orange.status.StatusText.text(status.report());
        assertThat(text).contains("deployed " + s.deployed().substring(0, 8) + " just now from the laptop")
                .contains("deploy " + sha(3).substring(0, 8) + ": asking")
                .contains("last failed deploy: " + sha(2).substring(0, 8) + " build failed just now: gradle exited 1");
    }

    @Test
    void aFailureBeforeTheDeployedHeadIsNotShownAndTheFileCounts() throws Exception {
        Self s = self("auto", false);
        Files.writeString(DEPLOYED, s.deployed() + "\n");
        DeployFacts fromFile = service.facts().orElseThrow();
        assertThat(fromFile.deployed().head()).isEqualTo(s.deployed());
        assertThat(fromFile.deployed().status()).isEqualTo(DeployFacts.FILE);
        assertThat(fromFile.deployed().at()).as("the file's time").isNotNull();

        row(s.project(), sha(1), Deploy.ROLLED_BACK, "not healthy");
        laptop(s.project(), sha(4));

        DeployFacts f = service.facts().orElseThrow();
        assertThat(f.deployed().head()).isEqualTo(sha(4));
        assertThat(f.failed()).isNull();
    }

    @Test
    void orangeDeploysListsTheLatestNewestFirst() throws Exception {
        Self s = self("auto", false);
        for (int i = 0; i < 22; i++) row(s.project(), sha(i), Deploy.DROPPED, "note " + i);

        JsonNode res = steer("orange_deploys", Json.mapper().createObjectNode());

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        JsonNode list = Json.mapper().readTree(McpTestClient.text(res));
        assertThat(list).hasSize(5);
        assertThat(list.get(0).path("head").asText()).isEqualTo(sha(21));
        assertThat(list.get(0).path("status").asText()).isEqualTo(Deploy.DROPPED);
        assertThat(list.get(0).path("note").asText()).isEqualTo("note 21");
        assertThat(list.get(0).path("project").asText()).isEqualTo(s.project().name());
        assertThat(list.get(4).path("head").asText()).isEqualTo(sha(17));

        JsonNode many = Json.mapper().readTree(McpTestClient.text(
                steer("orange_deploys", Json.mapper().createObjectNode().put("limit", 50))));
        assertThat(many).as("at most 20").hasSize(20);
        assertThat(many.get(19).path("head").asText()).isEqualTo(sha(2));
    }

    @Test
    void deployNowWhenNoProjectDeploysItselfSaysSo() throws Exception {
        Self off = self("off", true);
        GITHUB.commit(off.key(), "main", "README.md", "# changed\n");

        JsonNode res = steer("orange_deploy_now", Json.mapper().createObjectNode());

        assertThat(McpTestClient.failed(res)).as(res.toString()).isTrue();
        assertThat(McpTestClient.text(res)).contains("self-deploy").contains("off");
        assertThat(rows(off)).extracting(Deploy::status).containsOnly(Deploy.LAPTOP);
    }

    @Test
    void deployNowOnAutoWithAGuardChangeAsks() throws Exception {
        Self s = self("auto", true);
        String head = GITHUB.commit(s.key(), "main", "deploy/README.md", "# changed\n");

        JsonNode res = steer("orange_deploy_now", Json.mapper().createObjectNode());

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        JsonNode out = Json.mapper().readTree(McpTestClient.text(res));
        assertThat(out.path("status").asText()).isEqualTo(Deploy.ASKING);
        assertThat(out.path("reason").asText()).isEqualTo("guard");
        assertThat(out.path("head").asText()).isEqualTo(head);
        assertThat(openItems(s)).singleElement().satisfies(i ->
                assertThat(out.path("attention_id").asText()).isEqualTo(i.id().toString()));
        assertThat(out.path("hint").asText()).contains("orange_attention");

        JsonNode again = Json.mapper().readTree(McpTestClient.text(
                steer("orange_deploy_now", Json.mapper().createObjectNode())));
        assertThat(again.path("id").asText()).as("the same deploy").isEqualTo(out.path("id").asText());
        assertThat(rows(s)).extracting(Deploy::status).containsExactlyInAnyOrder(Deploy.LAPTOP, Deploy.ASKING);
    }

    @Test
    void deployNowOfTheDeployedHeadHasNothingToDo() throws Exception {
        Self s = self("auto", true);

        JsonNode res = steer("orange_deploy_now", Json.mapper().createObjectNode());

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        assertThat(Json.mapper().readTree(McpTestClient.text(res)).path("status").asText()).isEqualTo("deployed");
        assertThat(rows(s)).extracting(Deploy::status).containsOnly(Deploy.LAPTOP);
    }

    // ───────────── stopping a deploy (final review) ─────────────

    UUID rowAt(Project p, String head, String status, Duration ago) {
        return dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, p.id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, status).set(DEPLOYS.REASON, "auto")
                .set(DEPLOYS.UPDATED_AT, java.time.OffsetDateTime.now().minus(ago))
                .returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
    }

    Run queuedRun(RunKind kind, UUID deployId) {
        Run r = runs.queueDetached(kind, kind.dbValue(), 0,
                JSONB.valueOf("{\"deploy_id\":\"" + deployId + "\"}"));
        runIds.add(r.id());
        return r;
    }

    Optional<AttentionItem> stuckItem(UUID deployId) {
        return items.findByKey(AttentionItem.DEPLOY_STUCK + ":" + deployId);
    }

    void setSelfDeploy(Self s, String value) {
        space.setConvention(s.project().id(), null, "self-deploy", Json.mapper().valueToTree(value),
                SpaceService.Author.USER);
    }

    @Test
    void autoWithoutTheProjectsOwnRiskPathsAsksForEveryDeploy() throws Exception {
        // Only orange.routing.risk.paths and the global defaults: they do not guard orange's own deploy.
        Self s = self("auto", true, false);
        GITHUB.commit(s.key(), "main", "README.md", "# changed\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.ASKING);
        assertThat(d.reason()).isEqualTo("guard");
        assertThat(openItems(s)).singleElement().satisfies(i ->
                assertThat(i.body()).contains("no risk-paths set: every deploy asks until they are (guard)"));

        // Its own risk-paths in force: the next head goes by the rule.
        space.setConvention(s.project().id(), null, "risk-paths", Json.mapper().readTree("[\"deploy/**\"]"),
                SpaceService.Author.USER);
        GITHUB.commit(s.key(), "main", "b.txt", "b\n");
        Deploy next = service.check(s.project().id()).orElseThrow();
        assertThat(next.status()).isEqualTo(Deploy.APPROVED);
        assertThat(next.reason()).isEqualTo("auto");
    }

    @Test
    void turningSelfDeployOffDropsEveryDeployNotYetWithTheSupervisor() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asking = service.check(s.project().id()).orElseThrow();
        AttentionItem item = openItems(s).getFirst();
        UUID approved = row(s.project(), sha(10), Deploy.APPROVED, null);
        UUID draining = row(s.project(), sha(11), Deploy.DRAINING, null);
        Run verify = queuedRun(RunKind.VERIFY, draining);
        Run build = queuedRun(RunKind.DEPLOY_BUILD, draining);
        assertThat(hold.set(draining)).isTrue();
        try {
            // Under off the user's approve of the asking one is refused, and says why.
            setSelfDeploy(s, "off");
            assertThatThrownBy(() -> attention.resolve(item.id(), "approve", "user"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("self-deploy is off");
            assertThat(fresh(asking).status()).isEqualTo(Deploy.ASKING);

            service.sweep();

            assertThat(fresh(asking).status()).isEqualTo(Deploy.DROPPED);
            assertThat(fresh(asking).note()).isEqualTo(DeployService.OFF_NOTE);
            assertThat(items.findById(item.id()).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
            assertThat(deploys.findById(approved).orElseThrow().status()).isEqualTo(Deploy.DROPPED);
            assertThat(deploys.findById(draining).orElseThrow())
                    .satisfies(d -> assertThat(d.status()).isEqualTo(Deploy.DROPPED))
                    .satisfies(d -> assertThat(d.note()).isEqualTo(DeployService.OFF_NOTE));
            assertThat(runs.findById(verify.id()).orElseThrow().status()).isEqualTo(com.ai.orange.run.RunStatus.CANCELLED);
            assertThat(runs.findById(build.id()).orElseThrow().status()).isEqualTo(com.ai.orange.run.RunStatus.CANCELLED);
            assertThat(hold.stored()).as("its hold lifted").isEmpty();

            // A deploying one is root's: off cannot stop it, and orange_set says so.
            UUID deploying = row(s.project(), sha(12), Deploy.DEPLOYING, null);
            service.sweep();
            assertThat(deploys.findById(deploying).orElseThrow().status()).isEqualTo(Deploy.DEPLOYING);
            ObjectNode args = Json.mapper().createObjectNode().put("project", s.project().name())
                    .put("key", "self-deploy").put("value", "off");
            JsonNode res = steer("orange_set", args);
            assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
            assertThat(Json.mapper().readTree(McpTestClient.text(res)).path("deploys").asText())
                    .contains("is deploying and cannot be stopped");
        } finally {
            dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        }
    }

    @Test
    void orangeSetOffDropsAtOnceAndAdvanceDropsUnderOff() throws Exception {
        Self s = self("auto", true);
        UUID building = row(s.project(), sha(20), Deploy.BUILDING, null);
        ObjectNode args = Json.mapper().createObjectNode().put("project", s.project().name())
                .put("key", "self-deploy").put("value", "off");

        JsonNode res = steer("orange_set", args);

        assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
        assertThat(Json.mapper().readTree(McpTestClient.text(res)).path("deploys").asText())
                .contains("dropped 1 deploy").contains("(building)");
        assertThat(deploys.findById(building).orElseThrow().status()).isEqualTo(Deploy.DROPPED);

        // An approved row that turns up under off (written before the switch) is dropped by its next advance.
        UUID approved = row(s.project(), sha(21), Deploy.APPROVED, null);
        STEP.set("build");
        service.advance(approved);
        assertThat(deploys.findById(approved).orElseThrow())
                .satisfies(d -> assertThat(d.status()).isEqualTo(Deploy.DROPPED))
                .satisfies(d -> assertThat(d.note()).isEqualTo(DeployService.OFF_NOTE));
    }

    @Test
    void aReadyDeployNobodyTakesFilesAStuckItemAndResumeDropsIt() throws Exception {
        Self s = self("auto", true);
        UUID fresh = rowAt(s.project(), sha(30), Deploy.READY, Duration.ofMinutes(1));
        drain.sweep();
        assertThat(stuckItem(fresh)).as("not yet: ready for a minute").isEmpty();
        assertThat(service.resume().dropped()).as("a fresh ready deploy is the supervisor's next tick's").isEmpty();
        assertThat(deploys.findById(fresh).orElseThrow().status()).isEqualTo(Deploy.READY);
        dsl.deleteFrom(DEPLOYS).where(DEPLOYS.ID.eq(fresh)).execute();

        UUID ready = rowAt(s.project(), sha(31), Deploy.READY, Duration.ofMinutes(6));
        assertThat(hold.set(ready)).isTrue();
        try {
            drain.sweep();
            drain.sweep();

            assertThat(stuckItem(ready)).hasValueSatisfying(i -> {
                assertThat(i.urgency()).isEqualTo(AttentionItem.URGENT);
                assertThat(i.status()).isEqualTo(AttentionItem.OPEN);
                assertThat(i.body()).contains("orange-deployer.timer").contains("/var/log/orange/deploys.log")
                        .contains("orange_resume drops this deploy");
            });
            assertThat(items.findUnresolved(List.of(AttentionItem.DEPLOY_STUCK)).stream()
                    .filter(i -> i.dedupeKey().endsWith(ready.toString()))).as("one item").hasSize(1);

            JsonNode res = steer("orange_resume", Json.mapper().createObjectNode());

            assertThat(McpTestClient.failed(res)).as(res.toString()).isFalse();
            assertThat(Json.mapper().readTree(McpTestClient.text(res)).path("deploys").asText())
                    .contains("was ready and is dropped");
            assertThat(deploys.findById(ready).orElseThrow())
                    .satisfies(d -> assertThat(d.status()).isEqualTo(Deploy.DROPPED))
                    .satisfies(d -> assertThat(d.note()).isEqualTo(DeployService.RESUME_NOTE));
            assertThat(hold.stored()).isEmpty();
            assertThat(stuckItem(ready).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
        } finally {
            dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        }
    }

    @Test
    void aLongDeployingDeployFilesAStuckItemThatResumeLeavesAlone() throws Exception {
        Self s = self("auto", true);
        UUID recent = rowAt(s.project(), sha(40), Deploy.DEPLOYING, Duration.ofMinutes(10));
        assertThat(service.checkStuck()).isZero();
        assertThat(stuckItem(recent)).isEmpty();
        dsl.deleteFrom(DEPLOYS).where(DEPLOYS.ID.eq(recent)).execute();

        UUID deploying = rowAt(s.project(), sha(41), Deploy.DEPLOYING, Duration.ofMinutes(71));
        assertThat(service.checkStuck()).isEqualTo(1);
        assertThat(stuckItem(deploying)).hasValueSatisfying(i -> assertThat(i.body())
                .contains("orange_resume does not touch a deploying deploy"));

        DeployService.Resumed resumed = service.resume();

        assertThat(resumed.dropped()).isEmpty();
        assertThat(resumed.words()).contains("is deploying: orange_resume does not touch it");
        assertThat(deploys.findById(deploying).orElseThrow().status()).isEqualTo(Deploy.DEPLOYING);

        // Once the supervisor moves it on, the item is resolved.
        dsl.update(DEPLOYS).set(DEPLOYS.STATUS, Deploy.HEALTHY).where(DEPLOYS.ID.eq(deploying)).execute();
        service.checkStuck();
        assertThat(stuckItem(deploying).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
    }

    /** {@code orange.deploy.enabled} false, with the ticks on (the test settings turn them off). */
    DeployProperties disabledProps() {
        return new DeployProperties(false, deployProps.poll(), deployProps.deployedFile(), deployProps.buildMemory(),
                deployProps.releasesDir(), deployProps.drainMax(), true, deployProps.readyStuckAfter(),
                deployProps.deployingStuckAfter());
    }

    @Test
    void aDisabledOrangeDeployDropsEveryDeployUpToReady() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asking = service.check(s.project().id()).orElseThrow();
        UUID approved = row(s.project(), sha(50), Deploy.APPROVED, null);
        UUID draining = row(s.project(), sha(51), Deploy.DRAINING, null);
        assertThat(hold.set(draining)).isTrue();
        try {
            DeployDrain disabled = drain.with(disabledProps());

            disabled.tick();

            assertThat(fresh(asking).status()).isEqualTo(Deploy.DROPPED);
            assertThat(fresh(asking).note()).isEqualTo(DeployService.DISABLED_NOTE);
            assertThat(deploys.findById(approved).orElseThrow().status()).isEqualTo(Deploy.DROPPED);
            assertThat(deploys.findById(draining).orElseThrow().note()).isEqualTo(DeployService.DISABLED_NOTE);
            assertThat(hold.stored()).isEmpty();
            assertThat(openItems(s)).isEmpty();

            // At start the same; a deploying one is the supervisor's and stays.
            UUID deploying = row(s.project(), sha(52), Deploy.DEPLOYING, null);
            disabled.onStart();
            assertThat(deploys.findById(deploying).orElseThrow().status()).isEqualTo(Deploy.DEPLOYING);
        } finally {
            dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        }
    }

    /** A DeployService over {@link #disabledProps()}: what orange is with {@code orange.deploy.enabled} false. */
    @Autowired com.ai.orange.project.ProjectRepository projectRows;
    @Autowired com.ai.orange.project.WorkConventions work;
    @Autowired com.ai.orange.routing.RiskPaths riskPaths;
    @Autowired org.springframework.beans.factory.ObjectProvider<DeployStep> steps;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    DeployService disabledService() {
        return new DeployService(deploys, disabledProps(), projectRows, projects, work, mirrors, riskPaths, attention,
                items, runs, steps, hold, txManager);
    }

    @Test
    void aDisabledOrangeDeployRefusesToDeployAndStillFilesAStuckDeploying() throws Exception {
        Self s = self("auto", true);
        GITHUB.commit(s.key(), "main", MIGRATION, "create table x();\n");
        Deploy asked = service.check(s.project().id()).orElseThrow();
        DeployService off = disabledService();

        assertThatThrownBy(off::deployNow).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("orange.deploy.enabled is false");
        AttentionItem item = openItems(s).getFirst();
        assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                .executeWithoutResult(t -> off.onResolve(item, "approve"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("orange.deploy.enabled is false");
        assertThat(fresh(asked).status()).isEqualTo(Deploy.ASKING);

        UUID deploying = rowAt(s.project(), sha(70), Deploy.DEPLOYING, Duration.ofMinutes(71));
        drain.with(disabledProps()).tick();
        assertThat(deploys.findById(deploying).orElseThrow().status()).isEqualTo(Deploy.DEPLOYING);
        assertThat(stuckItem(deploying)).as("a deploying one that never ends is still told").isPresent();
    }

    @Test
    void aDisabledOrangeDeployDropsAReadyDeployAtStart() throws Exception {
        Self s = self("auto", true);
        UUID ready = row(s.project(), sha(60), Deploy.READY, null);
        assertThat(hold.set(ready)).isTrue();
        try {
            drain.with(disabledProps()).onStart();

            assertThat(deploys.findById(ready).orElseThrow())
                    .satisfies(d -> assertThat(d.status()).isEqualTo(Deploy.DROPPED))
                    .satisfies(d -> assertThat(d.note()).isEqualTo(DeployService.DISABLED_NOTE));
            assertThat(hold.stored()).isEmpty();
        } finally {
            dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        }
    }

    private String url() {
        return "http://127.0.0.1:" + port + SteeringMcpConfig.PATH;
    }
}
