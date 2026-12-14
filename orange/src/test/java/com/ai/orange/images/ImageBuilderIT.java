package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.harness.container.ContainerTestSupport.containersOf;
import static com.ai.orange.harness.container.ContainerTestSupport.docker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunEventRepository;
import com.ai.orange.run.RunEventRow;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.worktree.Git;
import com.ai.orange.json.Json;
import com.ai.orange.mcp.EventLines;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code image_build} run (spec §6.4) on the host builder: a project whose {@code worker-image} is the test
 * image, the test layer as orange's layer, a fragment per test. Real Docker, no sysbox, no model.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ImageBuilderIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("image-it-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("image-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("image-mirrors-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.images.builder", () -> "host");
        r.add("orange.images.layer", () -> "worker-test/orange-layer.Dockerfile");
        // A lost lease is noticed within a second.
        r.add("orange.runs.heartbeat", () -> "1s");
    }

    @Autowired ImageBuilder builder;
    @Autowired WorkerImageRepository images;
    @Autowired RunRepository runs;
    @Autowired RunEventRepository runEvents;
    @Autowired RunsProperties runsProps;
    @Autowired RunWorkspaces workspaces;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired SpaceService space;
    @Autowired DSLContext dsl;

    private final List<String> tags = new ArrayList<>();

    @AfterEach
    void removeImages() {
        for (String tag : tags) {
            try {
                docker("image", "rm", "--force", tag);
            } catch (RuntimeException ignored) {
                // never built
            }
        }
    }

    record Fixture(Project project, RepoKey key, String head, WorkerImage image, UUID runId) {}

    /** A project on the test image whose {@code .orange/worker.Dockerfile} is {@code fragment}, and its build queued. */
    Fixture queued(String fragment) {
        return queued(fragment, null);
    }

    Fixture queued(String fragment, Map<String, String> links) {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("images/r" + name);
        GITHUB.commit(key, "main", ImageInputs.FRAGMENT, fragment + "\n");
        if (links != null) {
            GITHUB.commit(key, "main", ".orange/real.txt", "real\n");
            links.forEach((link, target) -> commitLink(key, link, target));
        }
        String head = GITHUB.head(key, "main");
        Project p = projects.insert("image-" + name, Project.ACTIVE, null);
        repos.insertIfAbsent(p.id(), key, "main");
        space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(ContainerTestSupport.image()),
                SpaceService.Author.USER);

        // The inputs as orange derives them, from a checkout of the head.
        Path dir = RunTestSupport.tempDir("image-inputs-");
        ImageInputs.Inputs inputs;
        Detection d;
        try {
            Path clone = workspaces.cloneRef(GITHUB.bare(key), "refs/heads/main", dir);
            d = ImageDetector.detect(clone, ContainerTestSupport.image(), List.of());
            inputs = ImageInputs.of(clone, d, Variant.PLAIN, builder.layer());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            workspaces.discard(dir);
        }
        assertThat(inputs.refusal()).isEmpty();
        String tag = inputs.tag(p.id(), Variant.PLAIN);
        tags.add(tag);
        WorkerImage image = images.ensure(p.id(), null, inputs.hash(), Variant.PLAIN, tag, "convention",
                ContainerTestSupport.image(), head, d.notes());
        UUID runId = builder.queue(p.id(), null, head, image);
        assertThat(runId).isNotNull();
        return new Fixture(p, key, head, images.findById(image.id()).orElseThrow(), runId);
    }

    /** Claims the queued run, as the scheduler would. */
    Run claim(UUID runId) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(runId).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).as("the build's run is queued").isEqualTo(1);
        return runs.findById(runId).orElseThrow();
    }

    RunResult build(Fixture f) {
        return builder.execute(claim(f.runId()));
    }

    WorkerImage record(Fixture f) {
        return images.findById(f.image().id()).orElseThrow();
    }

    List<RunEventRow> buildLog(UUID runId) {
        return runEvents.findByRunSince(runId, 0, 500).stream().filter(e -> ImageBuilder.BUILD_LOG.equals(e.type())).toList();
    }

    @Test
    void buildsLoadsAndPassesTheSmokeChecks() throws Exception {
        Fixture f = queued("RUN echo built-by-orange > /etc/orange-test");
        assertThat(f.image().status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(f.image().attempts()).isEqualTo(1);
        assertThat(f.image().runId()).isEqualTo(f.runId());
        Run queued = runs.findById(f.runId()).orElseThrow();
        assertThat(queued.taskId()).isNull();
        assertThat(queued.priority()).isEqualTo(ImageBuilder.PRIORITY);
        JsonNode input = Json.mapper().readTree(queued.input().data());
        assertThat(input.path("image_id").asText()).isEqualTo(f.image().id().toString());
        assertThat(input.path("hash").asText()).isEqualTo(f.image().inputsHash());
        assertThat(input.path("variant").asText()).isEqualTo("plain");
        assertThat(input.path("head_sha").asText()).isEqualTo(f.head());
        assertThat(input.path("project_id").asText()).isEqualTo(f.project().id().toString());
        assertThat(input.has("task_id")).isFalse();

        RunResult result = build(f);

        assertThat(result.status()).as(String.valueOf(result.reason())).isEqualTo(RunStatus.SUCCEEDED);
        WorkerImage ready = record(f);
        assertThat(ready.status()).as(ready.logTail()).isEqualTo(WorkerImage.READY);
        assertThat(ready.failureKind()).isNull();
        assertThatCode(() -> docker("image", "inspect", f.image().tag())).doesNotThrowAnyException();
        assertThat(docker("run", "--rm", "--entrypoint", "/opt/orange/bin/entry", f.image().tag(), "cat", "/etc/orange-test"))
                .contains("built-by-orange");
        assertThat(runs.findById(f.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        List<RunEventRow> log = buildLog(f.runId());
        assertThat(log).isNotEmpty();
        // orange_tail words each as the line itself.
        assertThat(log).extracting(e -> EventLines.text(e.type(), e.payload().data()))
                .contains("orange: " + f.image().tag() + " passed the smoke checks");
        assertThat(containersOf(f.runId())).isEmpty();
        assertThat(RUN_ROOT.resolve(f.runId().toString())).doesNotExist();
    }

    @Test
    void aRunThatFailsIsDeterministic() {
        Fixture f = queued("RUN exit 3");

        RunResult result = build(f);

        assertThat(result.status()).isEqualTo(RunStatus.FAILED);
        WorkerImage failed = record(f);
        assertThat(failed.status()).isEqualTo(WorkerImage.FAILED);
        assertThat(failed.failureKind()).isEqualTo(WorkerImage.DETERMINISTIC);
        assertThat(failed.logTail()).contains("exit code: 3");
        assertThat(failed.logTail().lines().count()).isLessThanOrEqualTo(ImageBuilder.LOG_TAIL_LINES);
        assertThat(failed.nextAttemptAt()).isNull();
        assertThat(containersOf(f.runId())).isEmpty();
    }

    @Test
    void aFragmentThatRemovesGitFailsTheSmokeCheck() {
        Fixture f = queued("RUN rm -f $(command -v git)");

        build(f);

        WorkerImage failed = record(f);
        assertThat(failed.status()).as(failed.logTail()).isEqualTo(WorkerImage.FAILED);
        assertThat(failed.failureKind()).isEqualTo(WorkerImage.DETERMINISTIC);
        assertThat(failed.logTail()).contains("smoke: git");
        // Nothing starts from an image that failed its checks.
        assertThat(docker("image", "ls", "-q", f.image().tag()).strip()).isEmpty();
        assertThat(containersOf(f.runId())).isEmpty();
    }

    @Test
    void aFragmentThatBreaksExitCodesFails() {
        // /bin/sh becomes a script that exits 0 whatever it is asked: so does every RUN after it, and orange's entrypoint.
        Fixture f = queued("RUN printf '#!/bin/busybox true\\n' > /bin/sh.orange && chmod 0755 /bin/sh.orange"
                + " && mv /bin/sh.orange /bin/sh");

        build(f);

        WorkerImage failed = record(f);
        assertThat(failed.status()).as(failed.logTail()).isEqualTo(WorkerImage.FAILED);
        assertThat(failed.failureKind()).isEqualTo(WorkerImage.DETERMINISTIC);
        assertThat(failed.logTail()).contains("smoke: exit 7");
    }

    @Test
    void aTransientFailureRetries() {
        Fixture f = queued("RUN echo \"Temporary failure resolving 'deb.debian.org'\" && exit 100");

        OffsetDateTime before = OffsetDateTime.now();
        build(f);

        WorkerImage retrying = record(f);
        assertThat(retrying.status()).as(retrying.logTail()).isEqualTo(WorkerImage.RETRYING);
        assertThat(retrying.failureKind()).isEqualTo(WorkerImage.TRANSIENT);
        assertThat(retrying.attempts()).isEqualTo(1);
        assertThat(retrying.nextAttemptAt()).isBetween(before.plus(Duration.ofMinutes(2)).minusSeconds(5),
                OffsetDateTime.now().plus(Duration.ofMinutes(2)).plusSeconds(5));
        assertThat(dsl.fetchCount(ATTENTION_ITEMS, ATTENTION_ITEMS.KIND.eq("worker_image_failed")
                .and(ATTENTION_ITEMS.PROJECT_ID.eq(f.project().id())))).as("no item before the fourth attempt").isZero();
    }

    @Test
    void aCancelLeavesNoContainer() throws Exception {
        Fixture f = queued("RUN sleep 60");
        CompletableFuture<RunResult> result = startAndWaitForSleep(f.runId());
        assertThat(builder.cancel(f.runId())).isTrue();
        RunResult ended = result.get(90, TimeUnit.SECONDS);

        assertThat(ended.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(runs.findById(f.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(containersOf(f.runId())).isEmpty();
        WorkerImage retrying = record(f);
        assertThat(retrying.status()).isEqualTo(WorkerImage.RETRYING);
        // A stop is no attempt of the image.
        assertThat(retrying.attempts()).isZero();
        assertThat(retrying.failureKind()).isNull();
        assertThat(docker("image", "ls", "-q", f.image().tag()).strip()).isEmpty();
        assertThat(builder.cancel(f.runId())).as("nothing left to cancel").isFalse();
    }

    /** Starts the queued build on a thread of its own and waits until it sleeps in its fragment. */
    CompletableFuture<RunResult> startAndWaitForSleep(UUID runId) throws InterruptedException {
        Run run = claim(runId);
        CompletableFuture<RunResult> result = CompletableFuture.supplyAsync(() -> builder.execute(run));
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (buildLog(runId).stream().noneMatch(e -> e.payload().data().contains("sleep 60"))) {
            assertThat(System.nanoTime()).as("the build reached its sleep").isLessThan(deadline);
            assertThat(result).isNotDone();
            Thread.sleep(200);
        }
        return result;
    }

    @Test
    void cancelsNeverMakeTheImageFail() throws Exception {
        Fixture f = queued("RUN sleep 60");
        UUID runId = f.runId();
        for (int i = 1; i <= 4; i++) {
            CompletableFuture<RunResult> result = startAndWaitForSleep(runId);
            assertThat(builder.cancel(runId)).isTrue();
            assertThat(result.get(90, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
            WorkerImage after = record(f);
            assertThat(after.status()).as("after cancel " + i).isEqualTo(WorkerImage.RETRYING);
            assertThat(after.attempts()).as("after cancel " + i).isZero();
            assertThat(after.nextAttemptAt()).isAfter(OffsetDateTime.now().plusMinutes(1));
            if (i < 4) runId = builder.queue(f.project().id(), null, f.head(), after);
        }
        assertThat(dsl.fetchCount(ATTENTION_ITEMS, ATTENTION_ITEMS.KIND.eq("worker_image_failed")
                .and(ATTENTION_ITEMS.PROJECT_ID.eq(f.project().id())))).isZero();
    }

    @Test
    void aLostLeaseGivesTheAttemptBackAndLeavesNoContainer() throws Exception {
        Fixture f = queued("RUN sleep 60");
        CompletableFuture<RunResult> result = startAndWaitForSleep(f.runId());
        // The reaper's move: the row first.
        runs.finish(f.runId(), RunStatus.FAILED, "lease_expired", java.math.BigDecimal.ZERO, 0, 0, 0, null);

        RunResult ended = result.get(90, TimeUnit.SECONDS);

        assertThat(ended.reason()).isEqualTo("lease_expired");
        assertThat(containersOf(f.runId())).isEmpty();
        WorkerImage after = record(f);
        assertThat(after.status()).isEqualTo(WorkerImage.RETRYING);
        assertThat(after.attempts()).isZero();
    }

    @Test
    void aFailedSmokeCheckIsDeterministicWhateverTheBuildLogged() {
        Fixture f = queued("RUN echo 'Connection reset by peer' && rm -f $(command -v git)");

        build(f);

        WorkerImage failed = record(f);
        assertThat(failed.status()).as(failed.logTail()).isEqualTo(WorkerImage.FAILED);
        assertThat(failed.failureKind()).isEqualTo(WorkerImage.DETERMINISTIC);
        assertThat(failed.logTail()).contains("smoke: git").contains("Connection reset by peer");
        assertThat(failed.logTail().lines().count()).isLessThanOrEqualTo(ImageBuilder.LOG_TAIL_LINES);
    }

    @Test
    void contextHoldsNoLink() {
        Fixture f = queued("COPY . /orange-ctx/", Map.of(".orange/x", "/etc/hostname"));

        RunResult result = build(f);

        assertThat(result.status()).as(record(f).logTail()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(docker("run", "--rm", "--entrypoint", "/opt/orange/bin/entry", f.image().tag(), "sh", "-c",
                "test -e /orange-ctx/real.txt && test ! -e /orange-ctx/x && echo no-link")).contains("no-link");
    }

    @Test
    void inputsThatMovedAreBuiltUnderTheirOwnRecord() {
        Fixture f = queued("RUN true");
        // The base moves before the build starts: the run's head now holds other inputs than its record.
        String moved = GITHUB.commit(f.key(), "main", ImageInputs.FRAGMENT, "RUN echo moved\n");
        dsl.update(RUNS).set(RUNS.INPUT, org.jooq.JSONB.valueOf(runs.findById(f.runId()).orElseThrow().input().data()
                .replace(f.head(), moved))).where(RUNS.ID.eq(f.runId())).execute();

        RunResult result = build(f);

        assertThat(result.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(record(f).status()).isEqualTo(WorkerImage.REMOVED);
        WorkerImage next = images.findAll().stream()
                .filter(i -> i.projectId().equals(f.project().id()) && !i.id().equals(f.image().id()))
                .findFirst().orElseThrow();
        tags.add(next.tag());
        assertThat(next.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(next.headSha()).isEqualTo(moved);
        assertThat(next.runId()).isNotNull().isNotEqualTo(f.runId());
        assertThat(runs.findById(next.runId()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        assertThat(buildLog(f.runId())).extracting(e -> e.payload().data()).anyMatch(l -> l.contains(next.tag()));
    }

    @Test
    void aRepoThatStaysAwayFailsAtTheFourthAttempt() {
        Fixture f = queued("RUN true");
        String missing = "0".repeat(40);
        UUID runId = f.runId();
        // The mirror has no such commit, and fetching does not bring it: the repo's own trouble, as with a revoked token.
        dsl.update(RUNS).set(RUNS.INPUT, org.jooq.JSONB.valueOf(runs.findById(runId).orElseThrow().input().data()
                .replace(f.head(), missing))).where(RUNS.ID.eq(runId)).execute();
        for (int i = 1; i <= 4; i++) {
            RunResult result = builder.execute(claim(runId));
            assertThat(result.reason()).isEqualTo("repo_unavailable");
            WorkerImage after = record(f);
            assertThat(after.attempts()).as("attempt " + i).isEqualTo(i);
            assertThat(after.failureKind()).isEqualTo(WorkerImage.TRANSIENT);
            if (i < 4) {
                assertThat(after.status()).as("attempt " + i).isEqualTo(WorkerImage.RETRYING);
                runId = builder.queue(f.project().id(), null, missing, after);
            } else {
                assertThat(after.status()).isEqualTo(WorkerImage.FAILED);
                assertThat(after.logTail()).contains("has no commit");
            }
        }
    }

    /** Commits {@code link} as a symbolic link to {@code target}. */
    private static void commitLink(RepoKey key, String link, String target) {
        Path work = RunTestSupport.tempDir("image-link-");
        try {
            FakeGithub.delete(work);
            Git.run(work.getParent(), Git.QUICK, "clone", "-q", GITHUB.bare(key).toString(), work.toString());
            Git.run(work, Git.QUICK, "config", "user.email", "gh@e");
            Git.run(work, Git.QUICK, "config", "user.name", "GH");
            Path p = work.resolve(link);
            Files.createDirectories(p.getParent());
            Files.createSymbolicLink(p, Path.of(target));
            Git.run(work, Git.QUICK, "add", "-A");
            Git.run(work, Git.QUICK, "commit", "-q", "-m", "link " + link);
            Git.run(work, Git.QUICK, "push", "-q", "origin", "main");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            FakeGithub.delete(work);
        }
    }
}
