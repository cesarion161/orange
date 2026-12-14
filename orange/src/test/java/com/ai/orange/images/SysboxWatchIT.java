package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.json.Json;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.SpaceService.Author;
import com.ai.orange.run.EvidenceRunner;
import com.ai.orange.run.Integrator;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunExecutor;
import com.ai.orange.run.RunHolds;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunRepository.QueuedRun;
import com.ai.orange.run.RunScheduler;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunFootprints;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * What sysbox trouble holds and asks (R5 spec §7.2), in container mode on a host without sysbox: the scheduler
 * holds evidence-docker runs and files the deployment's item, and a project whose evidence container does not
 * come up waits and, after 3 in a row, gets its item. The executors are stand-ins: nothing runs.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SysboxWatchIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("sysbox-watch-it-");
    static final Path BASE_REPO = RunTestSupport.baseRepo();
    static final Path WORKTREES = RunTestSupport.tempDir("sysbox-watch-it-wt-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RUN_ROOT, BASE_REPO, WORKTREES);
        r.add("orange.runner.isolation", () -> "container");
        r.add("orange.images.builder", () -> "host");
    }

    @MockitoBean WorkerRunner worker;
    @MockitoBean EvidenceRunner verifier;
    @MockitoBean Integrator integrator;
    @MockitoSpyBean ContainerRuntime containers;
    @Autowired RunScheduler scheduler;
    @Autowired RunRepository runs;
    @Autowired RunHolds holds;
    @Autowired RunFootprints footprints;
    @Autowired SysboxWatch watch;
    @Autowired TaskService taskService;
    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired WorkerImageRepository images;
    @Autowired AttentionRepository attention;
    @Autowired SchedulerPause pause;
    @Autowired DSLContext dsl;

    final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        pause.resume();
        dsl.deleteFrom(RUNS).execute();
        reset(worker, verifier, integrator);
        when(worker.kinds()).thenReturn(Set.of(RunKind.PLAN, RunKind.IMPLEMENT, RunKind.CI_FIX, RunKind.DIFF_REVIEW));
        when(verifier.kinds()).thenReturn(Set.of(RunKind.VERIFY, RunKind.EVIDENCE_TRIAL));
        when(integrator.kinds()).thenReturn(Set.of(RunKind.INTEGRATE));
        for (RunExecutor ex : List.of(worker, verifier, integrator)) {
            when(ex.execute(any())).thenAnswer(inv -> {
                release.await(30, TimeUnit.SECONDS);
                return null;
            });
        }
        // Each test starts in a deployment with no sysbox item open.
        sysboxBack();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        release.countDown();
        await(() -> java.util.Arrays.stream(RunKind.values()).allMatch(k -> scheduler.inFlight(k) == 0));
        sysboxBack();
    }

    /** sysbox is there again: the watch resolves its item and forgets the outage. */
    void sysboxBack() {
        doReturn(true).when(containers).sysboxAvailable();
        watch.sweep();
    }

    UUID project(boolean evidenceDocker) throws Exception {
        UUID p = projects.create("sysbox-" + UUID.randomUUID().toString().substring(0, 8), null).id();
        if (evidenceDocker) {
            space.setConvention(p, null, "evidence-docker", Json.mapper().readTree("true"), Author.USER);
        }
        return p;
    }

    /** A ready image of the variant, as a build would have left it. */
    void readyImage(UUID projectId, WorkerImage.Variant v) {
        String id = projectId.toString().replace("-", "");
        String hash = UUID.randomUUID().toString().replace("-", "").repeat(2);
        WorkerImage row = images.ensure(projectId, null, hash, v,
                "orange-project-" + id.substring(id.length() - 8) + ":" + v.dbValue() + "-" + hash.substring(0, 16),
                "dockerfile", "debian:bookworm-slim", "abc", List.of());
        images.ready(row.id(), "sha256:" + "0".repeat(64));
    }

    Run verifyOf(UUID projectId) {
        Task t = taskService.createGraph(List.of(new TaskDef("sysbox-" + UUID.randomUUID(), "T", "x",
                "implementer", null, null)), List.of()).getFirst();
        dsl.update(TASKS).set(TASKS.PROJECT_ID, projectId).where(TASKS.ID.eq(t.id())).execute();
        return runs.queue(t.id(), RunKind.VERIFY, "verify", 100, JSONB.valueOf("{}")).orElseThrow();
    }

    RunStatus status(Run run) {
        return runs.findById(run.id()).orElseThrow().status();
    }

    List<AttentionItem> unresolved(String kind) {
        return attention.findUnresolved(Set.of(kind));
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not reached in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    @Test
    void sysboxMissingHoldsEvidenceDockerRuns() throws Exception {
        doReturn(false).when(containers).sysboxAvailable();
        UUID withDocker = project(true);
        readyImage(withDocker, WorkerImage.Variant.PLAIN);
        readyImage(withDocker, WorkerImage.Variant.DOCKER);
        UUID plain = project(false);
        Run held = verifyOf(withDocker);
        Run other = verifyOf(plain);

        scheduler.fillSlots();
        await(() -> status(other) == RunStatus.RUNNING);
        scheduler.fillSlots();
        Thread.sleep(200);

        assertThat(status(held)).as("it needs sysbox").isEqualTo(RunStatus.QUEUED);
        assertThat(unresolved(AttentionItem.SYSBOX_UNAVAILABLE)).singleElement().satisfies(item -> {
            assertThat(item.urgency()).isEqualTo(AttentionItem.CRITICAL);
            assertThat(item.dedupeKey()).startsWith(AttentionItem.SYSBOX_UNAVAILABLE + ":");
            assertThat(item.projectId()).as("the deployment's, no project's").isNull();
        });

        // Back: the item is orange's to resolve, and the run goes.
        sysboxBack();
        assertThat(unresolved(AttentionItem.SYSBOX_UNAVAILABLE)).isEmpty();
        scheduler.fillSlots();
        await(() -> status(held) == RunStatus.RUNNING);
    }

    @Test
    void aHostWithoutSysboxAndNoSysboxRunFilesNothing() throws Exception {
        doReturn(false).when(containers).sysboxAvailable();
        Run plainVerify = verifyOf(project(false));

        scheduler.fillSlots();
        await(() -> status(plainVerify) == RunStatus.RUNNING);

        assertThat(unresolved(AttentionItem.SYSBOX_UNAVAILABLE)).isEmpty();
    }

    @Test
    void threeUnavailableInARowFileOneItem() throws Exception {
        UUID p = project(true);
        readyImage(p, WorkerImage.Variant.DOCKER);
        QueuedRun verify = new QueuedRun(UUID.randomUUID(), RunKind.VERIFY, 100, OffsetDateTime.now(), p);
        RunFootprints.Footprint docker = footprints.of(RunKind.VERIFY, true);
        assertThat(docker.sysbox()).isTrue();
        assertThat(holds.held(verify, docker)).as("nothing went wrong yet").isEmpty();

        for (int i = 1; i <= 3; i++) {
            Instant before = Instant.now();
            watch.evidenceDockerUnavailable(p);
            assertThat(watch.heldUntil(p)).as("held for 10 minutes after #" + i).hasValueSatisfying(until ->
                    assertThat(until).isBetween(before.plus(SysboxWatch.HOLD), Instant.now().plus(SysboxWatch.HOLD)));
            assertThat(holds.held(verify, docker)).hasValue(RunHolds.EVIDENCE_DOCKER_HOLD);
            assertThat(itemsOf(p)).as("after " + i).hasSize(i < 3 ? 0 : 1);
        }
        assertThat(itemsOf(p)).singleElement().satisfies(item -> {
            assertThat(item.urgency()).isEqualTo(AttentionItem.NORMAL);
            assertThat(item.body()).contains("3 times in a row");
        });
        // A fourth files no second one.
        watch.evidenceDockerUnavailable(p);
        assertThat(itemsOf(p)).hasSize(1);
        // Another project is not held.
        UUID other = project(true);
        assertThat(holds.held(new QueuedRun(UUID.randomUUID(), RunKind.VERIFY, 100, OffsetDateTime.now(), other),
                docker)).isNotEqualTo(java.util.Optional.of(RunHolds.EVIDENCE_DOCKER_HOLD));

        // Its container comes up: the count starts again, the hold is over and orange answers the item.
        watch.evidenceDockerPassed(p);
        assertThat(watch.heldUntil(p)).isEmpty();
        assertThat(itemsOf(p)).isEmpty();
        watch.evidenceDockerUnavailable(p);
        watch.evidenceDockerUnavailable(p);
        assertThat(itemsOf(p)).as("two in a row after a pass").isEmpty();
    }

    List<AttentionItem> itemsOf(UUID projectId) {
        return unresolved(AttentionItem.EVIDENCE_DOCKER_UNAVAILABLE).stream()
                .filter(i -> projectId.equals(i.projectId())).toList();
    }
}
