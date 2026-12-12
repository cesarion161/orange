package com.ai.orange.evidence;

import static com.ai.orange.db.jooq.Tables.ATTENTION_ITEMS;
import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.harness.container.ContainerTestSupport.containersOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.planner.PlanApproval;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectCreation;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.EvidenceRunner;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The evidence trial (inbox spec §5.2, decision D1): the commands orange detected run once on the
 * head of the project's base, each in a container of the test image, and go in force when they
 * pass. A bare repository stands in for GitHub. Real Docker, no model.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class EvidenceTrialIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("trial-it-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("trial-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("trial-mirrors-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
        ContainerTestSupport.register(r);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        // Every sweep looks at the base again.
        r.add("orange.evidence.trial-recheck", () -> "0s");
    }

    @Autowired EvidenceTrials trials;
    @Autowired EvidenceTrialRepository trialRows;
    @Autowired EvidenceAsk evidenceAsk;
    @Autowired EvidenceRunner evidenceRunner;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired ProjectRepository projectRows;
    @Autowired ProjectService projects;
    @Autowired ProjectCreation creation;
    @Autowired RepoRepository repos;
    @Autowired SpaceRepository space;
    @Autowired WorkConventions work;
    @Autowired AttentionRepository attention;
    @Autowired AttentionService attentionService;
    @Autowired SpaceService spaceService;
    @Autowired SchedulerPause pause;
    @Autowired DSLContext dsl;
    @Autowired ApplicationEvents events;
    @MockitoSpyBean RunWorkspaces workspaces;

    @BeforeEach
    void unpause() {
        pause.resume();
    }

    record Fixture(Project project, Repo repo, RepoKey key) {}

    /** An active project on a fresh repo whose {@code make test} runs {@code test.sh}: {@code script}. */
    Fixture project(String script) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("trial/r" + tag);
        GITHUB.commit(key, "main", "Makefile", "test:\n\tsh test.sh\n");
        GITHUB.commit(key, "main", "test.sh", script + "\n");
        // Straight into the table: no activation, so no trial is started behind the test's back.
        Project p = projectRows.insert("trial-" + tag, Project.ACTIVE, null);
        Repo repo = repos.insertIfAbsent(p.id(), key, "main");
        return new Fixture(p, repo, key);
    }

    /** Claims the queued trial run, as the scheduler would, and executes it here. */
    RunResult execute(UUID runId) {
        return evidenceRunner.execute(claim(runId));
    }

    Run claim(UUID runId) {
        OffsetDateTime now = OffsetDateTime.now();
        int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                .set(RUNS.STARTED_AT, now)
                .where(RUNS.ID.eq(runId).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
        assertThat(claimed).as("the trial's run is queued").isEqualTo(1);
        return runs.findById(runId).orElseThrow();
    }

    Optional<SpaceItem> evidenceInForce(Project p) {
        return space.activeConvention(p.id(), null, WorkConventions.EVIDENCE);
    }

    static String shortHead(String sha) {
        return sha.substring(0, 7);
    }

    @Test
    void passingTrialPutsCommandsInForce() {
        Fixture f = project("echo all-good; exit 0");
        String head = GITHUB.head(f.key(), "main");
        evidenceAsk.ask(f.project(), List.of("make test"));

        UUID runId = trials.request(f.project().id()).orElseThrow();
        assertThat(trials.state(f.project().id())).isEqualTo(PlanApproval.Evidence.TRIAL_PENDING);
        RunResult result = execute(runId);

        assertThat(result.status()).as(String.valueOf(result.reason())).isEqualTo(RunStatus.SUCCEEDED);
        SpaceItem convention = evidenceInForce(f.project()).orElseThrow();
        assertThat(convention.authorKind()).isEqualTo(SpaceItem.ORANGE);
        assertThat(convention.body().data()).contains("[\"make test\"]");
        assertThat(work.evidence(f.project().id(), null)).extracting(EvidenceProperties.Command::command)
                .containsExactly("make test");
        assertThat(space.find(f.project().id(), Set.of(SpaceItem.ACTIVE)))
                .filteredOn(i -> SpaceItem.DECISION.equals(i.kind()))
                .singleElement().satisfies(d -> {
                    assertThat(d.authorKind()).isEqualTo(SpaceItem.ORANGE);
                    assertThat(d.body().data()).contains("make test").contains("main@" + shortHead(head));
                });
        AttentionItem item = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        assertThat(item.status()).isEqualTo(AttentionItem.RESOLVED);
        assertThat(item.resolvedBy()).isEqualTo("orange");
        assertThat(item.resolution()).contains("make test").contains("main@" + shortHead(head));
        // orange's own proposal of the same commands is not left waiting for an accept.
        assertThat(space.find(f.project().id(), Set.of(SpaceItem.PROPOSED))).isEmpty();

        EvidenceTrial trial = trialRows.latest(f.project().id(), f.repo().id()).orElseThrow();
        assertThat(trial.result()).isEqualTo(EvidenceTrial.PASSED);
        assertThat(trial.headSha()).isEqualTo(head);
        assertThat(trial.runId()).isEqualTo(runId);
        assertThat(trials.state(f.project().id())).isEqualTo(PlanApproval.Evidence.IN_FORCE);
        assertThat(events.stream(TrialFinished.class)).contains(new TrialFinished(f.project().id(), true));
        assertThat(containersOf(runId)).isEmpty();
        assertThat(RUN_ROOT.resolve(runId.toString()).resolve("workspace")).doesNotExist();
        // In force: the sweep has nothing to try.
        trials.sweep();
        assertThat(trialRows.latest(f.project().id(), f.repo().id()).orElseThrow().id()).isEqualTo(trial.id());
    }

    @Test
    void failingTrialFilesTheItemWithOutput() {
        Fixture f = project("echo broken-on-purpose; exit 3");

        UUID runId = trials.request(f.project().id()).orElseThrow();
        execute(runId);

        assertThat(evidenceInForce(f.project())).isEmpty();
        EvidenceTrial trial = trialRows.latest(f.project().id(), f.repo().id()).orElseThrow();
        assertThat(trial.result()).isEqualTo(EvidenceTrial.FAILED);
        assertThat(trial.outputTail()).contains("broken-on-purpose");
        AttentionItem item = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        assertThat(item.status()).isNotEqualTo(AttentionItem.RESOLVED);
        assertThat(item.body()).contains("make test").contains("broken-on-purpose").contains("(exit 2)")
                .contains("Error 3")
                .contains("\"done\"");
        assertThat(trials.state(f.project().id())).isEqualTo(PlanApproval.Evidence.NONE);
        assertThat(events.stream(TrialFinished.class)).contains(new TrialFinished(f.project().id(), false));
    }

    @Test
    void aFailedTrialUpdatesTheItemAlreadyFiled() {
        Fixture f = project("echo nope; exit 1");
        evidenceAsk.ask(f.project(), List.of("make test"));
        UUID before = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow().id();

        execute(trials.request(f.project().id()).orElseThrow());

        AttentionItem item = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        assertThat(item.id()).isEqualTo(before);
        assertThat(item.body()).contains("nope").contains("make test");
    }

    @Test
    void archivedMeanwhileGetsNothing() {
        Fixture f = project("exit 0");

        UUID runId = trials.request(f.project().id()).orElseThrow();
        projects.update(f.project().id(), null, Project.ARCHIVED, null);
        execute(runId);

        assertThat(evidenceInForce(f.project())).isEmpty();
        assertThat(attention.findByKey(EvidenceAsk.key(f.project()))).isEmpty();
    }

    @Test
    void movedBaseIsTriedAgain() {
        Fixture f = project("exit 3");
        String oldHead = GITHUB.head(f.key(), "main");
        UUID first = trials.request(f.project().id()).orElseThrow();
        execute(first);
        // The same head is not tried twice.
        assertThat(trials.request(f.project().id())).isEmpty();

        String newHead = GITHUB.commit(f.key(), "main", "other.txt", "x\n");
        trials.sweep();

        EvidenceTrial latest = trialRows.latest(f.project().id(), f.repo().id()).orElseThrow();
        assertThat(latest.headSha()).isEqualTo(newHead);
        assertThat(latest.result()).isEqualTo(EvidenceTrial.RUNNING);
        assertThat(latest.runId()).isNotEqualTo(first);
        assertThat(runs.findById(latest.runId()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        assertThat(trialRows.findByRun(first).orElseThrow().headSha()).isEqualTo(oldHead);
    }

    @Test
    void notEligibleWhenTheUserDroppedEvidence() {
        Fixture f = project("exit 0");
        SpaceItem set = space.insert(f.project().id(), null, SpaceItem.CONVENTION, WorkConventions.EVIDENCE,
                org.jooq.JSONB.valueOf("{\"value\":[\"make test\"]}"), SpaceItem.DROPPED, SpaceItem.USER, null, null,
                null);
        assertThat(set.status()).isEqualTo(SpaceItem.DROPPED);

        assertThat(trials.request(f.project().id())).isEmpty();
    }

    @Test
    void aTrialWhoseRunEndedElsewhereIsUnavailableAndTriedAgain() {
        Fixture f = project("exit 0");
        String head = GITHUB.head(f.key(), "main");
        UUID runId = trials.request(f.project().id()).orElseThrow();
        EvidenceTrial trial = trialRows.findByRun(runId).orElseThrow();
        // What the reaper does to a run whose lease ran out: the row only.
        claim(runId);
        runs.finish(runId, RunStatus.FAILED, "lease_expired", BigDecimal.ZERO, 0, 0, 0, null);

        trials.sweep();

        // The run only stopped: nothing went in force, and there is nothing to tell the user yet.
        assertThat(evidenceInForce(f.project())).isEmpty();
        assertThat(trialRows.findByRun(runId)).isEmpty();
        assertThat(attention.findByKey(EvidenceAsk.key(f.project()))).as("no item for a run that only stopped")
                .isEmpty();
        // That said nothing about the commands: the same head is tried again, with a new run.
        EvidenceTrial again = trialRows.latest(f.project().id(), f.repo().id()).orElseThrow();
        assertThat(again.id()).isEqualTo(trial.id());
        assertThat(again.headSha()).isEqualTo(head);
        assertThat(again.result()).isEqualTo(EvidenceTrial.RUNNING);
        assertThat(again.runId()).isNotEqualTo(runId);
        assertThat(runs.findById(again.runId()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
        assertThat(trials.state(f.project().id())).isEqualTo(PlanApproval.Evidence.TRIAL_PENDING);

        // And this time it runs: its commands go in force.
        execute(again.runId());
        assertThat(evidenceInForce(f.project())).isPresent();
    }

    /** A trial docker could not start says why: that is the user's to fix (the image, the daemon). */
    @Test
    void aTrialDockerCouldNotStartFilesTheItem() {
        Fixture f = project("exit 0");
        UUID runId = trials.request(f.project().id()).orElseThrow();
        claim(runId);
        runs.finish(runId, RunStatus.FAILED, "container_unavailable", BigDecimal.ZERO, 0, 0, 0, null);

        trials.sweep();

        AttentionItem item = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        assertThat(item.body()).contains("could not").contains("container_unavailable");
    }

    /**
     * One item per project: once the user answered it, a failing head is no news; orange speaks again
     * only after the user set the project's {@code evidence} or {@code done} convention.
     */
    @Test
    void anAnsweredItemStaysAnsweredUntilTheUserSetsEvidenceOrDone() throws Exception {
        Fixture f = project("echo first; exit 3");
        execute(trials.request(f.project().id()).orElseThrow());
        AttentionItem first = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        attentionService.resolve(first.id(), "later", "user");

        GITHUB.commit(f.key(), "main", "test.sh", "echo second; exit 3\n");
        execute(trials.request(f.project().id()).orElseThrow());

        assertThat(evidenceItems(f.project())).as("silent: no new item per failing head").singleElement()
                .satisfies(i -> {
                    assertThat(i.status()).isEqualTo(AttentionItem.RESOLVED);
                    assertThat(i.body()).contains("first").doesNotContain("second");
                });

        SpaceItem done = spaceService.setConvention(f.project().id(), null, WorkConventions.DONE,
                com.ai.orange.json.Json.mapper().readTree("[\"evidence\", \"integrated\"]"), SpaceService.Author.USER);
        GITHUB.commit(f.key(), "main", "test.sh", "echo third; exit 3\n");
        execute(trials.request(f.project().id()).orElseThrow());

        AttentionItem again = attention.findByKey(EvidenceAsk.key(f.project()) + ":" + done.id()).orElseThrow();
        assertThat(again.status()).isEqualTo(AttentionItem.OPEN);
        assertThat(again.body()).contains("third");
        assertThat(evidenceItems(f.project())).hasSize(2);
    }

    /** A head in which the detector found nothing is not cloned again at the next look. */
    @Test
    void aHeadWithNothingDetectedIsReadOnce() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("trial/n" + tag);
        GITHUB.commit(key, "main", "README.md", "nothing to run\n");
        Project p = projectRows.insert("trial-n" + tag, Project.ACTIVE, null);
        repos.insertIfAbsent(p.id(), key, "main");

        long before = trials.detections();
        assertThat(trials.request(p.id())).isEmpty();
        assertThat(trials.detections()).isEqualTo(before + 1);
        assertThat(trials.request(p.id())).as("the same head again").isEmpty();
        assertThat(trials.detections()).as("not cloned again").isEqualTo(before + 1);

        GITHUB.commit(key, "main", "Makefile", "test:\n\techo ok\n");
        assertThat(trials.request(p.id())).as("a new head is read").isPresent();
        assertThat(trials.detections()).isEqualTo(before + 2);
    }

    /** A drop is a change too: the user drops their done = [committed], trials resume, and a failure is told. */
    @Test
    void theUsersDropOfDoneReArmsTheItem() throws Exception {
        Fixture f = project("echo first; exit 3");
        execute(trials.request(f.project().id()).orElseThrow());
        AttentionItem first = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        attentionService.resolve(first.id(), "no checks here", "user");
        SpaceItem done = spaceService.setConvention(f.project().id(), null, WorkConventions.DONE,
                com.ai.orange.json.Json.mapper().readTree("[\"committed\"]"), SpaceService.Author.USER);
        GITHUB.commit(f.key(), "main", "test.sh", "echo second; exit 3\n");
        assertThat(trials.request(f.project().id())).as("no evidence needed: no trial").isEmpty();

        spaceService.drop(done.id());
        execute(trials.request(f.project().id()).orElseThrow());

        AttentionItem again = attention.findByKey(EvidenceAsk.key(f.project()) + ":" + done.id() + ":dropped")
                .orElseThrow();
        assertThat(again.status()).isEqualTo(AttentionItem.OPEN);
        assertThat(again.body()).contains("second");
    }

    /** An item orange resolved itself (its trial passed) never silences a later failure. */
    @Test
    void anItemOrangeResolvedDoesNotSilenceALaterFailure() {
        Fixture f = project("exit 0");
        evidenceAsk.ask(f.project(), List.of("make test"));
        execute(trials.request(f.project().id()).orElseThrow());
        AttentionItem resolved = attention.findByKey(EvidenceAsk.key(f.project())).orElseThrow();
        assertThat(resolved.resolvedBy()).isEqualTo("orange");

        // The user drops orange's commands; the tests now fail on a new head.
        spaceService.drop(evidenceInForce(f.project()).orElseThrow().id());
        GITHUB.commit(f.key(), "main", "test.sh", "echo now-broken; exit 3\n");
        execute(trials.request(f.project().id()).orElseThrow());

        AttentionItem told = attention.findByKey(EvidenceAsk.key(f.project()) + ":" + resolved.id()).orElseThrow();
        assertThat(told.status()).isEqualTo(AttentionItem.OPEN);
        assertThat(told.body()).contains("now-broken");
    }

    /** A clone that failed says nothing about the head: it is read again next time. */
    @Test
    void aHeadThatCouldNotBeReadIsNotRememberedAsEmpty() throws Exception {
        Fixture f = project("exit 0");
        org.mockito.Mockito.doThrow(new java.io.IOException("disk full")).when(workspaces).cloneRef(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.startsWith("refs/remotes/origin/"),
                org.mockito.ArgumentMatchers.any());
        try {
            assertThat(trials.request(f.project().id())).as("the clone failed").isEmpty();
        } finally {
            org.mockito.Mockito.reset(workspaces);
        }
        assertThat(trials.request(f.project().id())).as("the same head is read again").isPresent();
    }

    List<AttentionItem> evidenceItems(Project p) {
        return dsl.selectFrom(ATTENTION_ITEMS).where(ATTENTION_ITEMS.PROJECT_ID.eq(p.id())
                        .and(ATTENTION_ITEMS.KIND.eq(EvidenceAsk.EVIDENCE_MISSING)))
                .orderBy(ATTENTION_ITEMS.CREATED_AT.asc()).fetch()
                .map(r -> attention.findById(r.getId()).orElseThrow());
    }

    @Test
    void anUnavailableTrialIsNotRetriedWhileItsRunIsPending() {
        Fixture f = project("exit 0");
        UUID runId = trials.request(f.project().id()).orElseThrow();
        claim(runId);
        runs.finish(runId, RunStatus.FAILED, "coordinator_restart", BigDecimal.ZERO, 0, 0, 0, null);
        trials.sweep();
        UUID retried = trialRows.latest(f.project().id(), f.repo().id()).orElseThrow().runId();

        // A second request while the retry is queued starts nothing more.
        assertThat(trials.request(f.project().id())).isEmpty();
        assertThat(trialRows.latest(f.project().id(), f.repo().id()).orElseThrow().runId()).isEqualTo(retried);
    }

    @Test
    void aProjectBecomingActiveStartsATrial() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        RepoKey key = GITHUB.create("trial/a" + tag);
        GITHUB.commit(key, "main", "Makefile", "test:\n\tsh test.sh\n");
        GITHUB.commit(key, "main", "test.sh", "exit 0\n");

        Project p = creation.create("trial-a" + tag, null, key.toString(), false, null);

        Repo repo = repos.findByKey(key).orElseThrow();
        EvidenceTrial trial = await(() -> trialRows.latest(p.id(), repo.id()));
        assertThat(trial.commands()).containsExactly("make test");
        assertThat(trial.headSha()).isEqualTo(GITHUB.head(key, "main"));
    }

    static <T> T await(Supplier<Optional<T>> probe) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (true) {
            Optional<T> v = probe.get();
            if (v.isPresent()) return v.get();
            assertThat(System.nanoTime()).as("not reached in time").isLessThan(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
