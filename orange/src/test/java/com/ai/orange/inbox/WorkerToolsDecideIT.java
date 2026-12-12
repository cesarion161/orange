package com.ai.orange.inbox;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.McpTestClient;
import com.ai.orange.mcp.RunTokens;
import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunOutcome;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code decide} run (inbox spec §6): its one tool on {@code /mcp/worker}, and a run of it with
 * the fake {@code claude}, for a plan and for a stuck task.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class WorkerToolsDecideIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("decide-it-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
    }

    @LocalServerPort int port;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runProps;
    @Autowired WorkerRunner runner;
    @Autowired PlanRepository plans;
    @Autowired ProjectRepository projects;
    @Autowired TaskService taskService;
    @Autowired DSLContext dsl;

    @BeforeEach
    void clean() {
        dsl.deleteFrom(RUNS).where(RUNS.KIND.eq(RunKind.DECIDE.dbValue())).execute();
    }

    // ─────────────────────────── the tool ───────────────────────────

    @Test
    void aDecideRunSeesOnlyDecideItem() throws Exception {
        String token = RunTokens.newToken();
        decideRun(token);
        McpTestClient client = client(token);
        assertThat(client.listTools()).containsExactly("decide_item");
    }

    @Test
    void oneCallOnly() throws Exception {
        String token = RunTokens.newToken();
        Run run = decideRun(token);
        McpTestClient client = client(token);

        JsonNode first = client.callTool("decide_item", args("answer", "approve", 0.9));
        assertThat(McpTestClient.failed(first)).as(first.toString()).isFalse();
        JsonNode second = client.callTool("decide_item", args("escalate", "", 0.2));

        assertThat(McpTestClient.failed(second)).isTrue();
        assertThat(McpTestClient.text(second)).contains("already");
        assertThat(decision(run)).isEqualTo(new RunOutcome.Decision("answer", "approve", 0.9, "It fits the goals."));
    }

    @Test
    void answerNeedsText() throws Exception {
        String token = RunTokens.newToken();
        Run run = decideRun(token);
        McpTestClient client = client(token);

        JsonNode blank = client.callTool("decide_item", args("answer", "  ", 0.9));
        assertThat(McpTestClient.failed(blank)).isTrue();
        ObjectNode missing = args("answer", "x", 0.9);
        missing.remove("answer");
        assertThat(McpTestClient.failed(client.callTool("decide_item", missing))).isTrue();
        assertThat(McpTestClient.failed(client.callTool("decide_item", args("maybe", "x", 0.9)))).isTrue();
        assertThat(runs.findById(run.id()).orElseThrow().outcome()).as("nothing recorded").isNull();

        // An escalation needs no answer, and may carry orange's own.
        JsonNode escalate = client.callTool("decide_item", args("escalate", "", 0.3));
        assertThat(McpTestClient.failed(escalate)).as(escalate.toString()).isFalse();
        assertThat(decision(run)).isEqualTo(new RunOutcome.Decision("escalate", null, 0.3, "It fits the goals."));
    }

    @Test
    void confidenceIsClamped() throws Exception {
        String high = RunTokens.newToken();
        Run over = decideRun(high);
        client(high).callTool("decide_item", args("answer", "approve", 1.7));
        assertThat(((RunOutcome.Decision) outcome(over)).confidence()).isEqualTo(1.0);

        String low = RunTokens.newToken();
        Run under = decideRun(low);
        client(low).callTool("decide_item", args("answer", "approve", -0.4));
        assertThat(((RunOutcome.Decision) outcome(under)).confidence()).isEqualTo(0.0);

        String none = RunTokens.newToken();
        Run missing = decideRun(none);
        ObjectNode a = args("answer", "approve", 0);
        a.remove("confidence");
        assertThat(McpTestClient.failed(client(none).callTool("decide_item", a))).as("no confidence is refused").isTrue();
        assertThat(runs.findById(missing.id()).orElseThrow().outcome()).isNull();
    }

    @Test
    void decideItemBelongsToDecideRunsOnly() throws Exception {
        String token = RunTokens.newToken();
        Run brief = runs.insertRunning(RunKind.BRIEF, "brief", null, "w", Duration.ofMinutes(5), JSONB.valueOf("{}"));
        route(brief, token);
        JsonNode result = client(token).callTool("decide_item", args("answer", "approve", 0.9));
        assertThat(McpTestClient.failed(result)).isTrue();
        assertThat(runs.findById(brief.id()).orElseThrow().outcome()).isNull();
    }

    // ─────────────────────────── the run ───────────────────────────

    @Test
    void aPlanIsDecidedInAnEmptyDirectoryWithNoTask() throws Exception {
        Plan plan = plan("Add a checkout page");
        Run queued = DecideInput.plan(plan.id()).queue(runs);
        assertThat(queued.taskId()).isNull();
        assertThat(queued.role()).isEqualTo("decide");

        Run run = runQueued();

        Run done = runs.findById(run.id()).orElseThrow();
        assertThat(done.status()).as(String.valueOf(done.error())).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(decision(done)).isEqualTo(new RunOutcome.Decision("answer", "approve", 0.9,
                "The plan fits the project's goals."));
        assertThat(done.tier()).isEqualTo("small");
        assertThat(done.effort()).isEqualTo("low");
        String prompt = prompt(run);
        assertThat(prompt).contains("Add a checkout page");
        Path cwd = RUN_ROOT.resolve(run.id().toString()).resolve("empty");
        assertThat(cwd).isEmptyDirectory();
        JsonNode args = Json.mapper().readTree(Files.readString(configDir(run).resolve("fake-args.json")));
        assertThat(args.toString()).contains("mcp__orange__decide_item").contains("dontAsk");
    }

    @Test
    void aStuckTaskIsDecidedThroughItsInputNotItsTaskId() throws Exception {
        UUID task = taskService.createGraph(List.of(new TaskDef("t-" + UUID.randomUUID(), "Fix login",
                "The login breaks.", "implementer", null, null)), List.of()).get(0).id();
        Run queued = DecideInput.task(task).queue(runs);
        assertThat(queued.taskId()).isNull();
        assertThat(DecideInput.of(queued)).contains(DecideInput.task(task));

        Run run = runQueued();

        assertThat(decision(runs.findById(run.id()).orElseThrow()))
                .isEqualTo(new RunOutcome.Decision("answer", "retry with smaller steps", 0.9,
                        "A smaller step avoids what failed."));
        assertThat(prompt(run)).contains("Fix login");
    }

    @Test
    void fakeScenariosEscalateAndAnswerUnsure() throws Exception {
        DecideInput.plan(plan("Rewrite billing [[fake:decide-escalate]]").id()).queue(runs);
        Run escalated = runQueued();
        RunOutcome.Decision e = decision(runs.findById(escalated.id()).orElseThrow());
        assertThat(e.verdict()).isEqualTo("escalate");

        DecideInput.plan(plan("Rename a field [[fake:plan-ask]] [[fake:decide-low]]").id()).queue(runs);
        Run unsure = runQueued();
        RunOutcome.Decision low = decision(runs.findById(unsure.id()).orElseThrow());
        assertThat(low.verdict()).isEqualTo("answer");
        assertThat(low.confidence()).isEqualTo(0.3);
    }

    @Test
    void aDecisionAboutNothingFailsToPrepare() {
        new DecideInput(DecideInput.PLAN, UUID.randomUUID()).queue(runs);
        Run run = runQueued();
        Run done = runs.findById(run.id()).orElseThrow();
        assertThat(done.status()).isEqualTo(RunStatus.FAILED);
        assertThat(done.error()).isEqualTo("workspace_failed");
    }

    // ─────────────────────────── helpers ───────────────────────────

    private Run runQueued() {
        Run run = runs.claimNext(RunKind.DECIDE, runProps.workerId(), runProps.leaseTtl()).orElseThrow();
        runner.execute(run);
        return run;
    }

    private Plan plan(String request) {
        Project p = projects.insert("decide-" + UUID.randomUUID().toString().substring(0, 8), Project.ACTIVE, null);
        Plan plan = plans.insert(p.id(), request, null, null, null);
        plans.finishPlanning(plan.id(), Plan.DECIDING, true, "the planner asks first",
                JSONB.valueOf("{\"tasks\":[{\"key\":\"a\",\"title\":\"Build it\"}],\"edges\":[],"
                        + "\"ask_first\":true,\"reason\":\"Two ways to do it.\"}"), null, null, null, null);
        return plans.findById(plan.id()).orElseThrow();
    }

    private Run decideRun(String token) {
        Run run = runs.insertRunning(RunKind.DECIDE, "decide", null, "w", Duration.ofMinutes(5),
                DecideInput.plan(UUID.randomUUID()).toJsonb());
        route(run, token);
        return run;
    }

    private void route(Run run, String token) {
        runs.recordRoute(run.id(), "small", "claude-haiku-5-5", "low", "claude-code", "subscription",
                new BigDecimal("1"), null, RunTokens.hash(token), null);
    }

    private McpTestClient client(String token) throws Exception {
        McpTestClient client = new McpTestClient("http://127.0.0.1:" + port + "/mcp/worker", token);
        client.initialize();
        return client;
    }

    private static ObjectNode args(String verdict, String answer, double confidence) {
        return Json.mapper().createObjectNode().put("verdict", verdict).put("answer", answer)
                .put("confidence", confidence).put("rationale", "It fits the goals.");
    }

    private RunOutcome outcome(Run run) {
        return RunOutcome.parse(runs.findById(run.id()).orElseThrow().outcome()).orElseThrow();
    }

    private RunOutcome.Decision decision(Run run) {
        return (RunOutcome.Decision) RunOutcome.parse(runs.findById(run.id()).orElseThrow().outcome()).orElseThrow();
    }

    private static Path configDir(Run run) {
        return RUN_ROOT.resolve(run.id().toString()).resolve("claude-config");
    }

    private static String prompt(Run run) throws Exception {
        return Files.readString(configDir(run).resolve("fake-prompt.txt"));
    }
}
