package com.ai.orange.run;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.images.WorkerImage;
import com.ai.orange.images.WorkerImageRepository;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.json.Json;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.SpaceService.Author;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The scheduler claims queued runs up to each kind's slots and the global cap, and runs them ({@code Slots});
 * in container mode it also admits them by their memory and holds a project's runs while its image builds
 * ({@code Admission}). Each nested class is its own coordinator.
 */
class RunSchedulerIT {

    static final long GIB = 1024L * 1024 * 1024;

    abstract static class Base {

        @MockitoBean WorkerRunner worker;
        @MockitoBean EvidenceRunner verifier;
        @MockitoBean Integrator integrator;
        @Autowired RunScheduler scheduler;
        @Autowired RunRepository runs;
        @Autowired TaskService taskService;
        @Autowired SchedulerPause pause;
        @Autowired RunsProperties runProps;
        @Autowired DSLContext dsl;

        CountDownLatch release;
        final AtomicInteger executing = new AtomicInteger();
        /** Ends one run's executor while the others go on. */
        final Map<UUID, CountDownLatch> ends = new ConcurrentHashMap<>();

        @BeforeEach
        void setUp() {
            pause.resume();
            dsl.deleteFrom(RUNS).execute();
            release = new CountDownLatch(1);
            executing.set(0);
            reset(worker, verifier, integrator);
            when(worker.kinds()).thenReturn(Set.of(RunKind.PLAN, RunKind.IMPLEMENT, RunKind.CI_FIX, RunKind.DIFF_REVIEW,
                    RunKind.DECIDE));
            when(verifier.kinds()).thenReturn(Set.of(RunKind.VERIFY, RunKind.EVIDENCE_TRIAL));
            when(integrator.kinds()).thenReturn(Set.of(RunKind.INTEGRATE));
            for (RunExecutor ex : List.of(worker, verifier, integrator)) {
                when(ex.execute(any())).thenAnswer(inv -> {
                    executing.incrementAndGet();
                    CountDownLatch all = release; // this test's: the next test's must not hold it
                    CountDownLatch end = ends.computeIfAbsent(inv.<Run>getArgument(0).id(), id -> new CountDownLatch(1));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (!end.await(20, TimeUnit.MILLISECONDS) && all.getCount() > 0
                            && System.nanoTime() < deadline) {
                        // until this run, or every run, is released
                    }
                    return null;
                });
            }
        }

        @AfterEach
        void releaseExecutors() throws InterruptedException {
            release.countDown();
            // The next test starts with nothing in flight: no slot, no memory of this one's runs.
            await(() -> java.util.Arrays.stream(RunKind.values()).allMatch(k -> scheduler.inFlight(k) == 0));
        }

        Task task() {
            return taskService.createGraph(List.of(new TaskDef("sched-" + UUID.randomUUID(), "T", "x",
                    "implementer", null, null)), List.of()).get(0);
        }

        Run queue(RunKind kind) {
            return runs.queue(task().id(), kind, "implementer", 100, JSONB.valueOf("{}")).orElseThrow();
        }

        /** The run's executor returns, as a run that ended. */
        void end(Run run) {
            runs.finish(run.id(), RunStatus.SUCCEEDED, null, null, 0, 0, 0, null);
            ends.computeIfAbsent(run.id(), id -> new CountDownLatch(1)).countDown();
        }

        int count(RunKind kind, RunStatus status) {
            return runs.countByStatus(kind, status);
        }

        RunStatus status(Run run) {
            return runs.findById(run.id()).orElseThrow().status();
        }
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not reached in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    @Nested
    @SpringBootTest
    @Import(TestcontainersConfiguration.class)
    class Slots extends Base {

        static final Path RUN_ROOT = RunTestSupport.tempDir("scheduler-it-");
        static final Path BASE_REPO = RunTestSupport.baseRepo();
        static final Path WORKTREES = RunTestSupport.tempDir("scheduler-it-wt-");

