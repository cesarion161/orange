package com.ai.orange.deploy;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.evidence.Evidence;
import com.ai.orange.evidence.EvidenceProperties;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.EvidenceGap;
import com.ai.orange.run.EvidenceRunner;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunOutcome;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.SessionChecks;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.RepoUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Evidence on the exact head (R7 spec §5.1, builder's call R7-1): the step that takes an {@code approved} deploy on.
 * A head deploys only with passing evidence on that exact SHA ({@link EvidenceRepository#passedOn}): a task's or a
 * session's integrated head usually has it, and goes straight to {@code building}. A head nobody verified (a PR the
 * user merged on GitHub, a merge commit) gets a verify of its own, owned by the deploy: a {@code verify} run with
 * neither task nor session ({@code input.deploy_id}), which {@link EvidenceRunner} executes like a session's, on a
 * clone of the head from the project's mirror, in container mode each command in a container of its own (one with
 * a Docker daemon under {@code evidence-docker}); its checks are {@code evidence} rows with {@code deploy_id}.
 *
 * <p>The commands are the project's {@code evidence} convention. With none in force nothing deploys: the deploy
 * ends {@code evidence_failed}, and the project has one open {@code deploy_failed} item saying so. When the verify
 * ends: every command passed → {@code building}; a command failed, or the run failed → {@code evidence_failed} and
 * one normal {@code deploy_failed} item with the failing command and the end of its output. A verify that only
 * stopped (a restart, a lost lease, the mirror or an image or Docker away; {@link #STOPPED}) said nothing about the
 * head and is queued again, up to {@link #MAX_VERIFIES} runs in all. Then {@link DeployService#advance} takes the
 * deploys on.
 */
@Component
public class DeployEvidence implements DeployStep {

    private static final Logger log = LoggerFactory.getLogger(DeployEvidence.class);

    /** The key of a deploy's verify run's input that names the deploy. */
    public static final String INPUT_KEY = "deploy_id";
    static final String ROLE = "verify";
    /** Like task work. */
    static final int PRIORITY = 100;
    /** Where a deploy's head is kept in the mirror while it is cloned. */
    static final String REF_PREFIX = "refs/orange/deploys/";
    static final String NO_COMMANDS = "no evidence commands are in force for the project (set the evidence "
            + "convention); orange never deploys a head nobody verified";
    /**
     * Run ends that say nothing about the head: the run only stopped, or what it needs (the repo's mirror, the
     * project's image, Docker) was not there for a while. The verify is queued again, up to {@link #MAX_VERIFIES}.
     */
    static final Set<String> STOPPED = Set.of("coordinator_restart", "lease_expired", "lease_lost", "repo_unavailable",
            "image_unavailable", "container_unavailable", "evidence_docker_unavailable");
    /**
     * The most verify runs one deploy gets. A deploy in {@code verifying} is in flight and holds every later one, so a
     * verify that keeps stopping (the suite runs out of memory, a heartbeat wedges) ends the deploy with its item.
     */
    static final int MAX_VERIFIES = 3;

    private final DeployRepository deploys;
    private final DeployProperties props;
    private final ProjectService projectService;
    private final ProjectRepository projects;
    private final RepoRepository repos;
    private final Mirrors mirrors;
    private final WorkConventions work;
    private final EvidenceRepository evidence;
    private final RunRepository runs;
    private final RunWorkspaces workspaces;
    private final HarnessProperties harness;
    private final AttentionService attention;
    private final AttentionRepository attentionItems;
    private final ObjectProvider<DeployService> service;
    private final TransactionTemplate tx;

    public DeployEvidence(DeployRepository deploys, DeployProperties props, ProjectService projectService,
                          ProjectRepository projects, RepoRepository repos, Mirrors mirrors, WorkConventions work,
                          EvidenceRepository evidence, RunRepository runs, RunWorkspaces workspaces,
                          HarnessProperties harness, AttentionService attention, AttentionRepository attentionItems,
                          ObjectProvider<DeployService> service, PlatformTransactionManager txManager) {
        this.attentionItems = attentionItems;
        this.deploys = deploys;
        this.props = props;
        this.projectService = projectService;
        this.projects = projects;
        this.repos = repos;
        this.mirrors = mirrors;
        this.work = work;
        this.evidence = evidence;
        this.runs = runs;
        this.workspaces = workspaces;
        this.harness = harness;
        this.attention = attention;
        this.service = service;
        this.tx = new TransactionTemplate(txManager);
    }

    // ─────────────────────────── the step ───────────────────────────

    @Override
    public String from() {
        return Deploy.APPROVED;
    }

    /**
     * {@code building} when the head has passing evidence of every command in force; otherwise queues the deploy's
     * own verify and returns {@code verifying}. No commands in force (or a broken convention): {@code evidence_failed}.
     */
    @Override
    public Optional<String> start(Deploy d) {
        List<String> commands;
        try {
            commands = work.evidence(d.projectId(), null).stream().map(EvidenceProperties.Command::command).toList();
        } catch (IllegalArgumentException e) {
            return Optional.of(failNow(d, "the project's evidence convention is broken: " + e.getMessage()));
        }
        if (commands.isEmpty()) return Optional.of(failNow(d, NO_COMMANDS));
        if (evidence.passedOn(d.projectId(), d.headSha(), commands)) {
            log.info("deploy {}: {} has passing evidence already", d.id(), DeployText.shortSha(d.headSha()));
            return Optional.of(Deploy.BUILDING);
        }
        Repo repo = projectService.githubRepos(d.projectId()).stream().findFirst().orElse(null);
        if (repo == null) return Optional.of(failNow(d, "the project has no GitHub repo to verify the head from"));
        Run run = queue(d, repo.id());
        log.info("deploy {}: nobody verified {}; its own verify is run {}", d.id(), DeployText.shortSha(d.headSha()),
                run.id());
        return Optional.of(Deploy.VERIFYING);
    }

    private Run queue(Deploy d, UUID repoId) {
        var input = Json.mapper().createObjectNode().put(INPUT_KEY, d.id().toString())
                .put("project_id", d.projectId().toString()).put("repo_id", repoId.toString())
                .put("head_sha", d.headSha());
        return runs.queueDetached(RunKind.VERIFY, ROLE, PRIORITY, JSONB.valueOf(input.toString()));
    }

    /**
     * Records why the deploy cannot be verified at all (the project's setup, not the head) and files the project's
     * item: one open {@code deploy_failed} item per project for it, not one per head. Its key carries the first deploy
     * it was filed for, since a key is unique forever: once the user resolves it, the next such deploy files anew.
     *
     * @return the status the deploy enters
     */
    private String failNow(Deploy d, String why) {
        deploys.note(d.id(), oneLine(why));
        String prefix = noEvidenceKey(d.projectId());
        boolean open = attentionItems.findUnresolved(List.of(AttentionItem.DEPLOY_FAILED)).stream()
                .anyMatch(i -> i.dedupeKey() != null && i.dedupeKey().startsWith(prefix));
        if (!open) fileItem(d, prefix + d.id(), why, null, null, null);
        log.info("deploy {}: {}", d.id(), why);
        return Deploy.EVIDENCE_FAILED;
    }

    /** The start of the key of a project's item for deploys that cannot be verified at all. */
    static String noEvidenceKey(UUID projectId) {
        return AttentionItem.DEPLOY_FAILED + ":no_evidence:" + projectId + ":";
    }

    /** The deploy's own item: its head's evidence failed, or its verify could not run. */
    private void fileItem(Deploy d, String why, String command, Integer exitCode, String output) {
        fileItem(d, AttentionItem.DEPLOY_FAILED + ":" + d.id(), why, command, exitCode, output);
    }

    private void fileItem(Deploy d, String key, String why, String command, Integer exitCode, String output) {
        String name = projects.findById(d.projectId()).map(Project::name).orElse("orange");
        attention.raise(AttentionItem.DEPLOY_FAILED, key, AttentionItem.NORMAL, d.projectId(), null,
                DeployText.evidenceFailedTitle(name, d.headSha()),
                DeployText.evidenceFailedBody(name, d.headSha(), why, command, exitCode, output));
    }

    // ─────────────────────────── the verify ───────────────────────────

    /** The deploy a {@code verify} run is for; null for a task's, a session's or any other run. */
    public static UUID deployOf(Run run) {
        if (run.kind() != RunKind.VERIFY || run.taskId() != null || run.attendedSessionId() != null) return null;
        String id = input(run).path(INPUT_KEY).asText("");
        try {
            return id.isBlank() ? null : UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Runs the deploy's verify (called by the verify executor, which owns processes, containers, the lease and the
     * timeout): the head is cloned from the project's mirror under the run's directory and each command of the
     * project's {@code evidence} convention runs there; the first failure ends it. A deploy that is no longer
     * {@code verifying} is not checked (stale).
     *
     * @throws RepoUnavailableException when the repo's mirror or the head cannot be read
     */
    public RunOutcome.Verification check(Run run, SessionChecks.Commands commands, Duration kindTimeout) {
        long started = System.nanoTime();
        JsonNode in = input(run);
        UUID deployId = deployOf(run);
        Deploy d = deployId == null ? null : deploys.findById(deployId).orElse(null);
        if (d == null || !Deploy.VERIFYING.equals(d.status())) {
            log.info("verify run {}: its deploy is no longer verifying; nothing to check", run.id());
            return new RunOutcome.Verification(true, false, List.of());
        }
        String head = d.headSha();
        List<EvidenceProperties.Command> required;
        try {
            required = work.evidence(d.projectId(), null);
        } catch (IllegalArgumentException e) {
            return gap(new EvidenceGap("custom", "evidence", null, "the evidence convention is broken: "
                    + e.getMessage()));
        }
        if (required.isEmpty()) return gap(new EvidenceGap("custom", "evidence", null, NO_COMMANDS));
        UUID repoId = UUID.fromString(in.path("repo_id").asText());
        Repo repo = repos.findById(repoId)
                .orElseThrow(() -> new RepoUnavailableException("the deploy's repo is gone", null));
        Path mirror;
        try {
            mirror = mirrors.ensure(repo.key());
            if (!hasCommit(mirror, head)) mirrors.fetch(repo.key());
        } catch (GitException e) {
            throw new RepoUnavailableException("could not read " + repo.key() + ": " + e.getMessage(), e);
        }
        if (!hasCommit(mirror, head)) throw new RepoUnavailableException(repo.key() + " has no commit " + head, null);
        String ref = REF_PREFIX + d.id();
        Path runDir = harness.runRoot().resolve(run.id().toString()).toAbsolutePath();
        Git.run(mirror, Git.QUICK, "update-ref", ref, head);
        long deadlineNanos = started + EvidenceRunner.deadline(kindTimeout,
                required.stream().map(EvidenceProperties.Command::timeout).toList()).toNanos();
        try {
            Path where;
            try {
                where = workspaces.cloneRef(mirror, ref, runDir);
            } catch (IOException e) {
                throw new IllegalStateException("could not clone " + head + " under " + runDir, e);
            }
            int n = 0;
            for (EvidenceProperties.Command c : required) {
                n++;
                Duration budget = Duration.ofNanos(Math.max(0,
                        Math.min(c.timeout().toNanos(), deadlineNanos - System.nanoTime())));
                SessionChecks.Commands.Result r = commands.run(where, n, c.command(), budget);
                boolean passed = r.exitCode() == 0;
                evidence.recordForDeploy(d.id(), run.id(), head, c.kind(), c.command(), r.exitCode(), r.outputTail(),
                        passed);
                if (!passed) return gap(new EvidenceGap(c.kind(), c.command(), r.exitCode(), r.outputTail()));
            }
            return new RunOutcome.Verification(false, true, List.of());
        } finally {
            commands.close();
            workspaces.discard(run.id(), runDir);
            Git.exitCode(mirror, Git.QUICK, "update-ref", "-d", ref);
        }
    }

    private static RunOutcome.Verification gap(EvidenceGap gap) {
        return new RunOutcome.Verification(false, false, List.of(gap));
    }

    private static boolean hasCommit(Path mirror, String sha) {
        return Git.exitCode(mirror, Git.QUICK, "cat-file", "-e", sha + "^{commit}") == 0;
    }

    // ─────────────────────────── its end ───────────────────────────

    /**
     * The verify run's post-run step: the deploy goes to {@code building}, or to {@code evidence_failed} with its
     * item; a run that only stopped is queued again. Only the deploy's newest verify decides. Then the deploys are
     * taken on ({@link DeployService#advance}).
     */
    public void after(Run run, RunResult result) {
        UUID deployId = deployOf(run);
        if (deployId == null) return;
        Boolean moved = tx.execute(s -> {
            deploys.lockAll();
            Deploy d = deploys.lock(deployId).orElse(null);
            if (d == null || !Deploy.VERIFYING.equals(d.status())) return false;
            List<Run> its = runs.findDetached(RunKind.VERIFY, INPUT_KEY, deployId);
            if (!its.isEmpty() && !its.getFirst().id().equals(run.id())) {
                log.info("deploy {}: verify run {} is not its newest; ignoring how it ended", d.id(), run.id());
                return false;
            }
            if (result.reason() == null && result.outcome() instanceof RunOutcome.Verification v && !v.stale()) {
                if (v.passed()) {
                    deploys.move(d.id(), Deploy.VERIFYING, Deploy.BUILDING);
                    log.info("deploy {}: its evidence passed on {}", d.id(), DeployText.shortSha(d.headSha()));
                    return true;
                }
                EvidenceGap g = v.gaps().isEmpty() ? null : v.gaps().getFirst();
                String why = g == null ? "its verify found gaps"
                        : g.exitCode() == null ? g.outputTail() : "a command failed";
                String note = g == null || g.exitCode() == null ? why
                        : "evidence failed: " + g.command() + " exited " + g.exitCode();
                deploys.move(d.id(), Deploy.VERIFYING, Deploy.EVIDENCE_FAILED, oneLine(note));
                fileItem(d, why, g == null || g.exitCode() == null ? null : g.command(),
                        g == null ? null : g.exitCode(), g == null || g.exitCode() == null ? null : g.outputTail());
                log.info("deploy {}: {}", d.id(), note);
                return true;
            }
            String reason = result.reason() == null ? "no_result" : result.reason();
            if (STOPPED.contains(reason)) {
                int tries = runs.findDetached(RunKind.VERIFY, INPUT_KEY, d.id()).size();
                if (tries < MAX_VERIFIES) {
                    Run again = queue(d, repoOf(run));
                    deploys.note(d.id(), "its verify stopped (" + reason + "); verifying again in run " + again.id());
                    log.info("deploy {}: verify run {} stopped ({}); queued {}", d.id(), run.id(), reason, again.id());
                    return false;
                }
                String why = "its verify stopped " + tries + " times, the last time with " + reason;
                deploys.move(d.id(), Deploy.VERIFYING, Deploy.EVIDENCE_FAILED, oneLine(why));
                fileItem(d, why, null, null, null);
                log.info("deploy {}: {}", d.id(), why);
                return true;
            }
            String why = "its verify could not run (" + reason + ")";
            deploys.move(d.id(), Deploy.VERIFYING, Deploy.EVIDENCE_FAILED, oneLine(why));
            fileItem(d, why, null, null, null);
            log.info("deploy {}: {}", d.id(), why);
            return true;
        });
        if (Boolean.TRUE.equals(moved)) takeOn(deployId);
    }

    /** The deploy itself (now building, a later step's), then the approved ones that waited for it. */
    private void takeOn(UUID deployId) {
        DeployService s = service.getObject();
        s.advance(deployId);
        for (Deploy waiting : deploys.inStatus(List.of(Deploy.APPROVED))) {
            try {
                s.advance(waiting.id());
            } catch (RuntimeException e) {
                log.warn("deploy {}: could not take it on: {}", waiting.id(), e.toString());
            }
        }
    }

    private static UUID repoOf(Run run) {
        return UUID.fromString(input(run).path("repo_id").asText());
    }

    // ─────────────────────────── the sweep ───────────────────────────

    @Scheduled(fixedDelayString = "${orange.deploy.poll:2m}", initialDelayString = "${orange.deploy.poll:2m}")
    void tick() {
        if (!props.enabled()) return;
        sweep();
    }

    /**
     * Ends the verifies that ended without their post-run step (the reaper fails a run whose lease ran out, or
     * that a previous instance left): a deploy in {@code verifying} whose newest verify run has finished is decided
     * from that run, as its post-run step would have. Never throws.
     */
    public void sweep() {
        for (Deploy d : deploys.inStatus(List.of(Deploy.VERIFYING))) {
            try {
                Run run = runs.findDetached(RunKind.VERIFY, INPUT_KEY, d.id()).stream().findFirst().orElse(null);
                if (run == null || run.status() == RunStatus.QUEUED || run.status() == RunStatus.RUNNING) continue;
                after(run, resultOf(run));
            } catch (RuntimeException e) {
                log.warn("deploy {}: could not look at its verify: {}", d.id(), e.toString());
            }
        }
    }

    /** How a finished run ended, read back: a run that succeeded by its evidence rows. */
    private RunResult resultOf(Run run) {
        if (run.status() != RunStatus.SUCCEEDED) {
            String reason = run.error() == null ? "no_result" : run.error();
            return new RunResult(run.id(), run.status(), reason, null, null, null, BigDecimal.ZERO);
        }
        List<Evidence> rows = evidence.findByDeploy(deployOf(run)).stream()
                .filter(e -> run.id().equals(e.runId())).toList();
        Evidence failed = rows.stream().filter(e -> !e.passed()).findFirst().orElse(null);
        RunOutcome.Verification v = failed != null
                ? gap(new EvidenceGap(failed.kind(), failed.command(), failed.exitCode(), failed.outputTail()))
                : rows.isEmpty() ? gap(new EvidenceGap("custom", "evidence", null, "its verify recorded no check"))
                : new RunOutcome.Verification(false, true, List.of());
        return new RunResult(run.id(), RunStatus.SUCCEEDED, null, v, null, null, BigDecimal.ZERO);
    }

    private static JsonNode input(Run run) {
        if (run.input() == null) return Json.mapper().createObjectNode();
        try {
            return Json.mapper().readTree(run.input().data());
        } catch (Exception e) {
            return Json.mapper().createObjectNode();
        }
    }

    /** A note on one line, as shown ({@link DeployText#visible}): a command in it is the project's text. */
    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").strip();
        return DeployText.visible(t);
    }
}
