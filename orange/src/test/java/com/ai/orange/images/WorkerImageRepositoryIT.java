package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.Project;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import com.ai.orange.project.ProjectService;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WorkerImageRepositoryIT {

    @Autowired WorkerImageRepository images;
    @Autowired ProjectService projects;
    @Autowired TaskService tasks;
    @Autowired DataSource dataSource;
    @Autowired RunRepository runs;

    private UUID project() {
        Project p = projects.create("img-" + UUID.randomUUID().toString().substring(0, 8), null);
        return p.id();
    }

    private UUID task() {
        return tasks.createGraph(List.of(new TaskDef("t-" + UUID.randomUUID(), "T", null, "implementer", null, null)),
                List.of()).getFirst().id();
    }

    private WorkerImage ensure(UUID p, UUID task, String hash, Variant v) {
        return images.ensure(p, task, hash, v, "orange-" + hash, "FROM debian", "debian:bookworm-slim", null,
                List.of("note"));
    }

    @Test
    void ensureIsOneRowPerProjectHashAndVariant() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h1", Variant.PLAIN);
        assertThat(ensure(p, null, "h1", Variant.PLAIN).id()).isEqualTo(a.id());
        assertThat(ensure(p, null, "h1", Variant.DOCKER).id()).isNotEqualTo(a.id());
        assertThat(a.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(a.notes()).containsExactly("note");
    }

    @Test
    void aCandidateSeenOnTheBaseBecomesCurrent() {
        UUID p = project();
        UUID t = task();
        WorkerImage c = ensure(p, t, "h", Variant.PLAIN);
        assertThat(c.taskId()).isEqualTo(t);
        assertThat(images.candidate(t, "h", Variant.PLAIN)).isPresent();
        images.ready(c.id(), "sha256:abc");
        assertThat(images.current(p, Variant.PLAIN)).isEmpty();

        WorkerImage again = ensure(p, null, "h", Variant.PLAIN);
        assertThat(again.id()).isEqualTo(c.id());
        assertThat(again.taskId()).isNull();
        assertThat(images.current(p, Variant.PLAIN).orElseThrow().id()).isEqualTo(c.id());
        assertThat(images.current(p, Variant.PLAIN).orElseThrow().baseDigest()).isEqualTo("sha256:abc");
    }

    @Test
    void aCandidateSeenAgainAsACandidateKeepsItsTask() {
        UUID p = project();
        UUID t = task();
        WorkerImage c = ensure(p, t, "h", Variant.PLAIN);
        assertThat(ensure(p, t, "h", Variant.PLAIN).taskId()).isEqualTo(t);
        assertThat(ensure(p, t, "h", Variant.PLAIN).id()).isEqualTo(c.id());
    }

    @Test
    void heldUntilOneIsReady() {
        UUID p = project();
        assertThat(images.held(p, Variant.PLAIN)).isFalse();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        assertThat(images.held(p, Variant.PLAIN)).isTrue();
        assertThat(images.held(p, Variant.DOCKER)).isFalse();
        images.ready(a.id(), "sha256:x");
        assertThat(images.held(p, Variant.PLAIN)).isFalse();
    }

    @Test
    void aCandidateDoesNotHold() {
        UUID p = project();
        ensure(p, task(), "h", Variant.PLAIN);
        assertThat(images.held(p, Variant.PLAIN)).isFalse();
    }

    @Test
    void retireReleasesTheHold() {
        UUID p = project();
        ensure(p, null, "h", Variant.PLAIN);
        assertThat(images.retire(p)).isEqualTo(1);
        assertThat(images.held(p, Variant.PLAIN)).isFalse();
        assertThat(images.current(p, Variant.PLAIN)).isEmpty();
        assertThat(images.retire(p)).isZero();
    }

    @Test
    void removedRowComesBackAsBuilding() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        images.startBuild(a.id(), null);
        images.failed(a.id(), WorkerImage.DETERMINISTIC, "boom");
        images.retire(p);
        WorkerImage back = ensure(p, null, "h", Variant.PLAIN);
        assertThat(back.id()).isEqualTo(a.id());
        assertThat(back.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(back.attempts()).isZero();
        assertThat(back.failureKind()).isNull();
        assertThat(back.logTail()).isNull();
    }

    @Test
    void startBuildCountsAttempts() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        assertThat(images.startBuild(a.id(), null)).isTrue();
        assertThat(images.findById(a.id()).orElseThrow().attempts()).isEqualTo(1);
        OffsetDateTime next = OffsetDateTime.now().minusSeconds(1);
        images.retrying(a.id(), next, "tail");
        assertThat(images.dueRetries(OffsetDateTime.now()).stream().map(WorkerImage::id)).contains(a.id());
        assertThat(images.startBuild(a.id(), null)).isTrue();
        assertThat(images.findById(a.id()).orElseThrow().attempts()).isEqualTo(2);
        images.ready(a.id(), "sha256:y");
        assertThat(images.startBuild(a.id(), null)).isFalse();
        assertThat(images.findById(a.id()).orElseThrow().attempts()).isEqualTo(2);
    }

    private Run runningRun() {
        return runs.insertRunning(RunKind.IMAGE_BUILD, "image_build", null, "w", java.time.Duration.ofMinutes(5), null);
    }

    @Test
    void aRunningRetryIsNotDueAndCannotStartTwice() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        images.retrying(a.id(), OffsetDateTime.now().minusSeconds(1), "t");
        assertThat(images.dueRetries(OffsetDateTime.now()).stream().map(WorkerImage::id)).contains(a.id());
        Run run = runningRun();
        assertThat(images.startBuild(a.id(), run.id())).isTrue();
        WorkerImage started = images.findById(a.id()).orElseThrow();
        assertThat(started.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(started.nextAttemptAt()).isNull();
        assertThat(images.dueRetries(OffsetDateTime.now()).stream().map(WorkerImage::id)).doesNotContain(a.id());
        assertThat(images.startBuild(a.id(), runningRun().id())).isFalse();
        assertThat(images.findById(a.id()).orElseThrow().attempts()).isEqualTo(1);
        runs.finish(run.id(), RunStatus.FAILED, "x", BigDecimal.ZERO, 0, 0, 0, null);
        assertThat(images.startBuild(a.id(), runningRun().id())).isTrue();
    }

    @Test
    void buildingWithEndedRunIsFound() {
        UUID p = project();
        WorkerImage ended = ensure(p, null, "h1", Variant.PLAIN);
        WorkerImage live = ensure(p, null, "h2", Variant.PLAIN);
        Run endedRun = runningRun();
        images.startBuild(ended.id(), endedRun.id());
        images.startBuild(live.id(), runningRun().id());
        assertThat(images.buildingWithEndedRun().stream().map(WorkerImage::id)).doesNotContain(ended.id(), live.id());
        runs.finish(endedRun.id(), RunStatus.FAILED, "x", BigDecimal.ZERO, 0, 0, 0, null);
        assertThat(images.buildingWithEndedRun().stream().map(WorkerImage::id))
                .contains(ended.id()).doesNotContain(live.id());
    }

    @Test
    void readyClearsTheLastFailure() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        images.retrying(a.id(), OffsetDateTime.now(), "old tail");
        images.ready(a.id(), "sha256:q");
        WorkerImage r = images.findById(a.id()).orElseThrow();
        assertThat(r.logTail()).isNull();
        assertThat(r.failureKind()).isNull();
    }

    @Test
    void unknownIsAFailureKind() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        images.retrying(a.id(), OffsetDateTime.now().plusMinutes(1), "t");
        images.failed(a.id(), WorkerImage.UNKNOWN, "t");
        assertThat(images.findById(a.id()).orElseThrow().failureKind()).isEqualTo(WorkerImage.UNKNOWN);
    }

    @Test
    void removeCandidatesAndMarkRemoved() {
        UUID p = project();
        UUID t = task();
        WorkerImage c = ensure(p, t, "h", Variant.PLAIN);
        WorkerImage b = ensure(p, null, "h2", Variant.PLAIN);
        assertThat(images.removeCandidates(t)).isEqualTo(1);
        assertThat(images.findById(c.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);
        images.markRemoved(b.id());
        assertThat(images.findById(b.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);
    }

    @Test
    void statusChangeNotifies() throws Exception {
        UUID p = project();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("LISTEN image_changed");
            WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
            images.ready(a.id(), "sha256:z");
            PGNotification[] got = c.unwrap(PGConnection.class).getNotifications(5000);
            assertThat(got).isNotNull();
            assertThat(java.util.Arrays.stream(got).map(PGNotification::getParameter)).contains(p.toString());
        }
    }

    @Test
    void aLateEndDoesNotBringARemovedImageBack() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        Run run = runningRun();
        images.startBuild(a.id(), run.id());
        images.markRemoved(a.id());

        assertThat(images.ready(a.id(), run.id(), "sha256:late")).isFalse();
        assertThat(images.retrying(a.id(), run.id(), OffsetDateTime.now(), WorkerImage.TRANSIENT, "t")).isFalse();
        assertThat(images.failed(a.id(), run.id(), WorkerImage.DETERMINISTIC, "t")).isFalse();
        assertThat(images.giveBack(a.id(), run.id(), OffsetDateTime.now())).isFalse();
        assertThat(images.findById(a.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);
    }

    @Test
    void aStaleRunDoesNotOverwriteANewerBuild() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        Run stale = runningRun();
        images.startBuild(a.id(), stale.id());
        runs.finish(stale.id(), RunStatus.FAILED, "lease_expired", BigDecimal.ZERO, 0, 0, 0, null);
        Run current = runningRun();
        assertThat(images.startBuild(a.id(), current.id())).isTrue();

        assertThat(images.retrying(a.id(), stale.id(), OffsetDateTime.now(), WorkerImage.TRANSIENT, "old")).isFalse();
        assertThat(images.giveBack(a.id(), stale.id(), OffsetDateTime.now())).isFalse();
        WorkerImage still = images.findById(a.id()).orElseThrow();
        assertThat(still.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(still.runId()).isEqualTo(current.id());
        assertThat(still.attempts()).isEqualTo(2);

        assertThat(images.ready(a.id(), current.id(), "sha256:new")).isTrue();
        assertThat(images.findById(a.id()).orElseThrow().status()).isEqualTo(WorkerImage.READY);
    }

    @Test
    void giveBackReturnsTheAttemptAndKeepsTheLastFailure() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        Run first = runningRun();
        images.startBuild(a.id(), first.id());
        assertThat(images.retrying(a.id(), first.id(), OffsetDateTime.now(), WorkerImage.UNKNOWN, "odd")).isTrue();
        runs.finish(first.id(), RunStatus.FAILED, "x", BigDecimal.ZERO, 0, 0, 0, null);
        Run second = runningRun();
        images.startBuild(a.id(), second.id());
        OffsetDateTime next = OffsetDateTime.now().plusMinutes(2);

        assertThat(images.giveBack(a.id(), second.id(), next)).isTrue();

        WorkerImage back = images.findById(a.id()).orElseThrow();
        assertThat(back.status()).isEqualTo(WorkerImage.RETRYING);
        assertThat(back.attempts()).isEqualTo(1);
        assertThat(back.failureKind()).isEqualTo(WorkerImage.UNKNOWN);
        assertThat(back.logTail()).isEqualTo("odd");
        assertThat(back.nextAttemptAt()).isCloseTo(next, org.assertj.core.api.Assertions.within(1,
                java.time.temporal.ChronoUnit.SECONDS));
    }

    @Test
    void aRunRemovesOnlyItsOwnBuildingImage() {
        UUID p = project();
        WorkerImage a = ensure(p, null, "h", Variant.PLAIN);
        Run stale = runningRun();
        images.startBuild(a.id(), stale.id());
        runs.finish(stale.id(), RunStatus.FAILED, "x", BigDecimal.ZERO, 0, 0, 0, null);
        Run current = runningRun();
        images.startBuild(a.id(), current.id());

        assertThat(images.markRemoved(a.id(), stale.id())).isFalse();
        assertThat(images.findById(a.id()).orElseThrow().status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(images.markRemoved(a.id(), current.id())).isTrue();
        assertThat(images.findById(a.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);
    }
}
