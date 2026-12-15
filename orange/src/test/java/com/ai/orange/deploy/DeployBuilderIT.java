package com.ai.orange.deploy;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.SETTINGS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunFootprints;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.worktree.Git;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipFile;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code deploy_build} run (R7 spec §5.4) in container mode: a clone of the head, one container of the
 * project's image that runs {@code ./gradlew --no-daemon bootJar -x test} in {@code orange/}, a networkless export
 * container that copies the boot jar out, and orange's check of that one file. The repo's {@code orange/gradlew} is
 * a fake ({@code worker-test/fake-gradlew}) that writes a tiny boot jar recording its arguments and its memory
 * limit; the test image runs it. A directory of bare repositories stands in for GitHub.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DeployBuilderIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("deploy-build-runs-");
    static final Path RELEASES = RunTestSupport.tempDir("deploy-build-releases-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("deploy-build-gh-"));
    static final long GIB = 1024L * 1024 * 1024;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", () -> RunTestSupport.tempDir("deploy-build-mirrors-").toString());
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.deploy.releases-dir", RELEASES::toString);
        r.add("orange.deploy.deployed-file",
                () -> RunTestSupport.tempDir("deploy-build-file-").resolve("DEPLOYED").toString());
    }

    @Autowired DeployBuilder builder;
    @Autowired DeployRepository deploys;
    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired AttentionRepository items;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired RunFootprints footprints;
    @Autowired DSLContext dsl;

    @Autowired DeployService service;
    @Autowired TaskService taskService;
    @Autowired EvidenceRepository evidence;

    final List<Project> made = new ArrayList<>();
    final List<UUID> taskIds = new ArrayList<>();

    @AfterEach
    void clean() {
        for (Project p : made) {
            List<UUID> ids = dsl.select(DEPLOYS.ID).from(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(p.id())).fetch(DEPLOYS.ID);
            List<UUID> runIds = ids.stream().flatMap(id -> runs.findDetached(RunKind.DEPLOY_BUILD,
                    DeployBuilder.INPUT_KEY, id).stream()).map(Run::id).toList();
            dsl.deleteFrom(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(RUNS).where(RUNS.ID.in(runIds)).execute();
            dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.PROJECT_ID.eq(p.id())).execute();
            projects.update(p.id(), null, Project.ARCHIVED, null);
        }
        dsl.deleteFrom(TASKS).where(TASKS.ID.in(taskIds)).execute();
        dsl.deleteFrom(SETTINGS).where(SETTINGS.KEY.eq(DeployHold.KEY)).execute();
    }

    record Self(Project project, RepoKey key) {}

    /** A self-deploy project whose repo has orange's layout: the fake gradlew at {@code orange/gradlew}. */
    Self self() throws Exception {
        String name = "deploy-build-" + UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("me/" + name);
        commitGradlew(key);
        Project p = projects.create(name, null);
        made.add(p);
        projects.addGithubRepo(p.id(), key);
        space.setConvention(p.id(), null, "self-deploy", Json.mapper().valueToTree("auto"), SpaceService.Author.USER);
        // risk-paths in force: without them auto asks for every deploy.
        space.setConvention(p.id(), null, "risk-paths", Json.mapper().readTree("[\"guarded/**\"]"),
                SpaceService.Author.USER);
        return new Self(p, key);
    }

    /** Commits the fake as {@code orange/gradlew}, executable, on main. */
    void commitGradlew(RepoKey key) throws Exception {
        Path work = RunTestSupport.tempDir("deploy-build-commit-");
        try {
            Git.run(work, Git.QUICK, "clone", "-q", GITHUB.bare(key).toString(), "w");
            Path w = work.resolve("w");
            Git.run(w, Git.QUICK, "config", "user.email", "gh@e");
            Git.run(w, Git.QUICK, "config", "user.name", "GH");
            Path gradlew = w.resolve("orange/gradlew");
            Files.createDirectories(gradlew.getParent());
            try (InputStream in = DeployBuilderIT.class.getResourceAsStream("/worker-test/fake-gradlew")) {
                Files.copy(in, gradlew);
            }
            Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
            Git.run(w, Git.QUICK, "add", "-A");
            Git.run(w, Git.QUICK, "commit", "-q", "-m", "orange's gradlew");
            Git.run(w, Git.QUICK, "push", "-q", "origin", "main");
        } finally {
            FakeGithub.delete(work);
        }
    }

    /** A deploy of {@code head} that is {@code building}, as the evidence step leaves it. */
    Deploy building(Self s, String head) {
        UUID id = dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, s.project().id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, Deploy.BUILDING).set(DEPLOYS.REASON, "auto").set(DEPLOYS.APPROVED_BY, Deploy.BY_RULE)
                .returning(DEPLOYS.ID).fetchOne(DEPLOYS.ID);
        return deploys.findById(id).orElseThrow();
    }

    Deploy fresh(Deploy d) {
        return deploys.findById(d.id()).orElseThrow();
    }

    List<Run> buildsOf(Deploy d) {
        return runs.findDetached(RunKind.DEPLOY_BUILD, DeployBuilder.INPUT_KEY, d.id());
    }

    /** Claims the queued run, as the scheduler would, and executes it here. */
    RunResult execute(Run queued) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(queued.id()).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).as("the build is queued").isEqualTo(1);
        return builder.execute(runs.findById(queued.id()).orElseThrow());
    }

    List<AttentionItem> failedItems(Self s) {
        return items.findUnresolved(List.of(AttentionItem.DEPLOY_FAILED)).stream()
                .filter(i -> s.project().id().equals(i.projectId())).toList();
    }

    static String entry(Path jar, String name) throws Exception {
        try (ZipFile z = new ZipFile(jar.toFile())) {
            return new String(z.getInputStream(z.getEntry(name)).readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    @Test
    void buildsTheJarInAContainerAndKeepsItChecked() throws Exception {
        Self s = self();
        String head = GITHUB.head(s.key(), "main");
        Deploy d = building(s, head);

        assertThat(builder.start(d)).as("it stays building while its run works").isEmpty();
        List<Run> queued = buildsOf(d);
        assertThat(queued).hasSize(1);
        Run run = queued.getFirst();
        RunResult result = execute(run);

        assertThat(result.status()).as(String.valueOf(result.resultText())).isEqualTo(RunStatus.SUCCEEDED);
        Deploy built = fresh(d);
        assertThat(built.status()).as("built, then drained by the step after it (R7 §5.5); " + built.note())
                .isIn(Deploy.DRAINING, Deploy.READY);
        Path jar = RELEASES.resolve(head + "-" + run.id().toString().substring(0, 8) + ".jar");
        assertThat(built.jarPath()).isEqualTo(jar.toString());
        assertThat(jar).isRegularFile();
        assertThat(built.jarSha256()).isEqualTo(JarCheck.sha256(jar)).hasSize(64);
        assertThat(built.runId()).isEqualTo(run.id());
        assertThat(JarCheck.check(jar)).as("the boot jar, not the plain one").isEmpty();
        assertThat(entry(jar, "BOOT-INF/classes/args.txt")).isEqualTo("--no-daemon bootJar -x test");
        assertThat(entry(jar, "BOOT-INF/classes/memory.txt")).as("the build container's --memory")
                .isEqualTo(String.valueOf(2 * GIB));
        assertThat(failedItems(s)).isEmpty();
        assertThat(runs.findById(run.id()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(ContainerTestSupport.containersOf(run.id())).as("no container of the run is left").isEmpty();
        assertThat(RUN_ROOT.resolve(run.id().toString()).resolve("workspace")).as("the clone is discarded")
                .doesNotExist();
    }

    @Test
    void theBuildTakesItsShareOfTheMemoryBudget() {
        assertThat(footprints.of(RunKind.DEPLOY_BUILD, false).memoryBytes()).isEqualTo(2 * GIB);
    }

    @Test
    void aFailingBuildStopsTheDeployWithOneItem() throws Exception {
        Self s = self();
        String head = GITHUB.commit(s.key(), "main", "orange/fail-build", "error: \u001b[31mcannot find symbol\u001b[0m\n");
        Deploy d = building(s, head);

        builder.start(d);
        Run run = buildsOf(d).getFirst();
        RunResult result = execute(run);

        assertThat(result.status()).isEqualTo(RunStatus.FAILED);
        Deploy failed = fresh(d);
        assertThat(failed.status()).isEqualTo(Deploy.BUILD_FAILED);
        assertThat(failed.jarPath()).isNull();
        assertThat(keptFor(head)).isEmpty();
        List<AttentionItem> its = failedItems(s);
        assertThat(its).hasSize(1);
        assertThat(its.getFirst().urgency()).isEqualTo(AttentionItem.NORMAL);
        assertThat(its.getFirst().dedupeKey()).isEqualTo(AttentionItem.DEPLOY_FAILED + ":" + d.id());
        assertThat(its.getFirst().body()).contains("cannot find symbol").contains("BUILD FAILED")
                .doesNotContain("\u001b");
        assertThat(ContainerTestSupport.containersOf(run.id())).isEmpty();
        assertThat(buildsOf(d)).as("a failed build is not tried again").hasSize(1);
    }

    @Test
    void aBuildThatOnlyStoppedIsQueuedAgainUpToTheCap() throws Exception {
        Self s = self();
        Deploy d = building(s, GITHUB.head(s.key(), "main"));
        builder.start(d);

        for (int i = 1; i < DeployEvidence.MAX_VERIFIES; i++) {
            Run newest = buildsOf(d).getFirst();
            stop(newest, i == 1 ? "workspace_unavailable" : "coordinator_restart");
            assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
            assertThat(buildsOf(d)).hasSize(i + 1);
        }
        stop(buildsOf(d).getFirst(), "lease_expired");

        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILD_FAILED);
        assertThat(fresh(d).note()).contains("stopped " + DeployEvidence.MAX_VERIFIES + " times");
        assertThat(failedItems(s)).hasSize(1);
    }

    @Test
    void theSweepDecidesABuildThatEndedWithoutItsStep() throws Exception {
        Self s = self();
        Deploy d = building(s, GITHUB.head(s.key(), "main"));

        builder.sweep();
        assertThat(buildsOf(d)).as("a building deploy without a build gets one").hasSize(1);

        Run run = buildsOf(d).getFirst();
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, "lease_expired")
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(run.id())).execute();
        builder.sweep();

        assertThat(buildsOf(d)).as("the reaped build is queued again").hasSize(2);
        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
    }

    /** The files the releases directory holds for {@code head}. */
    static List<Path> keptFor(String head) throws Exception {
        try (var list = Files.list(RELEASES)) {
            return list.filter(p -> p.getFileName().toString().startsWith(head)).toList();
        }
    }

    @Test
    void aSecondStartQueuesNoSecondBuild() throws Exception {
        Self s = self();
        Deploy d = building(s, GITHUB.head(s.key(), "main"));

        assertThat(builder.start(d)).isEmpty();
        assertThat(builder.start(fresh(d))).isEmpty();
        builder.sweep();

        assertThat(buildsOf(d)).as("one build, however often it is taken on").hasSize(1);
        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"hostile-link", "hostile-fifo", "hostile-plain-link"})
    void aHostileBuildKeepsNothing(String marker) throws Exception {
        Self s = self();
        String head = GITHUB.commit(s.key(), "main", "orange/" + marker, "yes\n");
        Deploy d = building(s, head);

        builder.start(d);
        Run run = buildsOf(d).getFirst();
        RunResult result = execute(run);

        assertThat(result.status()).isEqualTo(RunStatus.FAILED);
        Deploy failed = fresh(d);
        assertThat(failed.status()).as(failed.note()).isEqualTo(Deploy.BUILD_FAILED);
        assertThat(failed.note()).contains("link or a file that is not a plain file");
        assertThat(failed.jarPath()).isNull();
        assertThat(keptFor(head)).as("nothing kept in the releases directory").isEmpty();
        assertThat(failedItems(s)).hasSize(1);
    }

    @Test
    void theBuildContainerGetsNoSharedVolumes() {
        RunnerProperties.Container d = RunnerProperties.Container.defaults();
        RunnerProperties.Container withCache = new RunnerProperties.Container(d.docker(), d.image(), d.claudeCommand(),
                d.network(), d.user(), d.home(), d.pidsLimit(), List.of("/var/cache/gradle:/home/agent/.gradle"));
        Path clone = RUN_ROOT.resolve("x").resolve("workspace");

        List<String> args = DockerCommand.run(builder.buildSpec(UUID.randomUUID(), clone, null), withCache, "1000:1000");

        assertThat(args).doesNotContain("--volume", "/var/cache/gradle:/home/agent/.gradle");
        assertThat(args).containsSequence("--memory", "2g");
        // Another online container does get them.
        ContainerSpec other = new ContainerSpec("c", null, clone, List.of(), null, null, true, List.of("true"), null,
                new ContainerSpec.Limits("1g", "1"), null, false);
        assertThat(DockerCommand.run(other, withCache, "1000:1000")).containsSequence("--volume",
                "/var/cache/gradle:/home/agent/.gradle");
    }

    @Test
    void aHeadWithEvidenceHasItsBuildQueuedInTheSameAdvance() throws Exception {
        Self s = self();
        space.setConvention(s.project().id(), null, "evidence", Json.mapper().valueToTree(List.of("true")),
                SpaceService.Author.USER);
        String deployed = GITHUB.head(s.key(), "main");
        dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, s.project().id()).set(DEPLOYS.HEAD_SHA, deployed)
                .set(DEPLOYS.STATUS, Deploy.LAPTOP).execute();
        String head = GITHUB.commit(s.key(), "main", "README.md", "# changed\n");
        verifiedByTask(s, head);

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.BUILDING);
        assertThat(buildsOf(d)).as("queued by the same advance that approved it").hasSize(1);
    }

    /** A task of the project whose verify run passed {@code true} on {@code head}. */
    void verifiedByTask(Self s, String head) {
        Task t = taskService.createGraph(List.of(new TaskDef("deploy-build-" + UUID.randomUUID(), "Change it",
                "change it", "implementer", null, null)), List.of()).getFirst();
        taskIds.add(t.id());
        dsl.update(TASKS).set(TASKS.PROJECT_ID, s.project().id()).where(TASKS.ID.eq(t.id())).execute();
        UUID runId = dsl.insertInto(RUNS).set(RUNS.TASK_ID, t.id()).set(RUNS.KIND, RunKind.VERIFY.dbValue())
                .set(RUNS.ROLE, "orange").set(RUNS.STATUS, RunStatus.SUCCEEDED.dbValue())
                .returning(RUNS.ID).fetchOne(RUNS.ID);
        evidence.record(t.id(), runId, head, "tests", "true", 0, "out", true);
    }

    @Test
    void pruningKeepsTheNewestAndWhatADeployInFlightNames() throws Exception {
        try (var list = Files.list(RELEASES)) {
            for (Path p : list.toList()) Files.delete(p);
        }
        long now = System.currentTimeMillis();
        Path named = RELEASES.resolve("named-oldest.jar");
        Files.writeString(named, "x");
        Files.setLastModifiedTime(named, FileTime.fromMillis(now - 100_000));
        List<Path> others = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Path p = RELEASES.resolve("jar-" + i + ".jar");
            Files.writeString(p, "x");
            Files.setLastModifiedTime(p, FileTime.fromMillis(now - 50_000 + i * 1000L));
            others.add(p);
        }
        Path notAJar = RELEASES.resolve("notes.txt");
        Files.writeString(notAJar, "x");
        Files.setLastModifiedTime(notAJar, FileTime.fromMillis(now - 200_000));
        Self s = self();
        dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, s.project().id()).set(DEPLOYS.HEAD_SHA, "a".repeat(40))
                .set(DEPLOYS.STATUS, Deploy.READY).set(DEPLOYS.JAR_PATH, named.toString()).execute();

        builder.prune();

        assertThat(named).as("a ready deploy's jar stays").exists();
        assertThat(others.getFirst()).as("the oldest of the rest goes").doesNotExist();
        assertThat(others.subList(1, 6)).allSatisfy(p -> assertThat(p).exists());
        assertThat(notAJar).exists();
    }

    /** The run ended as {@code reason} without its executor, the way the reaper ends it. */
    void stop(Run run, String reason) {
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, reason)
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(run.id())).execute();
        builder.after(runs.findById(run.id()).orElseThrow(),
                new RunResult(run.id(), RunStatus.FAILED, reason, null, null, null, BigDecimal.ZERO));
    }
}
