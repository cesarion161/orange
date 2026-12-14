package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.WORKER_IMAGES;
import static com.ai.orange.harness.container.ContainerTestSupport.docker;
import static com.ai.orange.run.RunTestSupport.git;
import static com.ai.orange.run.RunTestSupport.headInput;
import static com.ai.orange.run.RunTestSupport.start;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.harness.RunSpec;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.json.Json;
import com.ai.orange.planner.PlannerService;
import com.ai.orange.project.ConventionChanged;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.TaskPlacement;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.run.WorkerRunnerHooks;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskService;
import com.ai.orange.task.TaskStatus;
import com.ai.orange.worktree.WorktreeService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A project's worker image (R5 spec §6.1, §6.4) in container mode, on the host builder with the test layer: the
 * project's repo is a bare repo standing in for GitHub, its {@code worker-image} the test image, its fragment
 * the test's. Real Docker, no sysbox, no model.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ProjectImagesIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("project-images-it-");
    static final Path BASE_REPO = RunTestSupport.baseRepo();
    static final Path WORKTREES = RunTestSupport.tempDir("project-images-wt-");
    static final Path PLANS = RunTestSupport.tempDir("project-images-plans-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("project-images-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("project-images-mirrors-");
    /** Only a project image has it: the fragment writes it. */
    static final String MARKER = "/opt/orange/project-marker";
    static final String MARKED = "RUN mkdir -p /opt/orange && touch " + MARKER;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RUN_ROOT, BASE_REPO, WORKTREES);
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.images.builder", () -> "host");
        r.add("orange.images.layer", () -> "worker-test/orange-layer.Dockerfile");
        r.add("orange.planner.output-root", PLANS::toString);
    }

    @Autowired ProjectImages projectImages;
    @Autowired ImageBuilder builder;
    @Autowired WorkerImageRepository images;
    @Autowired WorkerRunner runner;
    @Autowired PlannerService planner;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired SpaceService space;
    @Autowired TaskService taskService;
    @Autowired TaskRepository tasks;
    @Autowired WorktreeService worktrees;
    @Autowired AttentionRepository attention;
    @Autowired SchedulerPause pause;
    @Autowired DSLContext dsl;
    @Autowired ContainerRuntime containers;
    @Autowired com.ai.orange.run.RunHolds holds;

    /** The specs the runner started, by run. */
    final Map<UUID, RunSpec> started = new ConcurrentHashMap<>();

    @BeforeEach
    void watch() {
        pause.resume();
        WorkerRunnerHooks.onStart(runner, spec -> started.put(spec.runId(), spec));
    }

    @AfterEach
    void cleanUp() {
        WorkerRunnerHooks.onStart(runner, null);
        pause.resume();
        for (WorkerImage i : images.findAll()) {
            try {
                docker("image", "rm", "--force", i.tag());
            } catch (RuntimeException ignored) {
                // never built
            }
        }
    }

    record Fixture(Project project, RepoKey key, Repo repo) {
        UUID id() {
            return project.id();
        }
    }

    /** An active project on the test image whose {@code .orange/worker.Dockerfile} is {@code fragment}. */
    Fixture project(String fragment) {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("images/p" + name);
        GITHUB.commit(key, "main", ImageInputs.FRAGMENT, fragment + "\n");
        Project p = projects.insert("project-image-" + name, Project.ACTIVE, null);
        Repo repo = repos.insertIfAbsent(p.id(), key, "main");
        space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(ContainerTestSupport.image()),
                SpaceService.Author.USER);
        return new Fixture(p, key, repo);
    }

    /** A new commit of the fragment on the project's base. */
    void fragment(Fixture f, String fragment) {
        GITHUB.commit(f.key(), "main", ImageInputs.FRAGMENT, fragment + "\n");
    }

    /** A running task of the project whose implement runs say what they can see. */
    Task task(Fixture f) {
        return task(f, "[[fake:probe]]");
    }

    Task task(Fixture f, String description) {
        Task t = taskService.createGraph(List.of(new TaskDef("t-" + UUID.randomUUID(), "Add a greeting",
                description, "implementer", null, null, new TaskPlacement(f.id(), f.repo().id()))), List.of())
                .getFirst();
        tasks.transitionStatus(t.id(), TaskStatus.READY, TaskStatus.RUNNING);
        return tasks.findById(t.id()).orElseThrow();
    }

    /** An implement run of {@code task} that says whether it can see the marker. */
    RunResult implement(Task task) {
        ObjectNode input = Json.mapper().createObjectNode();
        input.putArray("feedback").addObject().put("source", "test").put("summary", "Say what you can see.")
                .put("detail", "probe: " + MARKER + "\n");
        return runner.execute(start(runs, runsProps, task.id(), RunKind.IMPLEMENT, task.role(), input.toString()));
    }

    static String probe(RunResult result) {
        try {
            return Files.readString(RUN_ROOT.resolve(result.runId() + "/claude-config/fake-probe.txt"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The project's base image of this variant whose build is queued. */
    WorkerImage queued(Fixture f) {
        return images.findAll().stream()
                .filter(i -> i.projectId().equals(f.id()) && i.taskId() == null && i.variant() == Variant.PLAIN
                        && WorkerImage.BUILDING.equals(i.status()) && i.runId() != null
                        && runs.findById(i.runId()).orElseThrow().status() == RunStatus.QUEUED)
                .findFirst().orElseThrow(() -> new AssertionError("no build of " + f.project().name() + " is queued"));
    }

    /** Claims the queued run, as the scheduler would. */
    Run claim(UUID runId) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(runId).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).as("the run is queued").isEqualTo(1);
        return runs.findById(runId).orElseThrow();
    }

    /** Runs the project's queued build; the image as it ended. */
    WorkerImage build(Fixture f) {
        return build(queued(f));
    }

    /** Runs the queued build of {@code image}; the image as it ended. */
    WorkerImage build(WorkerImage image) {
        builder.execute(claim(image.runId()));
        return images.findById(image.id()).orElseThrow();
    }

    /** The project's base row the base asks for now. */
    WorkerImage wanted(Fixture f) {
        return images.wanted(f.id(), Variant.PLAIN).orElseThrow();
    }


    List<AttentionItem> unresolved(Fixture f) {
        return attention.findUnresolved(Set.of(AttentionItem.WORKER_IMAGE_FAILED)).stream()
                .filter(i -> f.id().equals(i.projectId())).toList();
    }

    @Test
    void firstImageHoldsRunsThenRunsOnIt() {
        Fixture f = project(MARKED);
        Task task = task(f);

        projectImages.ensure(f.id());

        assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("no image yet: its runs wait").isTrue();
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).isEmpty();
        WorkerImage ready = build(f);
        assertThat(ready.status()).as(ready.logTail()).isEqualTo(WorkerImage.READY);
        assertThat(ready.tag()).startsWith("orange-project-" + f.id().toString().substring(28) + ":plain-");
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();

        RunResult result = implement(task);

        assertThat(result.status()).as(String.valueOf(result.reason())).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(probe(result)).contains(MARKER + "=visible");
        assertThat(started.get(result.runId()).sandbox().image()).isEqualTo(ready.tag());
        assertThat(images.findById(ready.id()).orElseThrow().lastUsedAt()).as("its use is recorded").isNotNull();
    }

    @Test
    void aDeterministicFailureFilesOneItemAndAFixResolvesIt() {
        Fixture f = project("RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);
        assertThat(unresolved(f)).hasSize(1);
        AttentionItem first = unresolved(f).getFirst();
        assertThat(first.urgency()).isEqualTo(AttentionItem.NORMAL);
        assertThat(first.body()).contains("exit code: 3").contains("nothing: its runs wait");
        // A failed image is never built again.
        projectImages.ensure(f.id());
        assertThat(images.findAll().stream().filter(i -> i.projectId().equals(f.id()))).hasSize(1);

        fragment(f, "RUN exit 4");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);

        assertThat(unresolved(f)).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(first.id());
            assertThat(item.dedupeKey()).isEqualTo(first.dedupeKey());
            assertThat(item.body()).isNotEqualTo(first.body()).contains("exit code: 4");
        });

        fragment(f, "RUN true");
        projectImages.ensure(f.id());
        WorkerImage ready = build(f);
        assertThat(ready.status()).as(ready.logTail()).isEqualTo(WorkerImage.READY);

        assertThat(unresolved(f)).isEmpty();
        AttentionItem resolved = attention.findById(first.id()).orElseThrow();
        assertThat(resolved.resolvedBy()).isEqualTo("orange");
        assertThat(resolved.resolution()).startsWith("built orange-project-").isEqualTo("built " + ready.tag());
    }

    @Test
    void meanwhileTheLastReadyImageIsUsed() {
        Fixture f = project("RUN true");
        projectImages.ensure(f.id());
        WorkerImage first = build(f);
        assertThat(first.status()).isEqualTo(WorkerImage.READY);

        fragment(f, "RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);

        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).contains(first.tag());
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();
        assertThat(unresolved(f)).singleElement().satisfies(item ->
                assertThat(item.body()).contains("still the image from"));
    }

    @Test
    void aTransientFailureRetriesAndFilesNothing() {
        Fixture f = project("RUN echo \"Temporary failure resolving 'deb.debian.org'\" && exit 100");
        projectImages.ensure(f.id());
        WorkerImage retrying = build(f);
        assertThat(retrying.status()).as(retrying.logTail()).isEqualTo(WorkerImage.RETRYING);
        dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.NEXT_ATTEMPT_AT, OffsetDateTime.now().minusMinutes(1))
                .where(WORKER_IMAGES.ID.eq(retrying.id())).execute();

        projectImages.sweep();

        WorkerImage again = images.findById(retrying.id()).orElseThrow();
        assertThat(again.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(again.attempts()).isEqualTo(2);
        assertThat(again.runId()).isNotEqualTo(retrying.runId());
        assertThat(runs.findById(again.runId()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        assertThat(unresolved(f)).isEmpty();
    }

    @Test
    void aBuildEndedByARestartRetries() {
        Fixture f = project("RUN true");
        projectImages.ensure(f.id());
        WorkerImage building = queued(f);
        claim(building.runId());
        // The reaper's move at the next start: the run is failed, and nobody recorded the image.
        runs.finish(building.runId(), RunStatus.FAILED, "coordinator_restart", BigDecimal.ZERO, 0, 0, 0, null);

        projectImages.sweep();

        WorkerImage after = images.findById(building.id()).orElseThrow();
        assertThat(after.status()).isEqualTo(WorkerImage.RETRYING);
        assertThat(after.attempts()).as("a restart is no attempt").isZero();
        assertThat(after.nextAttemptAt()).isAfter(OffsetDateTime.now());
        assertThat(unresolved(f)).isEmpty();
    }

    @Test
    void settingWorkerImageDefaultReleasesTheRuns() {
        Fixture f = project(MARKED);
        Task task = task(f);
        projectImages.ensure(f.id());
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isTrue();

        space.setConvention(f.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf("default"),
                SpaceService.Author.USER);
        // What the listener does after the commit, here and now (the run loop is off in tests).
        projectImages.changed(new ConventionChanged(f.id(), WorkConventions.WORKER_IMAGE));

        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).isEmpty();
        RunResult result = implement(task);
        assertThat(result.status()).as(String.valueOf(result.reason())).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(started.get(result.runId()).sandbox().image()).as("the default image").isNull();
        assertThat(probe(result)).contains(MARKER + "=hidden");
    }

    @Test
    void aMissingProjectImageIsImageUnavailable() {
        Fixture f = project(MARKED);
        Task task = task(f);
        projectImages.ensure(f.id());
        WorkerImage ready = build(f);
        assertThat(ready.status()).as(ready.logTail()).isEqualTo(WorkerImage.READY);
        docker("rmi", "-f", ready.tag());

        RunResult result = implement(task);

        assertThat(result.status()).isEqualTo(RunStatus.FAILED);
        assertThat(result.reason()).isEqualTo("image_unavailable");
        assertThat(pause.current()).as("one project's image pauses nothing").isEmpty();
        assertThat(tasks.findById(task.id()).orElseThrow().failures()).isZero();
        WorkerImage after = images.findById(ready.id()).orElseThrow();
        assertThat(after.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(after.runId()).isNotEqualTo(ready.runId());
        assertThat(runs.findById(after.runId()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isTrue();
    }

    @Test
    void planAndReviewUseTheDefault() throws Exception {
        Fixture f = project(MARKED);
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).isPresent();

        // A diff review of the project's task.
        Task task = task(f, "Print hello.");
        Path wt = worktrees.ensure(task.id());
        Files.writeString(wt.resolve("orange-fake.txt"), "hello from the task\n");
        git(wt, "add", "-A");
        git(wt, "-c", "user.email=t@e", "-c", "user.name=T", "commit", "-q", "-m", "task: hello");
        tasks.recordHead(task.id(), "orange/" + task.id(), git(wt, "rev-parse", "HEAD"));
        tasks.transitionStatus(task.id(), TaskStatus.RUNNING, TaskStatus.VERIFYING);
        RunResult review = runner.execute(start(runs, runsProps, task.id(), RunKind.DIFF_REVIEW, "reviewer",
                headInput(git(wt, "rev-parse", "HEAD"))));
        assertThat(review.status()).as(String.valueOf(review.reason())).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(dockerImage(started.get(review.runId()))).as("a review needs no toolchain")
                .isEqualTo(containers.settings().image());

        // A plan.
        Path dir = PLANS.resolve(UUID.randomUUID().toString());
        Files.createDirectories(dir.resolve("repo"));
        Files.writeString(dir.resolve("repo").resolve("README.md"), "the project\n");
        PlannerService.PlanResult plan = planner.plan(dir, "Build it. [[fake:plan]]");
        assertThat(plan.status()).isEqualTo("success");
        assertThat(dockerImage(started.get(plan.runId()))).as("a plan needs no toolchain")
                .isEqualTo(containers.settings().image());
    }

    /** The image of the {@code docker run} line the run's spec makes: the first word after the options. */
    String dockerImage(RunSpec spec) throws Exception {
        assertThat(spec.sandbox()).as("a contained run").isNotNull();
        List<String> argv = containers.command(new ContainerSpec(DockerCommand.runName(spec.runId()),
                spec.sandbox().labels(), spec.cwd(), List.of(), Map.of(), Map.of(), true, List.of("claude"),
                spec.sandbox().image(), containers.settings().limits(spec.sandbox().limitsKey()), "n", false))
                .command();
        assertThat(argv).doesNotContain(images.findAll().stream().map(WorkerImage::tag).toArray(String[]::new));
        return argv.get(argv.indexOf("claude") - 1);
    }

    @Test
    void refusedInputsHoldTheRunsAndFileOneItem() {
        Fixture f = project("FROM debian:bookworm-slim");

        projectImages.ensure(f.id());

        WorkerImage refused = images.findAll().stream().filter(i -> i.projectId().equals(f.id())).findFirst()
                .orElseThrow();
        assertThat(refused.status()).isEqualTo(WorkerImage.FAILED);
        assertThat(refused.failureKind()).isEqualTo(WorkerImage.DETERMINISTIC);
        assertThat(refused.logTail()).contains("has a FROM");
        assertThat(refused.runId()).as("nothing to build").isNull();
        // No silent fallback to the default image: the runs wait, as the item says.
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isTrue();
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).isEmpty();
        assertThat(unresolved(f)).singleElement().satisfies(item ->
                assertThat(item.body()).contains("has a FROM").contains("nothing: its runs wait"));

        // Read again: nothing new to say, and nothing to build.
        AttentionItem item = unresolved(f).getFirst();
        projectImages.ensure(f.id());
        assertThat(unresolved(f)).singleElement().satisfies(i -> assertThat(i.body()).isEqualTo(item.body()));
        assertThat(images.findAll().stream().filter(i -> i.projectId().equals(f.id()))).hasSize(1);
    }

    @Test
    void aRevertToABuiltImageMakesItCurrentAgain() {
        Fixture f = project("RUN true");
        projectImages.ensure(f.id());
        WorkerImage first = build(f);
        assertThat(first.status()).isEqualTo(WorkerImage.READY);
        fragment(f, "RUN echo two");
        projectImages.ensure(f.id());
        WorkerImage second = build(f);
        assertThat(second.status()).isEqualTo(WorkerImage.READY);
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).contains(second.tag());
        fragment(f, "RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);
        assertThat(unresolved(f)).hasSize(1);
        AttentionItem open = unresolved(f).getFirst();

        // The base goes back to the first inputs, which are built.
        fragment(f, "RUN true");
        projectImages.ensure(f.id());

        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).contains(first.tag());
        assertThat(unresolved(f)).isEmpty();
        assertThat(attention.findById(open.id()).orElseThrow().resolution()).isEqualTo("built " + first.tag());
        assertThat(images.findAll().stream().filter(i -> i.projectId().equals(f.id()))
                .filter(i -> WorkerImage.BUILDING.equals(i.status()))).as("nothing is built again").isEmpty();
    }

    @Test
    void aLateBuildOfOlderInputsResolvesNothing() {
        Fixture f = project("RUN true");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        // The base moves on twice; the second inputs' build lands only after the third's failed.
        fragment(f, "RUN echo two");
        projectImages.ensure(f.id());
        WorkerImage late = wanted(f);
        fragment(f, "RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(wanted(f)).status()).isEqualTo(WorkerImage.FAILED);
        assertThat(unresolved(f)).hasSize(1);

        WorkerImage two = build(late);

        assertThat(two.status()).as(two.logTail()).isEqualTo(WorkerImage.READY);
        assertThat(unresolved(f)).as("the base's own inputs still do not build").hasSize(1);
        assertThat(projectImages.imageFor(f.id(), Variant.PLAIN)).as("meanwhile").contains(two.tag());
    }

    @Test
    void goingBackToInputsThatFailSaysSoAgainOnce() {
        Fixture f = project("RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);
        AttentionItem first = unresolved(f).getFirst();
        fragment(f, "RUN true");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        assertThat(unresolved(f)).isEmpty();

        fragment(f, "RUN exit 3");
        projectImages.ensure(f.id());

        assertThat(unresolved(f)).singleElement().satisfies(item -> assertThat(item.id()).isNotEqualTo(first.id()));
        projectImages.ensure(f.id());
        assertThat(attention.findUnresolved(Set.of(AttentionItem.WORKER_IMAGE_FAILED)).stream()
                .filter(i -> f.id().equals(i.projectId()))).hasSize(1);
        assertThat(attention.findById(first.id()).orElseThrow().status()).isEqualTo(AttentionItem.RESOLVED);
    }

    /** A base row of the variant whose build run has started, as the builder leaves it before it ends. */
    Run building(Fixture f, Variant v, String hashChar) {
        String id = f.id().toString().replace("-", "");
        WorkerImage row = images.ensure(f.id(), null, hashChar.repeat(64), v,
                "orange-project-" + id.substring(id.length() - 8) + ":" + v.dbValue() + "-" + hashChar.repeat(16),
                "dockerfile", "debian:bookworm-slim", "abc", List.of());
        Run run = runs.insertRunning(RunKind.IMAGE_BUILD, "builder", null, runsProps.workerId(), runsProps.leaseTtl(),
                org.jooq.JSONB.valueOf("{}"));
        assertThat(images.startBuild(row.id(), run.id())).isTrue();
        return run;
    }

    @Test
    void eachVariantHasItsOwnItem() {
        Fixture f = project("RUN true");
        Run docker = building(f, Variant.DOCKER, "d");
        images.failed(images.findByRun(docker.id()).orElseThrow().id(), docker.id(), WorkerImage.DETERMINISTIC,
                "the docker variant does not build");
        projectImages.after(docker, new RunResult(docker.id(), RunStatus.FAILED, "image_failed", null, null, null, BigDecimal.ZERO));
        Run plain = building(f, Variant.PLAIN, "e");
        images.failed(images.findByRun(plain.id()).orElseThrow().id(), plain.id(), WorkerImage.DETERMINISTIC,
                "the plain image does not build");
        projectImages.after(plain, new RunResult(plain.id(), RunStatus.FAILED, "image_failed", null, null, null, BigDecimal.ZERO));

        assertThat(unresolved(f)).hasSize(2);
        AttentionItem dockerItem = unresolved(f).stream().filter(i -> i.dedupeKey().contains(":docker:")).findFirst()
                .orElseThrow();
        assertThat(dockerItem.title()).contains("with Docker (evidence-docker)");
        assertThat(dockerItem.body()).contains("the docker variant does not build");

        // The plain image builds: its own item goes, the docker variant's stays.
        Run fixed = building(f, Variant.PLAIN, "f");
        images.ready(images.findByRun(fixed.id()).orElseThrow().id(), fixed.id(), "sha256:" + "0".repeat(64));
        projectImages.after(fixed, new RunResult(fixed.id(), RunStatus.SUCCEEDED, null, null, null, null,
                BigDecimal.ZERO));

        assertThat(unresolved(f)).singleElement().satisfies(i -> assertThat(i.id()).isEqualTo(dockerItem.id()));

        // And the docker variant's build resolves only its own.
        Run dockerFixed = building(f, Variant.DOCKER, "a");
        images.ready(images.findByRun(dockerFixed.id()).orElseThrow().id(), dockerFixed.id(), "sha256:" + "1".repeat(64));
        projectImages.after(dockerFixed, new RunResult(dockerFixed.id(), RunStatus.SUCCEEDED, null, null, null, null,
                BigDecimal.ZERO));
        assertThat(unresolved(f)).isEmpty();
        assertThat(attention.findById(dockerItem.id()).orElseThrow().resolution()).contains(":docker-");
    }

    @Test
    void underEvidenceDockerTheDockerVariantIsBuiltOnTheDefaultBase() throws Exception {
        Fixture f = project("RUN true");
        space.setConvention(f.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf("default"),
                SpaceService.Author.USER);
        space.setConvention(f.id(), null, WorkConventions.EVIDENCE_DOCKER, Json.mapper().readTree("true"),
                SpaceService.Author.USER);

        projectImages.ensure(f.id());

        List<WorkerImage> rows = images.findAll().stream()
                .filter(i -> i.projectId().equals(f.id()) && !WorkerImage.REMOVED.equals(i.status())).toList();
        assertThat(rows).as("the plain image is the default one").noneMatch(i -> i.variant() == Variant.PLAIN);
        assertThat(rows).singleElement().satisfies(docker -> {
            assertThat(docker.variant()).isEqualTo(Variant.DOCKER);
            assertThat(docker.baseRef()).isEqualTo(ImageInputs.DEFAULT_BASE);
            assertThat(docker.status()).isEqualTo(WorkerImage.BUILDING);
            assertThat(runs.findById(docker.runId()).orElseThrow().status()).as("its build is queued")
                    .isEqualTo(RunStatus.QUEUED);
        });
        assertThat(projectImages.held(f.id(), Variant.DOCKER)).as("evidence-docker runs wait for it").isTrue();
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();
    }

    // ── R5 final review I5: a fragment without build files ──

    /** An active project with no worker-image convention and no build files, only {@code fragment}. */
    Fixture fragmentOnly(String fragment) {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("images/f" + name);
        GITHUB.commit(key, "main", ImageInputs.FRAGMENT, fragment + "\n");
        Project p = projects.insert("fragment-only-" + name, Project.ACTIVE, null);
        Repo repo = repos.insertIfAbsent(p.id(), key, "main");
        return new Fixture(p, key, repo);
    }

    /** Commits {@code fragment} on the task's branch; its head. */
    String commitFragment(Task t, String fragment) throws Exception {
        Path wt = worktrees.ensure(t.id());
        Files.createDirectories(wt.resolve(".orange"));
        Files.writeString(wt.resolve(ImageInputs.FRAGMENT), fragment + "\n");
        git(wt, "add", "-A");
        git(wt, "-c", "user.email=t@e", "-c", "user.name=T", "commit", "-q", "-m", "the image changes");
        return git(wt, "rev-parse", "HEAD").strip();
    }

    @Test
    void aFragmentWithoutBuildFilesIsBuiltOnTheDefaultBaseAndItsChangesGetCandidates() throws Exception {
        Fixture f = fragmentOnly("RUN echo one");

        projectImages.ensure(f.id());

        WorkerImage plain = wanted(f);
        assertThat(plain.source()).isEqualTo("fragment");
        assertThat(plain.baseRef()).isEqualTo(ImageInputs.DEFAULT_BASE);
        assertThat(plain.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("its runs wait for it").isTrue();

        Task t = task(f, "change the image");
        String head = commitFragment(t, "RUN echo two");
        assertThat(projectImages.forHead(t, head, Variant.PLAIN)).as("a fragment change is a candidate")
                .isEqualTo(HeadImage.NEEDED);
        assertThat(projectImages.forHead(t, head, Variant.DOCKER)).as("so it is under evidence-docker")
                .isEqualTo(HeadImage.NEEDED);
    }

    @Test
    void underEvidenceDockerAFragmentChangeOfADefaultProjectGetsACandidate() throws Exception {
        // The docker variant was built with the fragment while a head's change of it read as the same image.
        Fixture f = fragmentOnly("RUN echo one");
        space.setConvention(f.id(), null, WorkConventions.EVIDENCE_DOCKER, Json.mapper().readTree("true"),
                SpaceService.Author.USER);
        projectImages.ensure(f.id());
        WorkerImage docker = images.wanted(f.id(), Variant.DOCKER).orElseThrow();
        assertThat(docker.source()).isEqualTo("fragment");

        Task t = task(f, "change the image");
        String head = commitFragment(t, "RUN exit 3");
        assertThat(projectImages.forHead(t, head, Variant.DOCKER)).isEqualTo(HeadImage.NEEDED);
        projectImages.buildCandidate(t, head, Variant.DOCKER);
        assertThat(projectImages.candidateFor(t.id(), head, Variant.DOCKER)).map(WorkerImage::taskId)
                .contains(t.id());
    }

    // ── R5 final review I1: no window on the default image ──

    @Test
    void aChangedWorkerImageKeepsTheImageAndAnUnreadableBaseReleasesTheRuns() throws Exception {
        Fixture f = project(MARKED);
        projectImages.ensure(f.id());
        WorkerImage ready = build(f);
        assertThat(ready.status()).as(ready.logTail()).isEqualTo(WorkerImage.READY);
        // GitHub cannot be reached: the base cannot be read again.
        Path bare = GITHUB.bare(f.key());
        Path aside = bare.resolveSibling(bare.getFileName() + ".away");
        Files.move(bare, aside);
        try {
            projectImages.askToDerive(f.id(), true);
            assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("asked: its runs wait for the derivation")
                    .isTrue();

            projectImages.ensure(f.id());

            assertThat(images.findById(ready.id()).orElseThrow().status()).as("nothing retired before the base is read")
                    .isEqualTo(WorkerImage.READY);
            // R5 final re-review N3: the hold ends; its runs go on as before R5 (and need the base themselves).
            assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("the base could not be read: no endless hold")
                    .isFalse();
        } finally {
            Files.move(aside, bare);
        }
        projectImages.ensure(f.id());

        assertThat(images.findById(ready.id()).orElseThrow().status()).as("retired and asked for again: rebuilt")
                .isEqualTo(WorkerImage.BUILDING);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isTrue();
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();
    }

    @Test
    void anActivatedProjectsRunsWaitForItsFirstDerivation() {
        Fixture f = project(MARKED);
        projectImages.askToDerive(f.id(), false);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("no rows yet, but not derived either").isTrue();

        projectImages.ensure(f.id());

        assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("now its row holds it").isTrue();
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).isFalse();
    }

    // ── R5 final review I2: the task that mends the image is verified ──

    @Test
    void aVerifyOfAHeadWhoseCandidateMendsTheImageIsNotHeld() throws Exception {
        Fixture f = project("RUN exit 3");
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.FAILED);
        assertThat(projectImages.held(f.id(), Variant.PLAIN)).as("no ready image: the project waits").isTrue();

        Task t = task(f, "mend the image");
        String head = commitFragment(t, MARKED);
        projectImages.buildCandidate(t, head, Variant.PLAIN);
        WorkerImage candidate = projectImages.candidateFor(t.id(), head, Variant.PLAIN).orElseThrow();
        assertThat(build(candidate).status()).isEqualTo(WorkerImage.READY);
        Run verify = runs.queue(t.id(), RunKind.VERIFY, "verify", 100, org.jooq.JSONB.valueOf(headInput(head)))
                .orElseThrow();
        Run implement = runs.queueDetached(RunKind.IMPLEMENT, "implementer", 100, org.jooq.JSONB.valueOf("{}"));

        assertThat(projectImages.verifiesItsOwnImage(verify.id())).isTrue();
        assertThat(holds.held(new com.ai.orange.run.RunRepository.QueuedRun(verify.id(), RunKind.VERIFY, 100,
                OffsetDateTime.now(), f.id()), new com.ai.orange.run.RunFootprints.Footprint(0, false)))
                .as("its verify runs on its candidate").isEmpty();
        assertThat(holds.held(new com.ai.orange.run.RunRepository.QueuedRun(implement.id(), RunKind.IMPLEMENT, 100,
                OffsetDateTime.now(), f.id()), new com.ai.orange.run.RunFootprints.Footprint(0, false)))
                .as("agent runs still wait for the project's image").hasValue(com.ai.orange.run.RunHolds.NO_IMAGE);
        assertThat(projectImages.imageFor(verify)).isEqualTo(candidate.tag());
        dsl.deleteFrom(RUNS).where(RUNS.ID.in(verify.id(), implement.id())).execute();
    }

    // ── R5 final review I3: a candidate docker lost is built again ──

    @Test
    void aMissingReadyCandidateIsBuiltAgainAndItsTaskWaits() throws Exception {
        Fixture f = project(MARKED);
        projectImages.ensure(f.id());
        assertThat(build(f).status()).isEqualTo(WorkerImage.READY);
        Task t = task(f, "change the image");
        String head = commitFragment(t, MARKED + " && touch /opt/orange/second");
        projectImages.buildCandidate(t, head, Variant.PLAIN);
        WorkerImage candidate = build(projectImages.candidateFor(t.id(), head, Variant.PLAIN).orElseThrow());
        assertThat(candidate.status()).as(candidate.logTail()).isEqualTo(WorkerImage.READY);
        docker("rmi", "-f", candidate.tag());

        projectImages.unavailable(f.id(), candidate.tag());

        WorkerImage after = images.findById(candidate.id()).orElseThrow();
        assertThat(after.status()).isEqualTo(WorkerImage.BUILDING);
        assertThat(after.taskId()).isEqualTo(t.id());
        Run rebuild = runs.findById(after.runId()).orElseThrow();
        assertThat(rebuild.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(rebuild.input().data()).contains(t.id().toString());
        assertThat(projectImages.forHead(t, head, Variant.PLAIN)).as("the reactor waits for it")
                .isEqualTo(HeadImage.PENDING);
    }

    @Test
    void droppingEvidenceDockerResolvesTheDockerVariantsItem() {
        Fixture f = project("RUN true");
        Run docker = building(f, Variant.DOCKER, "9");
        images.failed(images.findByRun(docker.id()).orElseThrow().id(), docker.id(), WorkerImage.DETERMINISTIC,
                "the docker variant does not build");
        projectImages.after(docker, new RunResult(docker.id(), RunStatus.FAILED, "image_failed", null, null, null,
                BigDecimal.ZERO));
        assertThat(unresolved(f)).hasSize(1);

        // evidence-docker is off (it never was set here): the next derivation says the item is over.
        projectImages.ensure(f.id());

        assertThat(unresolved(f)).isEmpty();
    }
}
