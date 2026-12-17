package com.ai.orange.inbox;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.EVIDENCE_TRIALS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SETTINGS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static com.ai.orange.run.RunTestSupport.runningTask;
import static com.ai.orange.run.RunTestSupport.start;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.evidence.EvidenceTrial;
import com.ai.orange.evidence.EvidenceTrialRepository;
import com.ai.orange.evidence.TrialFinished;
import com.ai.orange.json.Json;
import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanGraphService;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.routing.RoutingProperties;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.TaskReactor;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskEventRepository;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskService;
import com.ai.orange.task.TaskStatus;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * orange decides its own inbox (inbox spec §5.1, §5.3, §5.6, §6, §12.1): a plan whose planner asks first
 * and a stuck task go to a {@code decide} run with the fake {@code claude}; orange acts on a confident
 * answer and files the item, with its answer proposed, otherwise. The run loop is off: each test runs the
 * decide run it expects itself.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class InboxDecisionsIT {

    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("inbox-gh-"));
    static final Path RUNS_ROOT = RunTestSupport.tempDir("inbox-runs-");
    static final Path PLANS = RunTestSupport.tempDir("inbox-plans-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RUNS_ROOT, RunTestSupport.baseRepo(), RunTestSupport.tempDir("inbox-wt-"));
        r.add("orange.planner.output-root", PLANS::toString);
        r.add("orange.repos.root", () -> RunTestSupport.tempDir("inbox-mirrors-").toString());
        r.add("orange.repos.github-url", GITHUB::url);
        // The test default is 0 (stuck tasks file at once); here orange may unstick a task once.
        r.add("orange.inbox.unstick-max", () -> "1");
    }

    @Autowired InboxDecisions decisions;
    @Autowired PlanService planService;
    @Autowired PlanRepository plans;
    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired AttentionRepository items;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runProps;
    @Autowired WorkerRunner runner;
    @Autowired TaskService taskService;
    @Autowired TaskRepository tasks;
    @Autowired TaskEventRepository taskEvents;
    @Autowired SchedulerPause pause;
    @Autowired DeployHold hold;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired DSLContext dsl;
    @Autowired TransactionTemplate tx;
    @MockitoSpyBean PlanGraphService graph;
    @Autowired SpaceRepository spaceItems;
    @Autowired AttentionService attention;
    @Autowired EvidenceTrialRepository trials;
    @Autowired RepoRepository repos;
    @Autowired TaskReactor reactor;
    @Autowired RoutingProperties routing;

    @BeforeEach
    void clean() {
        pause.resume();
        // Decide runs other test classes left queued would be claimed before this test's own.
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.CANCELLED.dbValue()).set(RUNS.FINISHED_AT, OffsetDateTime.now())
                .where(RUNS.KIND.eq(RunKind.DECIDE.dbValue()).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue())))
                .execute();
    }

    @AfterEach
    void resume() {
        pause.resume();
        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        dsl.deleteFrom(DEPLOYS).where(DEPLOYS.HEAD_SHA.eq(HELD_HEAD)).execute();
        decisions.forgetHold();
    }

    static final String HELD_HEAD = "9".repeat(40);

    /** A deploy that drains, holding new work; {@link #resume} lifts it. */
    void holdForADeploy() {
        UUID id = dsl.insertInto(DEPLOYS).set(DEPLOYS.HEAD_SHA, HELD_HEAD).set(DEPLOYS.STATUS, "draining")
                .set(DEPLOYS.REASON, "auto").returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
        hold.set(id);
    }

    // ─────────────────────────── a deploy hold is not a pause ───────────────────────────

    @Test
    void aDeployHoldQueuesTheStuckTasksDecideRunAndFilesNothing() {
        holdForADeploy();
        Task task = runningTask(taskService, tasks, "[[fake:report-blocked]]");
        implement(task);

        assertThat(status(task)).isEqualTo(TaskStatus.NEEDS_HUMAN);
        Run queued = queuedDecide().orElseThrow();
        assertThat(itemsOf(task)).as("the decide run waits in the queue; no item").isEmpty();

        backdate(queued);
        decisions.sweep();
        assertThat(itemsOf(task)).as("the time a deploy takes is not given up").isEmpty();
        assertThat(runs.findById(queued.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
    }

    @Test
    void aDecideRunQueuedThroughAHoldGetsItsGraceFromTheLift() throws Exception {
        Plan plan = decidingPlan(project(true), "the planner asks first", false);
        Run run = DecideInput.plan(plan.id()).queue(runs);
        holdForADeploy();
        backdate(run);

        decisions.sweep();
        assertThat(fresh(plan).status()).as("held: it waits").isEqualTo(Plan.DECIDING);

        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        decisions.sweep();
        assertThat(fresh(plan).status()).as("queued before the lift, counted from it").isEqualTo(Plan.DECIDING);
        assertThat(items.findByKey("plan_approval:" + plan.id())).isEmpty();
        assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
    }

    @Test
    void aDeployHoldLetsOrangeDecideAPlanLater() throws Exception {
        Project p = project(false);
        Plan plan = decidingPlan(p, InboxDecisions.WAITING_FOR_TRIAL, false);
        space.setConvention(p.id(), null, "evidence", Json.mapper().readTree("[\"sh test.sh\"]"),
                SpaceService.Author.ORANGE);
        holdForADeploy();

        publisher.publishEvent(new TrialFinished(p.id(), true));

        assertThat(fresh(plan).status()).as("not asked: orange decides it once the hold is over")
                .isEqualTo(Plan.DECIDING);
        assertThat(items.findByKey("plan_approval:" + plan.id())).isEmpty();
        assertThat(decisions.decideQueued(plan.id())).isTrue();

        decisions.sweep();
        planService.failLeftovers();
        assertThat(fresh(plan).status()).as("a queued decide run survives the sweep and the restart")
                .isEqualTo(Plan.DECIDING);
        assertThat(items.findByKey("plan_approval:" + plan.id())).isEmpty();
    }

    @Test
    void aDeployHoldKeepsTheRetryOfAFailedPlan() throws Exception {
        Project p = project(true);
        OffsetDateTime before = OffsetDateTime.now();
        Plan first = planService.start(p.name(), "Build it. [[fake:error-slow]]", null);
        // Held once its planner runs (a planner that has not started yet waits for the hold itself).
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!dsl.fetchExists(RUNS, RUNS.KIND.eq(RunKind.PLAN.dbValue()).and(RUNS.STARTED_AT.ge(before)))
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        holdForADeploy();

        assertThat(settled(first).status()).isEqualTo(Plan.FAILED);
        assertThat(items.findByKey("plan_failed:" + first.id())).as("retried, not filed").isEmpty();
        await("the retry is made", () -> plans.findRecent(p.id(), 10).size() == 2);
        Plan retry = plans.findRecent(p.id(), 10).getFirst();
        Thread.sleep(500);
        assertThat(fresh(retry).status()).as("the retry waits for the hold").isEqualTo(Plan.PLANNING);

        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        await("the retry runs once the hold is lifted", () -> Plan.FAILED.equals(fresh(retry).status()));
        assertThat(items.findByKey("plan_failed:" + retry.id())).isPresent();
    }

    // ─────────────────────────── plans ───────────────────────────

    @Test
    void askFirstPlanIsApprovedByOrangeAndDispatches() throws Exception {
        Project p = project(true);
        Plan deciding = settled(planService.start(p.name(), "Build it. [[fake:plan-ask]]", null));
        assertThat(deciding.status()).isEqualTo(Plan.DECIDING);
        assertThat(items.findByKey("plan_approval:" + deciding.id())).as("no item while orange decides").isEmpty();

        runDecide();

        Plan done = fresh(deciding);
        assertThat(done.status()).isEqualTo(Plan.DISPATCHED);
        AttentionItem item = items.findByKey("plan_approval:" + done.id()).orElseThrow();
        assertThat(item.status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(item.resolvedBy()).isEqualTo("orange");
        assertThat(item.resolution()).isEqualTo("approve");
        assertThat(item.rationale()).isEqualTo("The plan fits the project's goals.");
        assertThat(dsl.fetchCount(TASKS, TASKS.PLAN_ID.eq(done.id()))).isEqualTo(3);
    }

    @Test
    void escalatedPlanAsksWithOrangesAnswer() throws Exception {
        Project p = project(true);
        Plan deciding = settled(planService.start(p.name(), "Build it. [[fake:plan-ask]] [[fake:decide-escalate]]",
                null));

        runDecide();

        Plan asking = fresh(deciding);
        assertThat(asking.status()).isEqualTo(Plan.ASKING);
        AttentionItem item = items.findByKey("plan_approval:" + asking.id()).orElseThrow();
        assertThat(item.status()).isEqualTo(AttentionItem.OPEN);
        assertThat(item.urgency()).isEqualTo(AttentionItem.URGENT);
        assertThat(item.proposedAnswer()).isEqualTo("Probably approve.");
        assertThat(item.body()).contains("orange's view").contains("Probably approve.");
        assertThat(asking.attentionId()).isEqualTo(item.id());
    }

    @Test
    void anUnsureAnswerAsksWithIt() throws Exception {
        Project p = project(true);
        Plan deciding = settled(planService.start(p.name(), "Build it. [[fake:plan-ask]] [[fake:decide-low]]", null));

        runDecide();

        assertThat(fresh(deciding).status()).isEqualTo(Plan.ASKING);
        AttentionItem item = items.findByKey("plan_approval:" + deciding.id()).orElseThrow();
        assertThat(item.proposedAnswer()).isEqualTo("approve");
        assertThat(item.body()).contains("0.3");
    }

    @Test
    void restartFilesADecidingPlan() throws Exception {
        Plan left = decidingPlan(project(true), "the planner asks first", false);

        planService.failLeftovers();

        Plan asking = fresh(left);
        assertThat(asking.status()).isEqualTo(Plan.ASKING);
        assertThat(asking.reason()).isEqualTo("the planner asks first");
        assertThat(items.findByKey("plan_approval:" + left.id()).orElseThrow().status()).isEqualTo(AttentionItem.OPEN);
    }

    @Test
    void graceFilesWhenTheRunNeverEnds() throws Exception {
        Plan plan = decidingPlan(project(true), "the planner asks first", false);
        Run run = DecideInput.plan(plan.id()).queue(runs);

        decisions.sweep();
        assertThat(fresh(plan).status()).as("within the grace").isEqualTo(Plan.DECIDING);

        backdate(run);
        decisions.sweep();

        assertThat(fresh(plan).status()).isEqualTo(Plan.ASKING);
        assertThat(items.findByKey("plan_approval:" + plan.id())).isPresent();
        assertThat(runs.findById(run.id()).orElseThrow().status()).as("the late run is called off")
                .isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void aPausedSchedulerFilesAtOnce() throws Exception {
        Plan plan = decidingPlan(project(true), "the planner asks first", false);
        DecideInput.plan(plan.id()).queue(runs);
        pause.pause("test", null);

        decisions.sweep();

        assertThat(fresh(plan).status()).isEqualTo(Plan.ASKING);
    }

    @Test
    void trialEndRedecidesWaitingPlans() throws Exception {
        Project passing = project(false);
        Plan waits = decidingPlan(passing, InboxDecisions.WAITING_FOR_TRIAL, true);
        space.setConvention(passing.id(), null, "evidence", Json.mapper().readTree("[\"sh test.sh\"]"),
                SpaceService.Author.ORANGE);
        publisher.publishEvent(new TrialFinished(passing.id(), true));
        assertThat(fresh(waits).status()).isEqualTo(Plan.DISPATCHED);

        Project failing = project(false);
        Plan asks = decidingPlan(failing, InboxDecisions.WAITING_FOR_TRIAL, true);
        publisher.publishEvent(new TrialFinished(failing.id(), false));
        Plan asked = fresh(asks);
        assertThat(asked.status()).isEqualTo(Plan.ASKING);
        assertThat(asked.reason()).isEqualTo("no tests in force yet");
        assertThat(items.findByKey("plan_approval:" + asks.id())).isPresent();
    }

    /**
     * A trial that never ends does not hold a plan for good: once its run has run longer than the verify
     * timeout plus the grace, the plan asks. A run still queued (behind task verifies) never makes it ask.
     */
    @Test
    void aPlanAsksOnlyWhenItsTrialRunRanTooLong() throws Exception {
        Project p = project(false);
        Run trialRun = runs.queueDetached(RunKind.EVIDENCE_TRIAL, "verify", 50, JSONB.valueOf("{}"));
        EvidenceTrial trial = trials.insert(p.id(), repos.ofProject(p.id()).getFirst().id(), "0".repeat(40),
                List.of("sh test.sh"), trialRun.id(), null).orElseThrow();
        try {
            Plan plan = decidingPlan(p, InboxDecisions.WAITING_FOR_TRIAL, true);
            backdatePlan(plan, 120);

            // Queued for two hours, the plan waiting as long: queued is never too long.
            dsl.update(RUNS).set(RUNS.QUEUED_AT, OffsetDateTime.now().minusHours(2)).where(RUNS.ID.eq(trialRun.id()))
                    .execute();
            decisions.sweep();
            assertThat(fresh(plan).status()).as("the trial run is still queued").isEqualTo(Plan.DECIDING);

            // Running, but within the verify timeout (30m) plus decide-grace (5m).
            dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                    .set(RUNS.STARTED_AT, OffsetDateTime.now().minusMinutes(20)).where(RUNS.ID.eq(trialRun.id()))
                    .execute();
            decisions.sweep();
            assertThat(fresh(plan).status()).as("within the limit").isEqualTo(Plan.DECIDING);

            // Started longer ago than the limit.
            dsl.update(RUNS).set(RUNS.STARTED_AT, OffsetDateTime.now().minusMinutes(36))
                    .where(RUNS.ID.eq(trialRun.id())).execute();
            decisions.sweep();

            assertThat(fresh(plan).status()).isEqualTo(Plan.ASKING);
            AttentionItem item = items.findByKey("plan_approval:" + plan.id()).orElseThrow();
            assertThat(item.body()).contains("orange waited too long for the evidence trial");
        } finally {
            dsl.update(RUNS).set(RUNS.STATUS, RunStatus.CANCELLED.dbValue()).set(RUNS.FINISHED_AT, OffsetDateTime.now())
                    .where(RUNS.ID.eq(trialRun.id())).execute();
            dsl.deleteFrom(EVIDENCE_TRIALS).where(EVIDENCE_TRIALS.ID.eq(trial.id())).execute();
        }
    }

    @Test
    void tooLongCountsOnlyARunningTrialRunFromItsStart() {
        OffsetDateTime now = OffsetDateTime.now();
        Duration limit = Duration.ofMinutes(35);
        assertThat(InboxDecisions.tooLong(RunStatus.QUEUED, null, limit, now)).isFalse();
        assertThat(InboxDecisions.tooLong(RunStatus.RUNNING, now.minusMinutes(34), limit, now)).isFalse();
        assertThat(InboxDecisions.tooLong(RunStatus.RUNNING, now.minusMinutes(36), limit, now)).isTrue();
        assertThat(InboxDecisions.tooLong(RunStatus.RUNNING, null, limit, now)).isFalse();
    }

    /** Backdates when the plan began to wait; the trigger that touches updated_at is off for this update. */
    void backdatePlan(Plan plan, int minutes) {
        tx.executeWithoutResult(s -> {
            dsl.execute("SET LOCAL session_replication_role = replica");
            var t = com.ai.orange.db.jooq.Tables.PLANS;
            dsl.update(t).set(t.UPDATED_AT, OffsetDateTime.now().minusMinutes(minutes)).where(t.ID.eq(plan.id()))
                    .execute();
        });
    }

    /**
     * The real trial publishes its end from the afterCommit of its own transaction. The plan it wakes
     * decides in a transaction of its own: an ingest that fails half-way leaves no task behind and the
     * plan still waiting, never half-dispatched.
     */
    @Test
    void aTrialsEndDecidesInATransactionOfItsOwn() throws Exception {
        Project p = project(false);
        Plan plan = plans.insert(p.id(), "Build it.", null, null, null);
        plans.finishPlanning(plan.id(), Plan.DECIDING, null, InboxDecisions.WAITING_FOR_TRIAL,
                JSONB.valueOf("{\"tasks\":[{\"key\":\"a\",\"title\":\"Build it\"},{\"key\":\"b\",\"title\":"
                        + "\"Test it\"}],\"edges\":[],\"ask_first\":false}"), null, null, null, null);
        space.setConvention(p.id(), null, "evidence", Json.mapper().readTree("[\"sh test.sh\"]"),
                SpaceService.Author.ORANGE);
        // The ingest writes its tasks, then fails.
        org.mockito.Mockito.doAnswer(inv -> {
            inv.callRealMethod();
            throw new IllegalStateException("boom after the inserts");
        }).when(graph).ingest(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(plan.id()),
                org.mockito.ArgumentMatchers.any());
        tx.executeWithoutResult(s -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        publisher.publishEvent(new TrialFinished(p.id(), true));
                    }
                }));
        org.mockito.Mockito.reset(graph);

        assertThat(dsl.fetchCount(TASKS, TASKS.PLAN_ID.eq(plan.id()))).as("no half-dispatched plan").isZero();
        assertThat(fresh(plan).status()).isEqualTo(Plan.DECIDING);

        // Without the failure the same path dispatches, and it sticks.
        tx.executeWithoutResult(s -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        publisher.publishEvent(new TrialFinished(p.id(), true));
                    }
                }));
        assertThat(fresh(plan).status()).isEqualTo(Plan.DISPATCHED);
        assertThat(dsl.fetchCount(TASKS, TASKS.PLAN_ID.eq(plan.id()))).isEqualTo(2);
    }

    /**
     * orange never puts a planner's proposed commands in force: with none in force when it would act
     * (the user dropped them after the plan went to orange), its approve is filed for the user instead.
     */
    @Test
    void evidenceDroppedBeforeOrangeActsPutsNothingInForce() throws Exception {
        Project p = project(true);
        Plan deciding = settled(planService.start(p.name(), "Build it. [[fake:plan-ask]] [[fake:plan-evidence]]",
                null));
        assertThat(deciding.status()).isEqualTo(Plan.DECIDING);
        space.drop(spaceItems.activeConvention(p.id(), null, "evidence").orElseThrow().id());

        runDecide();

        assertThat(fresh(deciding).status()).isEqualTo(Plan.ASKING);
        assertThat(spaceItems.activeConvention(p.id(), null, "evidence")).isEmpty();
        assertThat(dsl.fetchCount(TASKS, TASKS.PLAN_ID.eq(deciding.id()))).isZero();
        AttentionItem item = items.findByKey("plan_approval:" + deciding.id()).orElseThrow();
        assertThat(item.status()).isEqualTo(AttentionItem.OPEN);
        assertThat(item.proposedAnswer()).isEqualTo("approve");
    }

    /** The last guard: an approve resolved as orange never puts proposed commands in force, whoever calls it. */
    @Test
    void orangesApproveNeverPutsProposedEvidenceInForce() throws Exception {
        Project p = project(false);
        Plan plan = plans.insert(p.id(), "Build it.", null, null, null);
        plans.finishPlanning(plan.id(), Plan.DECIDING, true, "the planner asks first",
                JSONB.valueOf("{\"tasks\":[{\"key\":\"a\",\"title\":\"Build it\"}],\"edges\":[],"
                        + "\"ask_first\":true,\"evidence\":[\"sh test.sh\"]}"), null, null, null, null);
        AttentionItem item = planService.askDeciding(plan.id(), null, null).orElseThrow();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> attention.resolve(item.id(), "approve", InboxDecisions.ORANGE, "fits"))
                .isInstanceOf(IllegalStateException.class);

        assertThat(spaceItems.activeConvention(p.id(), null, "evidence")).isEmpty();
        assertThat(fresh(plan).status()).isEqualTo(Plan.ASKING);
        assertThat(items.findById(item.id()).orElseThrow().status()).isEqualTo(AttentionItem.OPEN);
    }

    @Test
    void planFailedIsRetriedOnce() throws Exception {
        Project p = project(true);
        Plan first = settled(planService.start(p.name(), "Build it. [[fake:error]]", null));
        assertThat(first.status()).isEqualTo(Plan.FAILED);
        assertThat(items.findByKey("plan_failed:" + first.id())).as("the first failure is retried").isEmpty();

        await("the retry fails too", () -> plans.findRecent(p.id(), 10).size() == 2
                && Plan.FAILED.equals(plans.findRecent(p.id(), 10).getFirst().status()));
        Plan retry = plans.findRecent(p.id(), 10).getFirst();
        assertThat(retry.revisesId()).isEqualTo(first.id());
        assertThat(retry.note()).startsWith("orange retried: ");
        assertThat(items.findByKey("plan_failed:" + retry.id())).isPresent();
        Thread.sleep(300);
        assertThat(plans.findRecent(p.id(), 10)).as("exactly one retry").hasSize(2);
    }

    // ─────────────────────────── stuck tasks ───────────────────────────

    @Test
    void stuckTaskIsReopenedOnceThenAsks() {
        Task task = runningTask(taskService, tasks, "[[fake:report-blocked]]");
        implement(task);
        assertThat(status(task)).isEqualTo(TaskStatus.NEEDS_HUMAN);
        assertThat(itemsOf(task)).as("no item while orange decides").isEmpty();

        runDecide();

        assertThat(status(task)).isNotEqualTo(TaskStatus.NEEDS_HUMAN);
        assertThat(taskEvents.findLatestOfType(task.id(), "task_reopened").orElseThrow().actor()).isEqualTo("orange");
        assertThat(tasks.findById(task.id()).orElseThrow().metadata().data()).contains("retry with smaller steps");
        List<AttentionItem> decided = itemsOf(task);
        assertThat(decided).hasSize(1);
        assertThat(decided.getFirst().resolvedBy()).isEqualTo("orange");
        assertThat(decided.getFirst().rationale()).isNotBlank();

        if (status(task) == TaskStatus.READY) tasks.transitionStatus(task.id(), TaskStatus.READY, TaskStatus.RUNNING);
        implement(tasks.findById(task.id()).orElseThrow());

        assertThat(status(task)).isEqualTo(TaskStatus.NEEDS_HUMAN);
        List<AttentionItem> all = itemsOf(task);
        assertThat(all).hasSize(2);
        assertThat(all.getLast().status()).isEqualTo(AttentionItem.OPEN);
        assertThat(all.getLast().urgency()).isEqualTo(AttentionItem.URGENT);
        assertThat(tasks.autoUnstick(task.id())).isEqualTo(1);
        assertThat(queuedDecide()).as("the cap: no second decide run").isEmpty();
    }

    /**
     * The reactor's give-up (failures reach {@code needs-human-after-failures}) goes the same way under
     * {@code unstick-max 1}: orange decides it and reopens the task once; the next give-up files the
     * urgent item for the user.
     */
    @Test
    void theReactorsGiveUpIsDecidedOnceThenFiled() {
        Task task = runningTask(taskService, tasks, "Give up on it.");
        int giveUpAt = routing.escalation().needsHumanAfterFailures();
        failTimes(task, giveUpAt);

        reactor.react(task.id());

        assertThat(status(task)).isEqualTo(TaskStatus.NEEDS_HUMAN);
        assertThat(taskEvents.findLatestOfType(task.id(), "needs_human").orElseThrow().payload().data())
                .contains("failures");
        assertThat(itemsOf(task)).as("no item while orange decides").isEmpty();
        assertThat(queuedDecide()).isPresent();

        runDecide();

        assertThat(status(task)).isNotEqualTo(TaskStatus.NEEDS_HUMAN);
        assertThat(taskEvents.findLatestOfType(task.id(), "task_reopened").orElseThrow().actor()).isEqualTo("orange");
        assertThat(itemsOf(task)).singleElement().satisfies(i -> assertThat(i.resolvedBy()).isEqualTo("orange"));

        // It fails again until the reactor gives up a second time: past the cap, the user gets the item.
        if (status(task) == TaskStatus.READY) tasks.transitionStatus(task.id(), TaskStatus.READY, TaskStatus.RUNNING);
        failTimes(task, giveUpAt);
        reactor.react(task.id());

        assertThat(status(task)).isEqualTo(TaskStatus.NEEDS_HUMAN);
        assertThat(queuedDecide()).as("the cap: no second decide run").isEmpty();
        List<AttentionItem> all = itemsOf(task);
        assertThat(all).hasSize(2);
        assertThat(all.getLast().status()).isEqualTo(AttentionItem.OPEN);
        assertThat(all.getLast().urgency()).isEqualTo(AttentionItem.URGENT);
        assertThat(all.getLast().body()).contains("failed " + giveUpAt + " times");
        assertThat(tasks.autoUnstick(task.id())).isEqualTo(1);
    }

    void failTimes(Task task, int n) {
        dsl.update(TASKS).set(TASKS.FAILURES, n).where(TASKS.ID.eq(task.id())).execute();
    }

    @Test
    void userReopenWhileDecidingWins() {
        Task task = runningTask(taskService, tasks, "[[fake:report-blocked]]");
        implement(task);
        assertThat(queuedDecide()).isPresent();

        assertThat(taskService.reopenTask(task.id(), "use the sandbox key", "user")).isTrue();
        runDecide();

        assertThat(itemsOf(task)).isEmpty();
        assertThat(taskEvents.findLatestOfType(task.id(), "task_reopened").orElseThrow().actor()).isEqualTo("user");
        assertThat(tasks.findById(task.id()).orElseThrow().metadata().data()).contains("use the sandbox key")
                .doesNotContain("retry with smaller steps");
    }

    @Test
    void aStuckTaskWhoseDecideRunIsGoneIsFiled() {
        Task task = runningTask(taskService, tasks, "[[fake:report-blocked]]");
        implement(task);
        Run run = queuedDecide().orElseThrow();
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, "lease_expired")
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(run.id())).execute();

        decisions.sweep();

        assertThat(itemsOf(task)).hasSize(1).allSatisfy(i -> assertThat(i.status()).isEqualTo(AttentionItem.OPEN));
        decisions.sweep();
        assertThat(itemsOf(task)).as("filed once").hasSize(1);
    }

    @Test
    void aTaskOrangeCannotFixGoesStraightToTheUser() {
        Task task = runningTask(taskService, tasks, "[[fake:report-blocked]]");
        tasks.transitionStatus(task.id(), TaskStatus.RUNNING, TaskStatus.NEEDS_HUMAN);
        long eventId = taskEvents.append(task.id(), "orange", "needs_human",
                JSONB.valueOf("{\"reason\":\"worktree_moved\"}"));

        assertThat(decisions.decideTask(tasks.findById(task.id()).orElseThrow(), "its branch moved", eventId)).isFalse();
        assertThat(queuedDecide()).isEmpty();
    }

    // ─────────────────────────── helpers ───────────────────────────

    Project project(boolean withEvidence) throws Exception {
        String name = "inbox-" + UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("me/" + name);
        Project p = projects.create(name, null);
        projects.addGithubRepo(p.id(), key);
        if (withEvidence) {
            space.setConvention(p.id(), null, "evidence", Json.mapper().readTree("[\"sh test.sh\"]"),
                    SpaceService.Author.USER);
        }
        return p;
    }

    Plan decidingPlan(Project p, String reason, boolean dispatchable) {
        Plan plan = plans.insert(p.id(), "Build it.", null, null, null);
        plans.finishPlanning(plan.id(), Plan.DECIDING, !dispatchable, reason,
                JSONB.valueOf("{\"tasks\":[{\"key\":\"a\",\"title\":\"Build it\"}],\"edges\":[],"
                        + "\"ask_first\":" + !dispatchable + ",\"reason\":\"Two ways to do it.\"}"),
                null, null, null, null);
        return fresh(plan);
    }

    Plan fresh(Plan p) {
        return plans.findById(p.id()).orElseThrow();
    }

    Plan settled(Plan p) throws InterruptedException {
        await("plan " + p.id() + " leaves planning", () -> !Plan.PLANNING.equals(fresh(p).status()));
        return fresh(p);
    }

    void implement(Task task) {
        runner.execute(start(runs, runProps, task.id(), RunKind.IMPLEMENT, task.role(), "{}"));
    }

    TaskStatus status(Task task) {
        return tasks.findById(task.id()).orElseThrow().status();
    }

    List<AttentionItem> itemsOf(Task task) {
        return dsl.selectFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.TASK_ID.eq(task.id()))
                .orderBy(ATTENTION_ITEMS.CREATED_AT.asc(), ATTENTION_ITEMS.ID.asc())
                .fetch().map(r -> items.findById(r.getId()).orElseThrow());
    }

    Optional<Run> queuedDecide() {
        return dsl.selectFrom(RUNS).where(RUNS.KIND.eq(RunKind.DECIDE.dbValue())
                        .and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue())))
                .fetchOptional().map(r -> runs.findById(r.getId()).orElseThrow());
    }

    void runDecide() {
        Run run = runs.claimNext(RunKind.DECIDE, runProps.workerId(), runProps.leaseTtl()).orElseThrow();
        runner.execute(run);
        Run done = runs.findById(run.id()).orElseThrow();
        assertThat(done.status()).as(String.valueOf(done.error())).isEqualTo(RunStatus.SUCCEEDED);
    }

    void backdate(Run run) {
        dsl.update(RUNS).set(RUNS.QUEUED_AT, OffsetDateTime.now().minusMinutes(10)).where(RUNS.ID.eq(run.id()))
                .execute();
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting until " + what);
            Thread.sleep(100);
        }
    }
}
