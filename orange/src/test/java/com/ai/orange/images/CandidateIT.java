package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.WORKER_IMAGES;
import static com.ai.orange.harness.container.ContainerTestSupport.docker;
import static com.ai.orange.run.RunTestSupport.git;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.evidence.Evidence;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.harness.RunSpec;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.json.Json;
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
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.TaskCancellation;
import com.ai.orange.run.WorkerRunner;
import com.ai.orange.run.WorkerRunnerHooks;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskService;
import com.ai.orange.task.TaskStatus;
import com.ai.orange.worktree.WorktreeService;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A task whose head changes the worker image's inputs (R5 spec §6.5), with the run loop on, in container mode, on
 * the host builder with the test layer: its candidate is built before its verify, its evidence runs on it, a
 * candidate that does not build is the head's gap, and the change is always reviewed. Real Docker, no model.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class CandidateIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("candidate-it-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("candidate-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("candidate-mirrors-");
    /** Only the candidate has it: the task's fragment writes it, and the project's evidence looks for it. */
    static final String MARKER = "/opt/candidate-marker";
    /** Builds, clones and containers: each step takes its time. */
    static final Duration CAP = Duration.ofSeconds(180);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RUN_ROOT, RunTestSupport.baseRepo(), RunTestSupport.tempDir("candidate-wt-"));
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.images.builder", () -> "host");
        r.add("orange.images.layer", () -> "worker-test/orange-layer.Dockerfile");
        r.add("orange.runs.loop-enabled", () -> "true");
        r.add("orange.runs.reactor-sweep", () -> "1s");
        r.add("orange.runs.scheduler-poll", () -> "1s");
    }

    @Autowired ProjectImages projectImages;
    @Autowired WorkerImageRepository images;
    @Autowired WorkerRunner runner;
    @Autowired RunRepository runs;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired SpaceService space;
    @Autowired TaskService taskService;
    @Autowired TaskRepository tasks;
    @Autowired TaskCancellation cancellation;
    @Autowired WorktreeService worktrees;
    @Autowired EvidenceRepository evidence;
    @Autowired AttentionRepository attention;
    @Autowired SchedulerPause pause;
    @Autowired DSLContext dsl;
    @Autowired com.ai.orange.project.ProjectEvents projectEvents;

    /** The specs the runner started, by run. */
    final Map<UUID, RunSpec> started = new ConcurrentHashMap<>();
    /** The task under test, cancelled afterwards so the loop leaves it. */
    Task current;

    @BeforeEach
    void watch() {
        pause.resume();
        WorkerRunnerHooks.onStart(runner, spec -> started.put(spec.runId(), spec));
    }

    @AfterEach
    void cleanUp() {
        if (current != null) cancellation.cancel(current.id());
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

    record Fixture(Project project, RepoKey key, Repo repo, WorkerImage base) {
        UUID id() {
            return project.id();
        }
    }

    /**
     * An active project on the test image with no fragment, a ready image, {@code review: never} and an evidence
     * command that passes only in the candidate.
     */
    Fixture project() throws Exception {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("candidates/p" + name);
        Project p = projects.insert("candidate-" + name, Project.ACTIVE, null);
        Repo repo = repos.insertIfAbsent(p.id(), key, "main");
        space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(ContainerTestSupport.image()),
                SpaceService.Author.USER);
        space.setConvention(p.id(), null, "evidence", Json.mapper().readTree("[\"test -f " + MARKER + "\"]"),
                SpaceService.Author.USER);
        space.setConvention(p.id(), null, "review", TextNode.valueOf("never"), SpaceService.Author.USER);
        projectImages.ensure(p.id());
        await("the project's image is built", () -> projectImages.imageFor(p.id(), Variant.PLAIN).isPresent());
        WorkerImage base = images.current(p.id(), Variant.PLAIN).orElseThrow();
        return new Fixture(p, key, repo, base);
    }

    /**
     * A task of the project whose branch carries {@code fragment} as its {@code .orange/worker.Dockerfile}: committed
     * while the loop is paused, before the agent's own commit lands on top of it.
     */
    Task task(Fixture f, String fragment) throws Exception {
        pause.pause("candidate-it: setting up the task's branch", null);
        Task t = taskService.createGraph(List.of(new TaskDef("t-" + UUID.randomUUID(), "Add a system package",
                "Make orange-fake.txt.", "implementer", null, null, new TaskPlacement(f.id(), f.repo().id()))),
                List.of()).getFirst();
        Path wt = worktrees.ensure(t.id());
        Files.createDirectories(wt.resolve(".orange"));
        Files.writeString(wt.resolve(ImageInputs.FRAGMENT), fragment + "\n");
        git(wt, "add", "-A");
        git(wt, "-c", "user.email=t@e", "-c", "user.name=T", "commit", "-q", "-m", "the image needs a package");
        current = t;
        pause.resume();
        return t;
    }

    Task fresh(Task t) {
        return tasks.findById(t.id()).orElseThrow();
    }

    /** The image builds queued for {@code taskId}'s candidates (their input names the task). */
    List<Run> candidateBuilds(UUID taskId) {
        return dsl.select(RUNS.ID).from(RUNS).where(RUNS.KIND.eq(RunKind.IMAGE_BUILD.dbValue())
                        .and(DSL.field("{0} ->> 'task_id'", String.class, RUNS.INPUT).eq(taskId.toString())))
                .fetch(RUNS.ID).stream().map(id -> runs.findById(id).orElseThrow()).toList();
    }

    int imageBuilds() {
        return dsl.fetchCount(RUNS, RUNS.KIND.eq(RunKind.IMAGE_BUILD.dbValue()));
    }

    Optional<WorkerImage> candidateOf(Fixture f, Task t) {
        return images.findAll().stream().filter(i -> i.projectId().equals(f.id()) && t.id().equals(i.taskId()))
                .findFirst();
    }

    List<Run> runsOf(Task t, RunKind kind) {
        return runs.findByTask(t.id()).stream().filter(r -> r.kind() == kind).toList();
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + CAP.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting until " + what);
            Thread.sleep(250);
        }
    }

    /** The task's verify passed on its candidate, its review ran, and it is integrated. */
    record Integrated(Fixture f, Task task, WorkerImage candidate) {}

    Integrated integratedWithACandidate() throws Exception {
        Fixture f = project();
        Task t = task(f, "RUN touch " + MARKER);
        await("the task is integrated", () -> fresh(t).status() == TaskStatus.INTEGRATED
                || fresh(t).status() == TaskStatus.NEEDS_HUMAN);
        assertThat(fresh(t).status()).as("the task is integrated").isEqualTo(TaskStatus.INTEGRATED);
        WorkerImage candidate = images.findAll().stream()
                .filter(i -> i.projectId().equals(f.id()) && !i.id().equals(f.base().id())).findFirst().orElseThrow();
        return new Integrated(f, t, candidate);
    }

    @Test
    void aCandidateBuildsAndItsEvidenceRunsOnIt() throws Exception {
        Integrated it = integratedWithACandidate();
        Task t = fresh(it.task());

        assertThat(it.candidate().status()).isEqualTo(WorkerImage.READY);
        assertThat(it.candidate().tag()).isNotEqualTo(it.f().base().tag());
        assertThat(candidateBuilds(t.id())).as("a detached build with the task in its input")
                .singleElement().satisfies(r -> {
                    assertThat(r.taskId()).isNull();
                    assertThat(r.status()).isEqualTo(RunStatus.SUCCEEDED);
                });
        // The marker is only in the candidate: the evidence ran on it.
        assertThat(evidence.findByTask(t.id())).filteredOn(e -> ("test -f " + MARKER).equals(e.command()))
                .isNotEmpty().allSatisfy(e -> assertThat(e.passed()).isTrue());
        List<Run> reviews = runsOf(t, RunKind.DIFF_REVIEW);
        assertThat(reviews).as("reviewed although the project's review is never").isNotEmpty();
        assertThat(projectImages.candidateFor(t.id(), t.headSha(), Variant.PLAIN)).map(WorkerImage::id)
                .contains(it.candidate().id());
        String prompt = Files.readString(RUN_ROOT.resolve(reviews.getFirst().id() + "/claude-config/fake-prompt.txt"));
        assertThat(prompt).contains("changes the worker image").contains(ImageInputs.FRAGMENT);
    }

    @Test
    void afterIntegrationNoRebuild() throws Exception {
        Integrated it = integratedWithACandidate();
        int builds = imageBuilds();

        projectImages.ensure(it.f().id());

        WorkerImage after = images.findById(it.candidate().id()).orElseThrow();
        assertThat(after.taskId()).as("the base's now").isNull();
        assertThat(after.status()).isEqualTo(WorkerImage.READY);
        assertThat(images.current(it.f().id(), Variant.PLAIN)).map(WorkerImage::id).contains(after.id());
        assertThat(imageBuilds()).as("nothing is built again").isEqualTo(builds);
    }

    @Test
    void aBrokenCandidateIsAGapRecordedByVerify() throws Exception {
        Fixture f = project();
        Task t = task(f, "RUN exit 3");

        await("the task is sent back for a fix", () -> !runsOf(t, RunKind.CI_FIX).isEmpty());

        assertThat(evidence.findByTask(t.id())).filteredOn(e -> "image".equals(e.kind())).singleElement()
                .satisfies(e -> {
                    assertThat(e.passed()).isFalse();
                    assertThat(e.command()).isEqualTo("worker image");
                    assertThat(e.exitCode()).isNull();
                    assertThat(e.outputTail()).startsWith("the worker image does not build: ").contains("exit code: 3");
                });
        assertThat(fresh(t).failures()).isEqualTo(1);
        assertThat(candidateOf(f, t)).map(WorkerImage::status).contains(WorkerImage.FAILED);
        assertThat(attention.findUnresolved(Set.of(AttentionItem.WORKER_IMAGE_FAILED)))
                .as("a candidate's failure is its task's gap, not the project's item")
                .noneMatch(i -> f.id().equals(i.projectId()));
    }

    @Test
    void implementUsesTheCurrentImageNotTheBranchs() throws Exception {
        Fixture f = project();
        Task t = task(f, "RUN exit 3");

        await("the fix starts", () -> runsOf(t, RunKind.CI_FIX).stream().anyMatch(r -> started.containsKey(r.id())));

        Run fix = runsOf(t, RunKind.CI_FIX).stream().filter(r -> started.containsKey(r.id())).findFirst().orElseThrow();
        assertThat(started.get(fix.id()).sandbox().image()).isEqualTo(f.base().tag());
        Run implement = runsOf(t, RunKind.IMPLEMENT).getFirst();
        assertThat(started.get(implement.id()).sandbox().image()).isEqualTo(f.base().tag());
    }

    @Test
    void anExhaustedTransientCandidateIsTriedAgainOnceThenIsTheTasksGap() throws Exception {
        Fixture f = project();
        Task t = task(f, "RUN echo \"Temporary failure resolving 'deb.debian.org'\" && exit 100");
        await("the candidate waits for another try", () -> candidateOf(f, t)
                .filter(i -> WorkerImage.RETRYING.equals(i.status())).isPresent());
        WorkerImage row = candidateOf(f, t).orElseThrow();
        exhaustTransientTries(row);

        await("it is tried again", () -> images.findById(row.id())
                .filter(i -> WorkerImage.RETRYING.equals(i.status()) && i.attempts() == 0).isPresent());

        WorkerImage again = images.findById(row.id()).orElseThrow();
        assertThat(again.nextAttemptAt()).isAfter(OffsetDateTime.now().plusMinutes(25));
        Thread.sleep(2_500); // a couple of sweeps: the task waits
        assertThat(fresh(t).status()).isEqualTo(TaskStatus.VERIFYING);
        assertThat(fresh(t).failures()).isZero();
        assertThat(runsOf(t, RunKind.VERIFY)).as("nothing is verified meanwhile").isEmpty();
        assertThat(evidence.findByTask(t.id())).noneMatch(e -> "image".equals(e.kind()));
        assertThat(projectImages.forHead(fresh(t), fresh(t).headSha(), Variant.PLAIN)).isEqualTo(HeadImage.PENDING);

        // Its second round runs out too: that is the head's gap, and it counts, so a person hears of it.
        exhaustTransientTries(row);
        await("the task is sent back for a fix", () -> !runsOf(t, RunKind.CI_FIX).isEmpty());
        assertThat(evidence.findByTask(t.id())).filteredOn(e -> "image".equals(e.kind())).singleElement()
                .satisfies(e -> {
                    assertThat(e.passed()).isFalse();
                    assertThat(e.outputTail()).startsWith("the worker image does not build: ")
                            .contains("transient failures twice in a row")
                            .contains("check the hosts and URLs in .orange/worker.Dockerfile");
                });
        assertThat(fresh(t).failures()).isEqualTo(1);
        assertThat(images.findById(row.id()).orElseThrow().status()).as("not tried a third time")
                .isEqualTo(WorkerImage.FAILED);
    }

    /** The row's transient tries ran out (four attempts), as the builder would leave it. */
    void exhaustTransientTries(WorkerImage row) {
        dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.STATUS, WorkerImage.FAILED)
                .set(WORKER_IMAGES.FAILURE_KIND, WorkerImage.TRANSIENT).set(WORKER_IMAGES.ATTEMPTS, 4)
                .setNull(WORKER_IMAGES.NEXT_ATTEMPT_AT).where(WORKER_IMAGES.ID.eq(row.id())).execute();
    }

    @Test
    void twoTasksWithTheSameInputsShareOneCandidate() throws Exception {
        Fixture f = project();
        // Verified work stays where it is: both tasks stay open.
        space.setConvention(f.id(), null, "remote-push", Json.mapper().readTree("false"), SpaceService.Author.USER);
        Task a = task(f, "RUN touch " + MARKER);
        Task b = task(f, "RUN touch " + MARKER);
        await("both are verified", () -> fresh(a).status() == TaskStatus.VERIFIED
                && fresh(b).status() == TaskStatus.VERIFIED);
        List<WorkerImage> candidates = images.findAll().stream()
                .filter(i -> i.projectId().equals(f.id()) && !i.id().equals(f.base().id())).toList();
        assertThat(candidates).as("one image for the same inputs").hasSize(1);
        WorkerImage shared = candidates.getFirst();
        assertThat(candidateBuilds(a.id()).size() + candidateBuilds(b.id()).size()).as("built once").isEqualTo(1);
        // Both verified on it: the marker is only in the candidate.
        for (Task t : List.of(a, b)) {
            assertThat(evidence.findByTask(t.id())).filteredOn(e -> ("test -f " + MARKER).equals(e.command()))
                    .isNotEmpty().allSatisfy(e -> assertThat(e.passed()).isTrue());
        }
        Task owner = shared.taskId().equals(a.id()) ? a : b;
        Task other = owner == a ? b : a;

        // The owner is cancelled: the image stays, the other task's now.
        cancellation.cancel(owner.id());
        WorkerImage kept = images.findById(shared.id()).orElseThrow();
        assertThat(kept.status()).isEqualTo(WorkerImage.READY);
        assertThat(kept.taskId()).isEqualTo(other.id());

        // The other goes too: nobody's head has those inputs, the image is removed.
        cancellation.cancel(other.id());
        assertThat(images.findById(shared.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);

        // A third task asks for them again: the removed row starts over as its candidate.
        Task c = task(f, "RUN touch " + MARKER);
        await("the third task is verified on the image again", () -> fresh(c).status() == TaskStatus.VERIFIED);
        WorkerImage revived = images.findById(shared.id()).orElseThrow();
        assertThat(revived.taskId()).isEqualTo(c.id());
        assertThat(revived.status()).isEqualTo(WorkerImage.READY);
    }

    @Test
    void aCancelledTasksCandidateIsRemoved() throws Exception {
        Fixture f = project();
        Task t = task(f, "RUN touch " + MARKER);
        await("the task's candidate is recorded", () -> candidateOf(f, t).isPresent());

        cancellation.cancel(t.id());

        assertThat(images.findById(candidateOf(f, t).orElseThrow().id()).orElseThrow().status())
                .isEqualTo(WorkerImage.REMOVED);
    }

    // ── R5 final review I1: an activated project's first trial ──

    @Test
    void anActivatedProjectsTrialRunsOnItsImageNeverOnTheDefault() throws Exception {
        String name = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("candidates/a" + name);
        GITHUB.commit(key, "main", "Makefile", "test:\n\ttrue\n");
        // Proposed while its worker-image is set: nothing of it runs yet.
        Project p = projects.insert("activated-" + name, Project.PROPOSED, null);
        repos.insertIfAbsent(p.id(), key, "main");
        space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(ContainerTestSupport.image()),
                SpaceService.Author.USER);
        Thread.sleep(500);
        projects.update(p.id(), p.name(), Project.ACTIVE, null);

        projectEvents.activated(p.id());

        org.jooq.Field<String> tag = DSL.field("image_tag", String.class);
        org.jooq.Table<?> trials = DSL.table("evidence_trials");
        org.jooq.Condition ofProject = DSL.field("project_id", UUID.class).eq(p.id());
        await("a trial is queued", () -> dsl.fetchCount(trials, ofProject) > 0);
        assertThat(dsl.select(tag).from(trials).where(ofProject).fetch(tag))
                .as("its trials run on its image, never the default one").doesNotContainNull()
                .allSatisfy(t -> assertThat(t).isEqualTo(images.current(p.id(), Variant.PLAIN).orElseThrow().tag()));
        projects.update(p.id(), p.name(), Project.ARCHIVED, null);
    }

    @Test
    void afterARestartAProjectNotYetDerivedWaits() {
        // Nothing is pending in memory after a restart: an active project with no image rows that orange has not
        // derived since it started holds its runs (here: one whose base cannot be read, it has no repo).
        Project p = projects.insert("underived-" + UUID.randomUUID().toString().substring(0, 8), Project.ACTIVE, null);
        Project paused = projects.insert("paused-" + UUID.randomUUID().toString().substring(0, 8), Project.PAUSED, null);
        try {
            assertThat(projectImages.held(p.id(), Variant.PLAIN)).isTrue();
            // R5 final re-review N3: only an active project waits; nothing derives a paused one.
            assertThat(projectImages.held(paused.id(), Variant.PLAIN)).as("not active: not held").isFalse();

            // Its first derivation cannot read the base: the hold ends, its runs go on and say repo_unavailable.
            projectImages.ensure(p.id());
            assertThat(projectImages.held(p.id(), Variant.PLAIN)).as("the base could not be read").isFalse();
        } finally {
            projects.update(p.id(), p.name(), Project.ARCHIVED, null);
            projects.update(paused.id(), paused.name(), Project.ARCHIVED, null);
        }
    }
}