        @DynamicPropertySource
        static void props(DynamicPropertyRegistry r) {
            RunTestSupport.register(r, RUN_ROOT, BASE_REPO, WORKTREES);
            r.add("orange.runs.slots.implement", () -> "2");
            r.add("orange.runs.slots.judge", () -> "1");
            // Two runs at once in all: two implement runs fill the cap.
            r.add("orange.runs.max-concurrent", () -> "2");
        }

        @Test
        void slotsBoundConcurrency() throws Exception {
            for (int i = 0; i < 5; i++) queue(RunKind.IMPLEMENT);

            scheduler.fillSlots();
            await(() -> executing.get() == 2);
            scheduler.fillSlots();

            assertThat(count(RunKind.IMPLEMENT, RunStatus.RUNNING)).isEqualTo(2);
            assertThat(count(RunKind.IMPLEMENT, RunStatus.QUEUED)).isEqualTo(3);
            Thread.sleep(200);
            assertThat(executing.get()).isEqualTo(2);
        }

        @Test
        void integrationsAreSerialized() throws Exception {
            for (int i = 0; i < 3; i++) queue(RunKind.INTEGRATE);

            scheduler.fillSlots();
            await(() -> executing.get() == 1);
            scheduler.fillSlots();

            assertThat(count(RunKind.INTEGRATE, RunStatus.RUNNING)).isEqualTo(1);
            assertThat(count(RunKind.INTEGRATE, RunStatus.QUEUED)).isEqualTo(2);
        }

