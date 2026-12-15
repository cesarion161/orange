package com.ai.orange.deploy;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.DEPLOYS;
import static com.ai.orange.db.jooq.Tables.EVIDENCE;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.db.jooq.Tables.TASKS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.evidence.Evidence;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceService;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.run.EvidenceRunner;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunScheduler;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskDef;
import com.ai.orange.task.TaskService;
import com.ai.orange.worktree.Git;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Evidence on the exact head (R7 spec §5.1, builder's call R7-1): a head with passing evidence of a task, a
 * session or a deploy goes straight to the build; a head nobody verified gets a verify of its own, owned by the
 * deploy; failing evidence stops it with one {@code deploy_failed} item. Process mode: the commands run on the
 * host, on a clone of the head. A directory of bare repositories stands in for GitHub.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, DeployEvidenceIT.Steps.class})
class DeployEvidenceIT {

    /**
     * Holds a deploy in {@code building}: it comes ahead of the real build step ({@link DeployBuilder}, which
     * refuses in process mode and which {@link DeployBuilderIT} covers), so these tests see where the evidence left
     * the deploy.
     */
    @TestConfiguration
    static class Steps {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        DeployStep holdBuilding() {
            return new DeployStep() {
                @Override
                public String from() {
                    return Deploy.BUILDING;
                }

                @Override
                public Optional<String> start(Deploy deploy) {
                    return Optional.empty();
                }
            };
        }
    }

    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("deploy-ev-gh-"));

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RunTestSupport.tempDir("deploy-ev-runs-"), RunTestSupport.baseRepo(),
                RunTestSupport.tempDir("deploy-ev-wt-"));
        r.add("orange.repos.root", () -> RunTestSupport.tempDir("deploy-ev-mirrors-").toString());
        r.add("orange.repos.github-url", GITHUB::url);
        r.add("orange.deploy.deployed-file",
                () -> RunTestSupport.tempDir("deploy-ev-file-").resolve("DEPLOYED").toString());
    }

    @Autowired DeployService service;
    @Autowired DeployEvidence deployEvidence;
    @Autowired DeployRepository deploys;
    @Autowired ProjectService projects;
    @Autowired SpaceService space;
    @Autowired AttentionRepository items;
    @Autowired EvidenceRepository evidence;
    @Autowired EvidenceRunner evidenceRunner;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired TaskService taskService;
    @Autowired DSLContext dsl;
    @Autowired AttentionService attention;
    @Autowired RunScheduler scheduler;
    @Autowired SchedulerPause pause;

    final List<Project> made = new ArrayList<>();
    final List<UUID> taskIds = new ArrayList<>();

    @AfterEach
    void clean() {
        for (Project p : made) {
            List<UUID> ids = dsl.select(DEPLOYS.ID).from(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(p.id())).fetch(DEPLOYS.ID);
            List<UUID> runIds = ids.stream().flatMap(id -> runs.findDetached(RunKind.VERIFY, DeployEvidence.INPUT_KEY, id)
                    .stream()).map(Run::id).toList();
            dsl.deleteFrom(DEPLOYS).where(DEPLOYS.PROJECT_ID.eq(p.id())).execute();
            dsl.deleteFrom(RUNS).where(RUNS.ID.in(runIds)).execute();
            dsl.deleteFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.PROJECT_ID.eq(p.id())).execute();
            projects.update(p.id(), null, Project.ARCHIVED, null);
        }
        dsl.deleteFrom(TASKS).where(TASKS.ID.in(taskIds)).execute();
    }

    record Self(Project project, RepoKey key, String deployed) {}

    /** A self-deploy project ({@code auto}) whose first head is deployed, with {@code commands} as its evidence. */
    Self self(String... commands) throws Exception {
        String name = "deploy-ev-" + UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("me/" + name);
        Project p = projects.create(name, null);
        made.add(p);
        projects.addGithubRepo(p.id(), key);
        space.setConvention(p.id(), null, "self-deploy", Json.mapper().valueToTree("auto"), SpaceService.Author.USER);
        // risk-paths in force: without them auto asks for every deploy.
        space.setConvention(p.id(), null, "risk-paths", Json.mapper().readTree("[\"guarded/**\"]"),
                SpaceService.Author.USER);
        if (commands.length > 0) {
            space.setConvention(p.id(), null, "evidence", Json.mapper().valueToTree(List.of(commands)),
                    SpaceService.Author.USER);
        }
        String head = GITHUB.head(key, "main");
        dsl.insertInto(DEPLOYS).set(DEPLOYS.PROJECT_ID, p.id()).set(DEPLOYS.HEAD_SHA, head)
                .set(DEPLOYS.STATUS, Deploy.LAPTOP).execute();
        return new Self(p, key, head);
    }

    /** A task of the project whose verify run passed {@code commands} on {@code head}, as the runner records it. */
    UUID verifiedByTask(Self s, String head, boolean passed, String... commands) {
        Task t = taskService.createGraph(List.of(new TaskDef("deploy-ev-" + UUID.randomUUID(), "Change it",
                "change it", "implementer", null, null)), List.of()).getFirst();
        taskIds.add(t.id());
        dsl.update(TASKS).set(TASKS.PROJECT_ID, s.project().id()).where(TASKS.ID.eq(t.id())).execute();
        UUID runId = dsl.insertInto(RUNS).set(RUNS.TASK_ID, t.id()).set(RUNS.KIND, RunKind.VERIFY.dbValue())
                .set(RUNS.ROLE, "orange").set(RUNS.STATUS, RunStatus.SUCCEEDED.dbValue())
                .returning(RUNS.ID).fetchOne(RUNS.ID);
        for (int i = 0; i < commands.length; i++) {
            boolean ok = passed || i < commands.length - 1;
            evidence.record(t.id(), runId, head, "tests", commands[i], ok ? 0 : 1, "out", ok);
        }
        return runId;
    }

    /** A merge commit of a side branch into main on GitHub, which no task or session verified. */
    String merge(RepoKey key) {
        GITHUB.commit(key, "side", "side.txt", "side\n");
        GITHUB.commit(key, "main", "main.txt", "main\n");
        Path work = RunTestSupport.tempDir("deploy-ev-merge-");
        Git.run(work, Git.QUICK, "clone", "-q", GITHUB.bare(key).toString(), "w");
        Path w = work.resolve("w");
        Git.run(w, Git.QUICK, "config", "user.email", "gh@e");
        Git.run(w, Git.QUICK, "config", "user.name", "GH");
        Git.run(w, Git.QUICK, "merge", "-q", "--no-ff", "-m", "Merge side", "origin/side");
        Git.run(w, Git.QUICK, "push", "-q", "origin", "main");
        String head = Git.head(w);
        FakeGithub.delete(work);
        return head;
    }

    Deploy fresh(Deploy d) {
        return deploys.findById(d.id()).orElseThrow();
    }

    List<Run> verifiesOf(Deploy d) {
        return runs.findDetached(RunKind.VERIFY, DeployEvidence.INPUT_KEY, d.id());
    }

    /** Claims the queued run, as the scheduler would, and executes it here. */
    RunResult execute(Run queued) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(queued.id()).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).as("the deploy's verify is queued").isEqualTo(1);
        return evidenceRunner.execute(runs.findById(queued.id()).orElseThrow());
    }

    List<AttentionItem> failedItems(Self s) {
        return items.findUnresolved(List.of(AttentionItem.DEPLOY_FAILED)).stream()
                .filter(i -> s.project().id().equals(i.projectId())).toList();
    }

    @Test
    void verifiedHeadSkipsVerify() throws Exception {
        Self s = self("true");
        String head = GITHUB.commit(s.key(), "main", "README.md", "# changed\n");
        verifiedByTask(s, head, true, "true");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.BUILDING);
        assertThat(verifiesOf(d)).as("nothing to verify").isEmpty();
        assertThat(failedItems(s)).isEmpty();
    }

    @Test
    void passedOnNeedsOneRunWithEveryCommandPassing() throws Exception {
        Self s = self("true", "echo two");
        String head = GITHUB.commit(s.key(), "main", "README.md", "# changed\n");
        UUID project = s.project().id();

        assertThat(evidence.passedOn(project, head, List.of())).isFalse();
        verifiedByTask(s, head, false, "true", "echo two");
        assertThat(evidence.passedOn(project, head, List.of())).as("one of its commands failed").isFalse();
        verifiedByTask(s, head, true, "true");
        assertThat(evidence.passedOn(project, head, List.of())).as("a passing run").isTrue();
        assertThat(evidence.passedOn(project, head, List.of("true", "echo two")))
                .as("the passing run ran only one of the commands in force").isFalse();
        verifiedByTask(s, head, true, "true", "echo two");
        assertThat(evidence.passedOn(project, head, List.of("true", "echo two"))).isTrue();
        assertThat(evidence.passedOn(project, s.deployed(), List.of())).as("another head").isFalse();
        Self other = self("true");
        assertThat(evidence.passedOn(other.project().id(), head, List.of())).as("another project").isFalse();
    }

    @Test
    void unverifiedMergeIsVerified() throws Exception {
        Self s = self("test -f side.txt && test -f main.txt", "echo all-good");
        String head = merge(s.key());

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.headSha()).isEqualTo(head);
        assertThat(d.status()).isEqualTo(Deploy.VERIFYING);
        Run run = verifiesOf(d).getFirst();
        assertThat(verifiesOf(d)).hasSize(1);
        assertThat(run.taskId()).isNull();
        assertThat(run.attendedSessionId()).isNull();
        assertThat(service.advance(d.id()).orElseThrow().status()).as("a deploy in verify waits for it")
                .isEqualTo(Deploy.VERIFYING);
        assertThat(verifiesOf(d)).as("queued once").hasSize(1);

        RunResult result = execute(run);

        assertThat(result.status()).as(String.valueOf(result.reason())).isEqualTo(RunStatus.SUCCEEDED);
        List<Evidence> rows = evidence.findByDeploy(d.id());
        assertThat(rows).hasSize(2).allSatisfy(e -> {
            assertThat(e.deployId()).isEqualTo(d.id());
            assertThat(e.taskId()).isNull();
            assertThat(e.headSha()).isEqualTo(head);
            assertThat(e.runId()).isEqualTo(run.id());
            assertThat(e.passed()).isTrue();
        });
        assertThat(rows).extracting(Evidence::command)
                .containsExactlyInAnyOrder("test -f side.txt && test -f main.txt", "echo all-good");
        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
        assertThat(evidence.passedOn(s.project().id(), head, List.of())).as("the deploy's own evidence counts").isTrue();
        assertThat(failedItems(s)).isEmpty();
    }

    @Test
    void failingEvidenceStops() throws Exception {
        Self s = self("echo before", "printf 'boom\\033[31m\\n'; exit 3", "echo never");
        String head = merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();
        assertThat(d.status()).isEqualTo(Deploy.VERIFYING);

        execute(verifiesOf(d).getFirst());

        Deploy after = fresh(d);
        assertThat(after.status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(after.jarPath()).isNull();
        assertThat(after.note()).contains("printf");
        AttentionItem item = failedItems(s).getFirst();
        assertThat(failedItems(s)).hasSize(1);
        assertThat(item.urgency()).isEqualTo(AttentionItem.NORMAL);
        assertThat(item.dedupeKey()).isEqualTo(AttentionItem.DEPLOY_FAILED + ":" + d.id());
        assertThat(item.title()).contains(head.substring(0, 12));
        assertThat(item.body()).contains("printf 'boom").contains("exit 3").contains("boom")
                .doesNotContain("\u001b");
        assertThat(dsl.fetchCount(EVIDENCE, EVIDENCE.DEPLOY_ID.eq(d.id()))).as("the first failure ends it")
                .isEqualTo(2);
        assertThat(evidence.passedOn(s.project().id(), head, List.of())).isFalse();
        // The deploy is done with: the next head may go.
        String next = GITHUB.commit(s.key(), "main", "fix.txt", "fixed\n");
        assertThat(service.check(s.project().id()).orElseThrow().headSha()).isEqualTo(next);
    }

    @Test
    void noEvidenceCommandsNeverDeploys() throws Exception {
        Self s = self();
        GITHUB.commit(s.key(), "main", "README.md", "# changed\n");

        Deploy d = service.check(s.project().id()).orElseThrow();

        assertThat(d.status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(d.note()).contains("no evidence commands");
        assertThat(verifiesOf(d)).isEmpty();
        AttentionItem item = failedItems(s).getFirst();
        assertThat(failedItems(s)).hasSize(1);
        assertThat(item.body()).contains("no evidence commands");
        assertThat(item.dedupeKey()).startsWith(DeployEvidence.noEvidenceKey(s.project().id()));

        // The next head fails the same way, under the one open item of the project.
        GITHUB.commit(s.key(), "main", "two.txt", "2\n");
        assertThat(service.check(s.project().id()).orElseThrow().status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(failedItems(s)).singleElement().extracting(AttentionItem::id).isEqualTo(item.id());

        // Once the user has resolved it, the next such deploy files anew.
        attention.resolve(item.id(), "seen", "user");
        GITHUB.commit(s.key(), "main", "three.txt", "3\n");
        assertThat(service.check(s.project().id()).orElseThrow().status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(failedItems(s)).singleElement().extracting(AttentionItem::id).isNotEqualTo(item.id());
    }

    /** Fails the run as the reaper does: no post-run step. */
    void reap(Run run, String reason) {
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, reason)
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(run.id())).execute();
    }

    @Test
    void aVerifyThatKeepsStoppingFailsTheDeploy() throws Exception {
        Self s = self("true");
        merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();

        for (int i = 1; i < DeployEvidence.MAX_VERIFIES; i++) {
            reap(verifiesOf(d).getFirst(), "lease_expired");
            deployEvidence.sweep();
            assertThat(fresh(d).status()).isEqualTo(Deploy.VERIFYING);
            assertThat(verifiesOf(d)).hasSize(i + 1);
        }
        reap(verifiesOf(d).getFirst(), "lease_expired");
        deployEvidence.sweep();

        assertThat(fresh(d).status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(verifiesOf(d)).hasSize(DeployEvidence.MAX_VERIFIES);
        assertThat(failedItems(s)).singleElement().satisfies(i -> assertThat(i.body())
                .contains("stopped " + DeployEvidence.MAX_VERIFIES + " times").contains("lease_expired"));
        // It no longer holds the next head.
        String next = GITHUB.commit(s.key(), "main", "next.txt", "n\n");
        assertThat(service.check(s.project().id()).orElseThrow()).satisfies(n -> {
            assertThat(n.headSha()).isEqualTo(next);
            assertThat(n.status()).isEqualTo(Deploy.VERIFYING);
        });
    }

    @Test
    void anUnavailableRepoIsTriedAgain() throws Exception {
        Self s = self("true");
        merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();
        reap(verifiesOf(d).getFirst(), "repo_unavailable");

        deployEvidence.sweep();

        assertThat(fresh(d).status()).isEqualTo(Deploy.VERIFYING);
        assertThat(verifiesOf(d)).hasSize(2);
        assertThat(failedItems(s)).isEmpty();
    }

    @Test
    void theSchedulerRunsTheDeploysVerify() throws Exception {
        Self s = self("test -f side.txt");
        merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();
        assertThat(d.status()).isEqualTo(Deploy.VERIFYING);
        pause.resume();

        scheduler.fillSlots();

        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(60).toNanos();
        while (!Deploy.BUILDING.equals(fresh(d).status()) && System.nanoTime() < deadline) Thread.sleep(100);
        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
        Run run = runs.findById(verifiesOf(d).getFirst().id()).orElseThrow();
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.taskId()).isNull();
        assertThat(run.attendedSessionId()).isNull();
        assertThat(evidence.findByDeploy(d.id())).singleElement().satisfies(e -> assertThat(e.passed()).isTrue());
    }

    @Test
    void aVerifyThatOnlyStoppedIsQueuedAgain() throws Exception {
        Self s = self("true");
        merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();
        Run first = verifiesOf(d).getFirst();
        // A restart failed it without its post-run step, as the reaper does.
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, "coordinator_restart")
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(first.id())).execute();

        deployEvidence.sweep();

        assertThat(fresh(d).status()).isEqualTo(Deploy.VERIFYING);
        List<Run> all = verifiesOf(d);
        assertThat(all).hasSize(2);
        execute(all.getFirst());
        assertThat(fresh(d).status()).isEqualTo(Deploy.BUILDING);
    }

    @Test
    void aVerifyThatFailedWithoutItsStepFailsTheDeploy() throws Exception {
        Self s = self("true");
        merge(s.key());
        Deploy d = service.check(s.project().id()).orElseThrow();
        Run first = verifiesOf(d).getFirst();
        dsl.update(RUNS).set(RUNS.STATUS, RunStatus.FAILED.dbValue()).set(RUNS.ERROR, "workspace_failed")
                .set(RUNS.FINISHED_AT, OffsetDateTime.now()).where(RUNS.ID.eq(first.id())).execute();

        deployEvidence.sweep();

        assertThat(fresh(d).status()).isEqualTo(Deploy.EVIDENCE_FAILED);
        assertThat(failedItems(s)).singleElement()
                .satisfies(i -> assertThat(i.body()).contains("workspace_failed"));
    }
}
