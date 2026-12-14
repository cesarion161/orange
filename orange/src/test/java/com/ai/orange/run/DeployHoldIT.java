package com.ai.orange.run;

import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.deploy.Deploy;
import com.ai.orange.deploy.DeployDrain;
import com.ai.orange.deploy.DeployProperties;
import com.ai.orange.deploy.DeployRepository;
import com.ai.orange.deploy.DeployService;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * The deploy hold (R7 spec §5.5, builder's call R7-2): its own {@code settings} row, apart from the scheduler's
 * pause, that starts nothing new while a built deploy drains; and the drain, which takes the deploy to
 * {@code ready} once no run is running, or after {@code orange.deploy.drain-max}.
 */
@SpringBootTest(properties = "orange.deploy.drain-max=2s")
@Import(TestcontainersConfiguration.class)
class DeployHoldIT {

    @MockitoBean WorkerRunner worker;
    @Autowired RunScheduler scheduler;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runProps;
    @Autowired TaskService taskService;
    @Autowired SchedulerPause pause;
    @Autowired DeployHold hold;
    @Autowired RunGate gate;
    @Autowired DeployService service;
    @Autowired DeployRepository deploys;
    @Autowired DeployProperties deployProps;
    @Autowired DeployDrain drain;
    @Autowired DSLContext dsl;

    @BeforeEach
    void setUp() {
        clean();
        reset(worker);
        when(worker.kinds()).thenReturn(Set.of(RunKind.IMPLEMENT, RunKind.PLAN, RunKind.CI_FIX, RunKind.DIFF_REVIEW,
                RunKind.DECIDE));
        when(worker.execute(any())).thenReturn(null);
    }

    @AfterEach
    void clean() {
        pause.resume();
        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        dsl.deleteFrom(DEPLOYS).execute();
        dsl.deleteFrom(RUNS).execute();
    }

    Task task() {
        return taskService.createGraph(List.of(new TaskDef("hold-" + UUID.randomUUID(), "T", "x",
                "implementer", null, null)), List.of()).get(0);
    }

    /** A deploy row in {@code status}, with a jar as the build leaves it. */
    Deploy deploy(String status) {
        UUID id = dsl.insertInto(DEPLOYS).set(DEPLOYS.HEAD_SHA, "a".repeat(40)).set(DEPLOYS.STATUS, status)
                .set(DEPLOYS.REASON, "auto").set(DEPLOYS.APPROVED_BY, Deploy.BY_RULE)
                .set(DEPLOYS.JAR_PATH, "/tmp/none.jar").set(DEPLOYS.JAR_SHA256, "0".repeat(64))
                .returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
        return deploys.findById(id).orElseThrow();
    }

    /** A run that is running, as if the scheduler had claimed it, with a lease far ahead. */
    Run running(RunKind kind) {
        Run r = runs.queue(task().id(), kind, "implementer", 100, JSONB.valueOf("{}")).orElseThrow();
        OffsetDateTime now = OffsetDateTime.now();
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue()).set(RUNS.WORKER_ID, "elsewhere")
                .set(RUNS.LEASE_EXPIRES_AT, now.plusHours(1)).set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(r.id())).execute();
        return runs.findById(r.id()).orElseThrow();
    }

    String status(Deploy d) {
        return deploys.findById(d.id()).orElseThrow().status();
    }

    @Test
    void holdStopsClaims() {
        Deploy d = deploy(Deploy.DRAINING);
        hold.set(d.id());
        assertThat(gate.blocked()).isTrue();
        assertThat(pause.current()).as("the hold is not a pause").isEmpty();
        Run queued = runs.queue(task().id(), RunKind.IMPLEMENT, "implementer", 100, JSONB.valueOf("{}")).orElseThrow();

        scheduler.fillSlots();
        assertThat(runs.findById(queued.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);

        hold.clear(d.id());
        assertThat(gate.blocked()).isFalse();
        scheduler.fillSlots();
        assertThat(runs.findById(queued.id()).orElseThrow().status()).isNotEqualTo(RunStatus.QUEUED);
    }

    @Test
    void theHoldIsCommittedBeforeTheDrainCounts() {
        Run queued = runs.queue(task().id(), RunKind.INTEGRATE, "integrator", 100, JSONB.valueOf("{}")).orElseThrow();
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        assertThat(status(d)).as("the hold is set in one call; whether it drained is a later call's")
                .isEqualTo(Deploy.DRAINING);

        // A scheduler pass that read no hold before it was committed: its claim looks again, under the gate's lock.
        assertThat(scheduler.claim(queued.id())).isEmpty();
        assertThat(runs.findById(queued.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);

        drain.sweep();
        assertThat(status(d)).isEqualTo(Deploy.READY);
    }

    @Test
    void aClaimBeforeTheHoldIsCounted() {
        Run queued = runs.queue(task().id(), RunKind.INTEGRATE, "integrator", 100, JSONB.valueOf("{}")).orElseThrow();
        assertThat(scheduler.claim(queued.id())).as("no hold yet").isPresent();
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        drain.sweep();
        assertThat(status(d)).as("the integrate it claimed finishes first").isEqualTo(Deploy.DRAINING);

        runs.finish(queued.id(), RunStatus.SUCCEEDED, null, null, 0, 0, 0, null);
        drain.sweep();
        assertThat(status(d)).isEqualTo(Deploy.READY);
    }

    @Test
    void aFailedRollbackKeepsItsHoldUntilTheUserResumes() {
        Deploy draining = deploy(Deploy.DRAINING);
        hold.set(draining.id());
        assertThat(hold.liftFailed()).as("a resume never lifts a live deploy's hold").isEmpty();
        assertThat(hold.current()).isPresent();
        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
        dsl.deleteFrom(DEPLOYS).where(DEPLOYS.ID.eq(draining.id())).execute();

        Deploy failed = deploy(Deploy.ROLLBACK_FAILED);
        hold.set(failed.id());
        drain.onStart();
        drain.sweep();
        assertThat(hold.current()).as("kept across a start and a sweep").isPresent();
        assertThat(gate.blocked()).isTrue();

        assertThat(hold.liftFailed()).contains(failed.id());
        assertThat(hold.stored()).isEmpty();
        assertThat(gate.blocked()).isFalse();
    }

    @Test
    void theDrainNeverReplacesAFailedRollbacksHold() {
        Deploy failed = deploy(Deploy.ROLLBACK_FAILED);
        hold.set(failed.id());
        Deploy draining = deploy(Deploy.DRAINING);

        drain.sweep();
        assertThat(hold.stored()).hasValueSatisfying(h -> assertThat(h.deployId()).isEqualTo(failed.id()));
        assertThat(status(draining)).isEqualTo(Deploy.DRAINING);
        assertThat(deploys.findById(draining.id()).orElseThrow().note()).isEqualTo(DeployService.FAILED_ROLLBACK_WAIT);

        dsl.deleteFrom(DEPLOYS).where(DEPLOYS.ID.eq(draining.id())).execute();
        Deploy built = deploy(Deploy.BUILT);
        service.advance(built.id());
        assertThat(hold.stored()).hasValueSatisfying(h -> assertThat(h.deployId()).isEqualTo(failed.id()));
        assertThat(status(built)).isEqualTo(Deploy.BUILT);
        assertThat(deploys.findById(built.id()).orElseThrow().note()).isEqualTo(DeployService.FAILED_ROLLBACK_WAIT);
    }

    @Test
    void holdKeepsOtherPause() {
        OffsetDateTime until = OffsetDateTime.now().plusHours(3).truncatedTo(ChronoUnit.SECONDS);
        pause.pause("plan_limit", until);
        Deploy d = deploy(Deploy.DRAINING);

        hold.set(d.id());
        assertThat(pause.current()).hasValueSatisfying(p -> {
            assertThat(p.reason()).isEqualTo("plan_limit");
            assertThat(p.until()).isEqualTo(until);
        });
        assertThat(hold.current()).hasValueSatisfying(h -> assertThat(h.deployId()).isEqualTo(d.id()));

        hold.clear(UUID.randomUUID());
        assertThat(hold.current()).as("only its own deploy clears the hold").isPresent();
        hold.clear(d.id());
        assertThat(hold.current()).isEmpty();
        assertThat(pause.current()).hasValueSatisfying(p -> {
            assertThat(p.reason()).isEqualTo("plan_limit");
            assertThat(p.until()).isEqualTo(until);
        });
        assertThat(gate.blocked()).as("the pause still holds").isTrue();
    }

    @Test
    void drainWaitsForRunning() {
        Run r = running(RunKind.IMPLEMENT);
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);
        assertThat(hold.current()).hasValueSatisfying(h -> assertThat(h.deployId()).isEqualTo(d.id()));
        drain.sweep();
        assertThat(status(d)).as("a run is still running").isEqualTo(Deploy.DRAINING);

        runs.finish(r.id(), RunStatus.SUCCEEDED, null, null, 0, 0, 0, null);
        drain.sweep();
        assertThat(status(d)).isEqualTo(Deploy.READY);
        assertThat(hold.current()).as("the supervisor clears the hold, not orange").isPresent();
    }

    @Test
    void chatRepliesAndBriefsDoNotHoldTheDrain() {
        running(RunKind.CHAT);
        running(RunKind.BRIEF);
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        drain.sweep();

        assertThat(status(d)).as("short and safe to cut: the restart reaps them").isEqualTo(Deploy.READY);
    }

    @Test
    void theDeploysOwnBuildDoesNotHoldTheDrain() {
        Run build = running(RunKind.IMPLEMENT);
        Deploy d = deploy(Deploy.BUILT);
        dsl.update(DEPLOYS).set(DEPLOYS.RUN_ID, build.id()).where(DEPLOYS.ID.eq(d.id())).execute();

        service.advance(d.id());
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);
        drain.sweep();
        assertThat(status(d)).as("its build is still in its post-run step; it does not hold the drain")
                .isEqualTo(Deploy.READY);
    }

    @Test
    void drainCap() throws Exception {
        assertThat(deployProps.drainMax()).hasSeconds(2);
        Run r = running(RunKind.IMPLEMENT);
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);
        Thread.sleep(2_200);
        drain.sweep();

        Deploy ready = deploys.findById(d.id()).orElseThrow();
        assertThat(ready.status()).isEqualTo(Deploy.READY);
        assertThat(ready.note()).contains("1 run");
        assertThat(runs.findById(r.id()).orElseThrow().status()).as("left to the restart").isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void integrateFinishesFirst() {
        Run integrate = running(RunKind.INTEGRATE);
        Deploy d = deploy(Deploy.BUILT);

        service.advance(d.id());
        drain.sweep();
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);
        assertThat(runs.findById(integrate.id()).orElseThrow().status()).as("the drain stops nothing")
                .isEqualTo(RunStatus.RUNNING);

        runs.finish(integrate.id(), RunStatus.SUCCEEDED, null, null, 0, 0, 0, null);
        drain.sweep();
        assertThat(status(d)).isEqualTo(Deploy.READY);
    }

    @Test
    void restartResumesDrain() {
        Run r = running(RunKind.IMPLEMENT);
        Deploy d = deploy(Deploy.BUILT);
        service.advance(d.id());
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);
        OffsetDateTime since = hold.current().orElseThrow().since();

        // A new instance: its own hold and drain over the same rows.
        DeployHold again = new DeployHold(dsl);
        DeployDrain restarted = drain.restartedWith(again);
        restarted.onStart();
        assertThat(again.current()).as("a draining deploy keeps its hold across a restart")
                .hasValueSatisfying(h -> {
                    assertThat(h.deployId()).isEqualTo(d.id());
                    assertThat(h.since()).isEqualTo(since);
                });
        assertThat(status(d)).isEqualTo(Deploy.DRAINING);

        runs.finish(r.id(), RunStatus.FAILED, "coordinator_restart", null, 0, 0, 0, null);
        restarted.sweep();
        assertThat(status(d)).isEqualTo(Deploy.READY);
        assertThat(runs.findDetached(RunKind.DEPLOY_BUILD, "deploy_id", d.id())).as("no second build").isEmpty();
    }

    @Test
    void aStaleHoldIsClearedAtStart() {
        Deploy done = deploy(Deploy.HEALTHY);
        hold.set(done.id());
        assertThat(gate.blocked()).as("a hold of a deploy that is over holds nothing").isFalse();

        drain.onStart();
        assertThat(dsl.fetchCount(SETTINGS, SETTINGS.KEY.eq(DeployHold.KEY))).isZero();

        hold.set(UUID.randomUUID());
        drain.onStart();
        assertThat(dsl.fetchCount(SETTINGS, SETTINGS.KEY.eq(DeployHold.KEY))).as("nor one of no deploy").isZero();

        Deploy deploying = deploy(Deploy.DEPLOYING);
        hold.set(deploying.id());
        drain.onStart();
        assertThat(hold.current()).as("the supervisor clears a deploying one").isPresent();
    }

    @Test
    void userPauseHoldsBuildNotReady() {
        pause.pause("user: lunch", null);
        Run build = runs.queueDetached(RunKind.DEPLOY_BUILD, "deploy", 10, JSONB.valueOf("{}"));
        scheduler.fillSlots();
        assertThat(runs.findById(build.id()).orElseThrow().status()).as("a paused scheduler holds a build")
                .isEqualTo(RunStatus.QUEUED);
        dsl.deleteFrom(RUNS).where(RUNS.ID.eq(build.id())).execute();

        Deploy d = deploy(Deploy.BUILT);
        service.advance(d.id());
        drain.sweep();
        assertThat(status(d)).as("but not a deploy already built").isEqualTo(Deploy.READY);
        assertThat(pause.current()).hasValueSatisfying(p -> assertThat(p.reason()).isEqualTo("user: lunch"));
    }
}