        @Test
        void evidenceTrialsTakeAVerifySlot() throws Exception {
            // Two verify slots (the default): two verify runs fill them, and the trial waits.
            queue(RunKind.VERIFY);
            queue(RunKind.VERIFY);
            Run trial = runs.queueDetached(RunKind.EVIDENCE_TRIAL, "orange", 100, JSONB.valueOf("{}"));

            scheduler.fillSlots();
            await(() -> executing.get() == 2);
            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(runs.findById(trial.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
            assertThat(scheduler.inFlight(RunKind.VERIFY)).isEqualTo(2);
        }

        @Test
        void decideRunsTakeTheirOwnSlotAndPassTheGlobalCap() throws Exception {
            queue(RunKind.IMPLEMENT);
            queue(RunKind.IMPLEMENT);
            Run first = runs.queueDetached(RunKind.DECIDE, "decide", 10, JSONB.valueOf("{}"));
            Run second = runs.queueDetached(RunKind.DECIDE, "decide", 10, JSONB.valueOf("{}"));

            scheduler.fillSlots();
            await(() -> executing.get() == 3);
            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(count(RunKind.IMPLEMENT, RunStatus.RUNNING)).isEqualTo(2);
            assertThat(scheduler.inFlight(RunKind.DECIDE)).as("one decide slot, past a full cap").isEqualTo(1);
            assertThat(runs.findById(first.id()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
            assertThat(runs.findById(second.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        }

        @Test
        void kindsWithoutAnExecutorAreNeverClaimed() throws Exception {
            Run judge = queue(RunKind.JUDGE);

            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(runs.findById(judge.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        }

        @Test
        void pausedStartsNothing() throws Exception {
            Run run = queue(RunKind.IMPLEMENT);
            pause.pause("operator", null);

            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
            assertThat(executing.get()).isZero();
        }

        @Test
        void anExecutorThatThrowsFailsItsRunAndFreesTheSlot() throws Exception {
            // doThrow, not when(): calling execute() to stub it would run the latch-blocking answer.
            doThrow(new IllegalStateException("boom")).when(worker).execute(any());
            Run run = queue(RunKind.IMPLEMENT);

            scheduler.fillSlots();
            await(() -> runs.findById(run.id()).orElseThrow().status() == RunStatus.FAILED);

            assertThat(runs.findById(run.id()).orElseThrow().error()).isEqualTo("start_failed");
            await(() -> scheduler.inFlight(RunKind.IMPLEMENT) == 0);
            assertThat(pause.current()).as("the same failure would recur at once")
                    .hasValueSatisfying(p -> assertThat(p.reason()).isEqualTo("start_failed"));
        }
    }

    @Nested
    @SpringBootTest
    @Import(TestcontainersConfiguration.class)
    class Admission extends Base {

        static final Path RUN_ROOT = RunTestSupport.tempDir("scheduler-adm-it-");
        static final Path BASE_REPO = RunTestSupport.baseRepo();
        static final Path WORKTREES = RunTestSupport.tempDir("scheduler-adm-it-wt-");

        @DynamicPropertySource
        static void props(DynamicPropertyRegistry r) {
            RunTestSupport.register(r, RUN_ROOT, BASE_REPO, WORKTREES);
            r.add("orange.runner.isolation", () -> "container");
            r.add("orange.runner.memory-budget", () -> "5GB");
            r.add("orange.images.builder", () -> "host");
            // Slots and the total are not what bounds these tests: memory is.
            r.add("orange.runs.slots.implement", () -> "4");
            r.add("orange.runs.max-concurrent", () -> "6");
        }

        @Autowired ProjectService projects;
        @Autowired WorkerImageRepository images;
        @Autowired SpaceService space;
        @MockitoSpyBean ContainerRuntime containers;
        @MockitoSpyBean com.ai.orange.images.ProjectImages projectImages;

        Run queueFor(UUID projectId, RunKind kind) {
            Task t = task();
            dsl.update(TASKS).set(TASKS.PROJECT_ID, projectId).where(TASKS.ID.eq(t.id())).execute();
            return runs.queue(t.id(), kind, "implementer", 100, JSONB.valueOf("{}")).orElseThrow();
        }

        @Test
        void admitsByBudget() throws Exception {
            // 2.5 GiB each: two fill 5 GiB.
            Run first = queue(RunKind.IMPLEMENT);
            Run second = queue(RunKind.IMPLEMENT);
            Run third = queue(RunKind.IMPLEMENT);

            scheduler.fillSlots();
            await(() -> executing.get() == 2);
            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(status(first)).isEqualTo(RunStatus.RUNNING);
            assertThat(status(second)).isEqualTo(RunStatus.RUNNING);
            assertThat(status(third)).as("no room under the budget").isEqualTo(RunStatus.QUEUED);

            // One ends: its room goes to the third.
            end(first);
            await(() -> scheduler.inFlight(RunKind.IMPLEMENT) == 1);
            scheduler.fillSlots();
            await(() -> status(third) == RunStatus.RUNNING);
            assertThat(status(second)).isEqualTo(RunStatus.RUNNING);
        }

        @Test
        void aHeldProjectsRunsStayQueuedWhileAnothersRun() throws Exception {
            UUID a = projects.create("sched-a-" + UUID.randomUUID().toString().substring(0, 8), null).id();
            UUID b = projects.create("sched-b-" + UUID.randomUUID().toString().substring(0, 8), null).id();
            String id = a.toString().replace("-", "");
            WorkerImage building = images.ensure(a, null, "h".repeat(64), WorkerImage.Variant.PLAIN,
                    "orange-project-" + id.substring(id.length() - 8) + ":plain-" + "h".repeat(16), "dockerfile",
                    "debian:bookworm-slim", "abc", List.of());
            Run ofA = queueFor(a, RunKind.IMPLEMENT);
            Run ofB = queueFor(b, RunKind.IMPLEMENT);

            scheduler.fillSlots();
            await(() -> executing.get() == 1);
            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(status(ofB)).isEqualTo(RunStatus.RUNNING);
            assertThat(status(ofA)).as("A's image is building").isEqualTo(RunStatus.QUEUED);

            // A's image is ready: its implement runs.
            images.ready(building.id(), "sha256:" + "0".repeat(64));
            scheduler.fillSlots();
            await(() -> status(ofA) == RunStatus.RUNNING);
            await(() -> executing.get() == 2);
        }

        /**
         * R5 final re-review N1: two verifies of one held project, only one of which starts from its task's own
         * candidate. Whichever is queued first, the one with a candidate runs and the other waits.
         */
        @Test
        void aVerifysHoldIsItsOwnWhicheverIsQueuedFirst() throws Exception {
            for (boolean mendingFirst : new boolean[] {true, false}) {
                UUID p = projects.create("sched-v-" + UUID.randomUUID().toString().substring(0, 8), null).id();
                String id = p.toString().replace("-", "");
                images.ensure(p, null, "v".repeat(64), WorkerImage.Variant.PLAIN,
                        "orange-project-" + id.substring(id.length() - 8) + ":plain-" + "v".repeat(16), "dockerfile",
                        "debian:bookworm-slim", "abc", List.of());
                Run first = queueFor(p, RunKind.VERIFY);
                Run second = queueFor(p, RunKind.VERIFY);
                Run mending = mendingFirst ? first : second;
                Run plain = mendingFirst ? second : first;
                doReturn(false).when(projectImages).verifiesItsOwnImage(any());
                doReturn(true).when(projectImages).verifiesItsOwnImage(mending.id());

                scheduler.fillSlots();
                await(() -> status(mending) == RunStatus.RUNNING);
                scheduler.fillSlots();
                Thread.sleep(200);
                assertThat(status(plain)).as("mending first: " + mendingFirst + "; the project has no ready image")
                        .isEqualTo(RunStatus.QUEUED);

                end(mending);
                dsl.update(RUNS).set(RUNS.STATUS, RunStatus.CANCELLED.dbValue()).where(RUNS.ID.eq(plain.id()))
                        .execute();
                await(() -> scheduler.inFlight(RunKind.VERIFY) == 0);
            }
        }

        @Test
        void directRunsCountButAreNotGated() throws Exception {
            // A plan started directly (1 GiB) runs beside the implements: 1 + 2.5 leaves no room for another 2.5.
            Run plan = runs.insertRunning(RunKind.PLAN, "planner", null, runProps.workerId(), runProps.leaseTtl(),
                    JSONB.valueOf("{}"));
            Run first = queue(RunKind.IMPLEMENT);
            Run second = queue(RunKind.IMPLEMENT);

            scheduler.fillSlots();
            await(() -> executing.get() == 1);
            scheduler.fillSlots();
            Thread.sleep(200);

            assertThat(status(first)).isEqualTo(RunStatus.RUNNING);
            assertThat(status(second)).as("the plan's memory counts").isEqualTo(RunStatus.QUEUED);
            assertThat(status(plan)).isEqualTo(RunStatus.RUNNING);

            // The plan ends: the second fits.
            runs.finish(plan.id(), RunStatus.SUCCEEDED, null, null, 0, 0, 0, null);
            scheduler.fillSlots();
            await(() -> status(second) == RunStatus.RUNNING);
        }
    
        @Test
        void aSysboxRunsEndFreesTheSlotAndItsMemory() throws Exception {
            doReturn(true).when(containers).sysboxAvailable();
            UUID p = projects.create("sched-docker-" + UUID.randomUUID().toString().substring(0, 8), null).id();
            space.setConvention(p, null, "evidence-docker", Json.mapper().readTree("true"), Author.USER);
            // Each verify of p takes the sysbox slot and 4 GiB of the 5 GiB.
            Run first = queueFor(p, RunKind.VERIFY);
            Run second = queueFor(p, RunKind.VERIFY);
            Run third = queueFor(p, RunKind.VERIFY);

            scheduler.fillSlots();
            await(() -> executing.get() == 1);
            scheduler.fillSlots();
            Thread.sleep(200);
            assertThat(status(first)).isEqualTo(RunStatus.RUNNING);
            assertThat(status(second)).isEqualTo(RunStatus.QUEUED);

            // It succeeds: the next one takes the slot.
            end(first);
            await(() -> scheduler.inFlight(RunKind.VERIFY) == 0);
            scheduler.fillSlots();
            await(() -> status(second) == RunStatus.RUNNING);
            assertThat(status(third)).isEqualTo(RunStatus.QUEUED);

            // It is cancelled: so does the last.
            dsl.update(RUNS).set(RUNS.STATUS, RunStatus.CANCELLED.dbValue()).where(RUNS.ID.eq(second.id())).execute();
            ends.computeIfAbsent(second.id(), id -> new CountDownLatch(1)).countDown();
            await(() -> scheduler.inFlight(RunKind.VERIFY) == 0);
            scheduler.fillSlots();
            await(() -> status(third) == RunStatus.RUNNING);
        }
}
}
