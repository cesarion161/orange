package com.ai.orange.run;

import com.ai.orange.deploy.DeployEvidence;
import com.ai.orange.evidence.EvidenceProperties;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.evidence.EvidenceTrials;
import com.ai.orange.evidence.TaskEvidence;
import com.ai.orange.images.SysboxWatch;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.worktree.RepoUnavailableException;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.claude.ClaudeCodeCommand;
import com.ai.orange.harness.container.ContainerOutput;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.Nonce;
import com.ai.orange.json.Json;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.WorktreeService;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Executes {@code verify} runs: orange itself, not an agent, checks the head of a task or of one
 * of the user's sessions. A task's worktree
 * must be at the head the run was queued for and clean, and every configured evidence command
 * must pass. Each check becomes an {@code evidence} row; the failures come back as gaps.
 *
 * <p>Commands run as {@code sh -c} in the worktree with only the harness's allowlisted
 * environment, so they never see the coordinator's own secrets.
 *
 * <p>In container mode a task's commands execute what its agent wrote, so each runs in a container
 * of its own, on a clone of the head under the run's directory: the task's worktree, in which
 * orange runs git, is never written by them. A session's commands stay on the host; they are the
 * user's own, on the user's own code.
 *
 * <p>Under {@code evidence-docker} (R5 spec §7.2) a run's commands, a task's, a session's or a trial's, share one
 * sysbox container of the project's docker variant with a Docker daemon of its own ({@link DockerEvidence}): it is
 * started once per run on the clone, each command is a {@code docker exec} in it, and the run's end removes it. A
 * container that does not come up, or a command whose nonce never appeared, ends the run
 * {@code evidence_docker_unavailable} with no row for that command ({@link SysboxWatch} holds the project's next
 * ones). A command that times out takes the container with it: the commands after it are recorded as not run.
 *
 * <p>A run may take {@link #deadline}: its kind's timeout, or more when its commands' own timeouts add up to more.
 *
 * <p>It also executes {@code evidence_trial} runs ({@link EvidenceTrials}, inbox spec §5.2): the
 * commands orange detected, on a clone of the project's base head, each in a container of its own, and
 * only in container mode. Their result goes to {@code evidence_trials}, not to {@code evidence}.
 *
 * <p>And a deploy's own verify ({@link DeployEvidence}, R7 spec §5.1): a {@code verify} run with neither task nor
 * session, on a clone of a head nobody verified, its commands run as a session's are; its checks are the deploy's.
 */
@Component
public class EvidenceRunner implements RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(EvidenceRunner.class);
    static final String STATUS_COMMAND = "git status --porcelain";
    /** The evidence kind, command and output of a head whose worker image does not build (R5 spec §6.5). */
    public static final String IMAGE_KIND = "image";
    public static final String IMAGE_COMMAND = "worker image";
    public static final String IMAGE_GAP = "the worker image does not build: ";
    /** How long a killed command gets to release its output pipe. */
    private static final long DRAIN_MILLIS = 2_000;
    /** How long a removed container's client gets to end before the container is removed once more. */
    private static final long CLIENT_EXIT_MILLIS = 5_000;
    /** The longest a verify (a task's, a session's) or a trial may take, whatever its commands say. */
    public static final Duration MAX_DEADLINE = Duration.ofHours(2);
    /** What a run takes beyond its commands' own timeouts: its clone, its container. */
    static final Duration DEADLINE_MARGIN = Duration.ofMinutes(5);
    /** The row of a command that did not run because an earlier one timed out and took the container. */
    public static final String NOT_RUN = "not run: an earlier command timed out";

    private final RunRepository runs;
    private final EvidenceRepository evidence;
    private final WorktreeService worktrees;
    private final EvidenceProperties props;
    private final HarnessProperties harnessProps;
    private final RunsProperties runsProps;
    private final RunLifecycle lifecycle;
    private final Supplier<Map<String, String>> hostEnv;
    private final SessionChecks sessionChecks;
    private final ContainerRuntime containers;
    private final RunWorkspaces workspaces;
    /** A task's evidence commands: its project's, or {@code orange.evidence.commands}. */
    private final Function<UUID, List<EvidenceProperties.Command>> taskCommands;
    private final EvidenceTrials trials;
    /** A deploy's own verify; null in tests that have none. */
    private final DeployEvidence deployEvidence;
    private final Set<Started> live = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;
    /**
     * The image a run's commands start from, asked once per run: a project's own, or null for
     * {@code orange.runner.container.image}. Docker failing to start a project's own while docker answers is
     * {@code image_unavailable}.
     */
    private final RunImages images;
    /** The project's evidence-docker holds and item; null in tests that have none. */
    private final SysboxWatch watch;
    private final DockerEvidence docker;

    @Autowired
    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, SessionChecks sessionChecks, ContainerRuntime containers,
                          RunWorkspaces workspaces, TaskRepository tasks, TaskEvidence taskEvidence,
                          EvidenceTrials trials, RunImages images, SysboxWatch watch,
                          @Lazy DeployEvidence deployEvidence) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, System::getenv, sessionChecks,
                containers, workspaces,
                id -> tasks.findById(id).map(taskEvidence::commands).orElseGet(props::commands), trials, images, watch,
                deployEvidence);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, null, null, null);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, sessionChecks, containers,
                workspaces, id -> props.commands());
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces,
                          Function<UUID, List<EvidenceProperties.Command>> taskCommands) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, sessionChecks, containers,
                workspaces, taskCommands, null);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces,
                          Function<UUID, List<EvidenceProperties.Command>> taskCommands, EvidenceTrials trials) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, sessionChecks, containers,
                workspaces, taskCommands, trials, RunImages.DEFAULT);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces,
                          Function<UUID, List<EvidenceProperties.Command>> taskCommands, EvidenceTrials trials,
                          RunImages images) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, sessionChecks, containers,
                workspaces, taskCommands, trials, images, null);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces,
                          Function<UUID, List<EvidenceProperties.Command>> taskCommands, EvidenceTrials trials,
                          RunImages images, SysboxWatch watch) {
        this(runs, evidence, worktrees, props, harnessProps, runsProps, lifecycle, hostEnv, sessionChecks, containers,
                workspaces, taskCommands, trials, images, watch, null);
    }

    public EvidenceRunner(RunRepository runs, EvidenceRepository evidence, WorktreeService worktrees,
                          EvidenceProperties props, HarnessProperties harnessProps, RunsProperties runsProps,
                          RunLifecycle lifecycle, Supplier<Map<String, String>> hostEnv,
                          SessionChecks sessionChecks, ContainerRuntime containers, RunWorkspaces workspaces,
                          Function<UUID, List<EvidenceProperties.Command>> taskCommands, EvidenceTrials trials,
                          RunImages images, SysboxWatch watch, DeployEvidence deployEvidence) {
        this.deployEvidence = deployEvidence;
        this.images = images == null ? RunImages.DEFAULT : images;
        this.watch = watch;
        this.docker = containers == null ? null : new DockerEvidence(containers, runsProps.workerId(), () -> stopping);
        this.trials = trials;
        this.taskCommands = taskCommands;
        this.sessionChecks = sessionChecks;
        this.containers = containers;
        this.workspaces = workspaces;
        this.runs = runs;
        this.evidence = evidence;
        this.worktrees = worktrees;
        this.props = props;
        this.harnessProps = harnessProps;
        this.runsProps = runsProps;
        this.lifecycle = lifecycle;
        this.hostEnv = hostEnv;
    }

    @Override
    public Set<RunKind> kinds() {
        return EnumSet.of(RunKind.VERIFY, RunKind.EVIDENCE_TRIAL);
    }

    /**
     * How long a run with these commands may take (R5 spec, verify deadline): its kind's timeout, or the sum of
     * its commands' own timeouts and {@link #DEADLINE_MARGIN} when that is more, never more than
     * {@link #MAX_DEADLINE}. For task verifies, session verifies and trials.
     */
    public static Duration deadline(Duration kindTimeout, List<Duration> commandTimeouts) {
        Duration sum = DEADLINE_MARGIN;
        for (Duration d : commandTimeouts) sum = sum.plus(d);
        Duration longer = sum.compareTo(kindTimeout) > 0 ? sum : kindTimeout;
        return longer.compareTo(MAX_DEADLINE) > 0 ? MAX_DEADLINE : longer;
    }

    /** Evidence commands running right now. */
    public int liveCommands() {
        return live.size();
    }

    /**
     * Stopping orange stops its evidence commands: each is killed (process tree included) and its
     * verify run ends {@code coordinator_restart}, recording no evidence for the killed command.
     */
    @PreDestroy
    public void shutdown() {
        stopping = true;
        if (live.isEmpty()) return;
        log.warn("stopping: killing {} running evidence command(s)", live.size());
        live.forEach(s -> s.kill().run());
        long deadline = System.nanoTime() + WorkerRunner.SHUTDOWN_GRACE.toNanos();
        while (!live.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public RunResult execute(Run run) {
        if (Boolean.FALSE.equals(lifecycle.renewLease(run))) {
            log.warn("verify run {} is no longer this worker's to run; skipping it", run.id());
            return lifecycle.fromRow(run.id());
        }
        if (lifecycle.taskEnded(run)) return lifecycle.finishCancelled(run);
        if (stopping) return lifecycle.finish(run, RunResult.failed(run.id(), "coordinator_restart"));
        String head = inputHead(run);
        lifecycle.started(run, Json.mapper().createObjectNode().put("head_sha", head));
        String image = null;
        Optional<String> imageGap = Optional.empty();
        UUID dockerProject = null;
        try {
            // The project's toolchain: once per run, and only for commands that run in containers.
            if (containers != null && containers.enabled()) {
                try {
                    image = images.imageFor(run);
                    imageGap = images.imageGap(run);
                    dockerProject = images.evidenceDocker(run).orElse(null);
                } catch (RuntimeException e) {
                    // The project's image, not orange's: nothing is recorded, nothing counts, nothing pauses.
                    log.error("verify run {}: could not look up its project's image: {}", run.id(), e.toString());
                    return lifecycle.finish(run, RunResult.failed(run.id(), "image_unavailable"));
                }
            }
            if (run.kind() == RunKind.EVIDENCE_TRIAL) return trial(run, image, dockerProject);
            if (DeployEvidence.deployOf(run) != null) return verifyDeploy(run, image, dockerProject);
            return run.attendedSessionId() != null ? verifySession(run, image, dockerProject)
                    : verify(run, head, image, imageGap, dockerProject);
        } catch (DockerDown e) {
            // Sysbox's trouble or the daemon's, not the work's: nothing is recorded for the command, nothing counts,
            // and the project's evidence-docker runs wait a while.
            log.error("verify run {}: its evidence container's Docker did not come up: {}", run.id(), e.getMessage());
            if (watch != null) watch.evidenceDockerUnavailable(dockerProject);
            return lifecycle.finish(run, RunResult.failed(run.id(), "evidence_docker_unavailable"));
        } catch (TaskEnded e) {
            return lifecycle.finishCancelled(run);
        } catch (LeaseLost e) {
            log.warn("verify run {} lost its lease; stopping", run.id());
            return lifecycle.fromRow(run.id());
        } catch (Interrupted e) {
            return lifecycle.finish(run, RunResult.failed(run.id(), "coordinator_restart"));
        } catch (NoContainer e) {
            // No verdict on the work: nothing is recorded for the command, and nothing counts.
            log.error("verify run {}: docker could not run an evidence command: {}. Is the image {} built "
                    + "(orange/worker/build.sh) and the Docker daemon running?", run.id(), e.getMessage(),
                    containers.settings().image());
            return lifecycle.finish(run, RunResult.failed(run.id(), "container_unavailable"));
        } catch (ImageUnavailable e) {
            // The project's image, not docker: nothing is recorded, nothing counts, nothing pauses.
            log.error("verify run {}: docker could not start the project's image {}: {}", run.id(), image,
                    e.getMessage());
            try {
                images.unavailable(run, image);
            } catch (RuntimeException ex) {
                log.warn("verify run {}: could not ask for {} to be built again: {}", run.id(), image, ex.toString());
            }
            return lifecycle.finish(run, RunResult.failed(run.id(), "image_unavailable"));
        } catch (RepoUnavailableException e) {
            log.error("verify run {}: {}", run.id(), e.getMessage());
            return lifecycle.finish(run, RunResult.failed(run.id(), "repo_unavailable"));
        } catch (BadConvention e) {
            // The project's own setting: its task fails and says why, orange goes on with the others.
            log.error("verify run {}: the project's evidence convention is broken: {}", run.id(), e.getMessage());
            return lifecycle.finish(run, RunResult.failed(run.id(), "bad_convention"));
        } catch (RuntimeException e) {
            log.error("verify run {} failed: {}", run.id(), e.toString());
            return lifecycle.finish(run, RunResult.failed(run.id(), "workspace_failed"));
        }
    }

    /** A session's work is checked from GitHub, at the head its stop reported (see {@link SessionChecks}). */
    private RunResult verifySession(Run run, String image, UUID dockerProject) {
        if (sessionChecks == null) throw new IllegalStateException("this runner does not check sessions");
        boolean contained = containers != null && containers.enabled();
        // The commands run the session's code: in container mode each gets a container of its own, or under
        // evidence-docker all of them one with a daemon of its own.
        SessionChecks.Commands commands = dockerProject != null ? new InDocker(run, image, dockerProject)
                : (dir, n, command, budget) -> {
                    CommandResult r = runCommand(run, dir, command, budget,
                            contained ? DockerCommand.runName(run.id()) + "-c" + n : null, image, null);
                    return new SessionChecks.Commands.Result(r.exitCode(), r.outputTail());
                };
        RunOutcome.SessionCheck outcome;
        try {
            outcome = sessionChecks.check(run, commands, runsProps.timeout(RunKind.VERIFY));
        } finally {
            commands.close();
        }
        runs.recordOutcome(run.id(), outcome.toJsonb());
        log.info("verify run {} for session {}: {}", run.id(), run.attendedSessionId(), outcome.status());
        return lifecycle.finish(run, new RunResult(run.id(), RunStatus.SUCCEEDED, null, outcome, null, null,
                BigDecimal.ZERO));
    }

    /** The commands orange detected, on the project's base head, each in a container: never on the host. */
    private RunResult trial(Run run, String image, UUID dockerProject) {
        if (trials == null) throw new IllegalStateException("this runner does not run evidence trials");
        if (containers == null || !containers.enabled()) {
            log.error("evidence trial run {}: orange is not in container mode; the repo's code is not run on the host",
                    run.id());
            return lifecycle.finish(run, RunResult.failed(run.id(), "not_contained"));
        }
        SessionChecks.Commands commands = dockerProject != null ? new InDocker(run, image, dockerProject)
                : (dir, n, command, budget) -> {
                    CommandResult r = runCommand(run, dir, command, budget,
                            DockerCommand.runName(run.id()) + "-c" + n, image, null);
                    return new SessionChecks.Commands.Result(r.exitCode(), r.outputTail());
                };
        RunOutcome.Verification outcome;
        try {
            outcome = trials.check(run, commands, runsProps.timeout(RunKind.VERIFY), image, dockerProject != null);
        } finally {
            commands.close();
        }
        log.info("evidence trial run {}: {}", run.id(), outcome.passed() ? "passed" : "failed");
        return conclude(run, outcome);
    }

    /**
     * A deploy's own verify of a head nobody verified (R7 spec §5.1): a clone of the head, and its commands as a
     * session's run: in container mode each in a container of its own (all in one with a Docker daemon under
     * {@code evidence-docker}), else on the host.
     */
    private RunResult verifyDeploy(Run run, String image, UUID dockerProject) {
        if (deployEvidence == null) throw new IllegalStateException("this runner does not verify deploys");
        boolean contained = containers != null && containers.enabled();
        SessionChecks.Commands commands = dockerProject != null ? new InDocker(run, image, dockerProject)
                : (dir, n, command, budget) -> {
                    CommandResult r = runCommand(run, dir, command, budget,
                            contained ? DockerCommand.runName(run.id()) + "-c" + n : null, image, null);
                    return new SessionChecks.Commands.Result(r.exitCode(), r.outputTail());
                };
        RunOutcome.Verification outcome;
        try {
            outcome = deployEvidence.check(run, commands, runsProps.timeout(RunKind.VERIFY));
        } finally {
            commands.close();
        }
        log.info("verify run {} for a deploy: {}", run.id(), outcome.stale() ? "stale"
                : outcome.passed() ? "passed" : "failed");
        return conclude(run, outcome);
    }

    /** @param imageGap the head asks for a worker image that does not build: its log tail, the head's gap */
    private RunResult verify(Run run, String head, String image, Optional<String> imageGap, UUID dockerProject) {
        Path wt = run.taskId() == null ? null : worktrees.resolve(run.taskId());
        if (wt == null || head.isBlank() || !Files.exists(wt.resolve(".git"))) {
            log.error("verify run {}: no worktree or head to verify (task {}, head '{}')", run.id(), run.taskId(), head);
            return lifecycle.finish(run, RunResult.failed(run.id(), "workspace_failed"));
        }
        String actual = Git.head(wt);
        if (!actual.equals(head)) {
            log.info("verify run {}: worktree is at {}, not {}; nothing to verify", run.id(), actual, head);
            return conclude(run, RunOutcome.Verification.ofStale());
        }

        List<EvidenceGap> gaps = new ArrayList<>();
        List<String> dirty = Git.porcelain(wt);
        if (!dirty.isEmpty()) {
            String listing = tail(String.join("\n", dirty) + "\n");
            evidence.record(run.taskId(), run.id(), head, "custom", STATUS_COMMAND, null, listing, false);
            gaps.add(new EvidenceGap("custom", STATUS_COMMAND, null, listing));
        }

        if (imageGap.isPresent()) {
            // The head's image inputs do not build: nothing can run on the image it asks for. That is the head's
            // gap, which sends the task back for a fix and counts; the commands wait for an image that builds.
            String why = IMAGE_GAP + lastChars(imageGap.get(), Math.max(0, props.outputTailChars() - IMAGE_GAP.length()));
            evidence.record(run.taskId(), run.id(), head, IMAGE_KIND, IMAGE_COMMAND, null, why, false);
            gaps.add(new EvidenceGap(IMAGE_KIND, IMAGE_COMMAND, null, why));
            log.info("verify run {}: the worker image of {} does not build", run.id(), head);
            return conclude(run, new RunOutcome.Verification(false, false, gaps));
        }

        long started = System.nanoTime();
        List<EvidenceProperties.Command> commands;
        try {
            commands = taskCommands.apply(run.taskId());
        } catch (IllegalArgumentException e) {
            throw new BadConvention(e.getMessage());
        }
        long deadline = started + deadline(runsProps.timeout(RunKind.VERIFY),
                commands.stream().map(EvidenceProperties.Command::timeout).toList()).toNanos();
        boolean contained = containers != null && containers.enabled();
        boolean ownClone = contained && !commands.isEmpty();
        boolean inDocker = ownClone && dockerProject != null;
        Path runDir = harnessProps.runRoot().resolve(run.id().toString()).toAbsolutePath();
        Path where = wt;
        DockerEvidence.Started container = null;
        try {
            if (ownClone) {
                // The commands execute what the agent wrote: they get a copy of the head, never the
                // worktree orange runs git in.
                where = cloneOf(run, head, runDir);
                // A big branch takes its time to clone, and the first command's first beat is a heartbeat away.
                if (Boolean.FALSE.equals(lifecycle.renewLease(run))) throw new LeaseLost();
            }
            if (inDocker) {
                container = startDocker(run, where, image, dockerProject);
                if (Boolean.FALSE.equals(lifecycle.renewLease(run))) throw new LeaseLost();
            }
            int n = 0;
            boolean timedOut = false;
            for (EvidenceProperties.Command c : commands) {
                n++;
                if (timedOut) {
                    // The container went with the command that timed out: what came after it is a gap, not run.
                    evidence.record(run.taskId(), run.id(), head, c.kind(), c.command(), null, NOT_RUN, false);
                    gaps.add(new EvidenceGap(c.kind(), c.command(), null, NOT_RUN));
                    continue;
                }
                if (inDocker && n > 1 && lifecycle.taskEnded(run)) throw new TaskEnded();
                Duration budget = Duration.ofNanos(Math.max(0, Math.min(c.timeout().toNanos(), deadline - System.nanoTime())));
                CommandResult r = runCommand(run, where, c.command(), budget,
                        contained && !inDocker ? DockerCommand.runName(run.id()) + "-c" + n : null, image, container);
                boolean passed = r.exitCode() == 0;
                evidence.record(run.taskId(), run.id(), head, c.kind(), c.command(), r.exitCode(), r.outputTail(), passed);
                if (!passed) gaps.add(new EvidenceGap(c.kind(), c.command(), r.exitCode(), r.outputTail()));
                timedOut = inDocker && r.timedOut();
            }
        } finally {
            // The end removes the container, its daemon and its inner store; then nothing holds the clone.
            if (container != null) docker.remove(container);
            if (ownClone) workspaces.discard(run.id(), runDir);
        }
        return conclude(run, new RunOutcome.Verification(false, gaps.isEmpty(), gaps));
    }

    /** {@code <runDir>/workspace}: a clone of the task's branch, which must be at {@code head} like the worktree. */
    private Path cloneOf(Run run, String head, Path runDir) {
        Path clone;
        try {
            clone = workspaces.cloneOf(run.taskId(), runDir);
        } catch (IOException e) {
            throw new IllegalStateException("could not clone the task's branch: " + e.getMessage(), e);
        }
        // Nothing but orange's own git has touched the clone yet.
        String cloned = Git.head(clone);
        if (!cloned.equals(head)) {
            throw new IllegalStateException("the task's branch is at " + cloned + ", but its worktree at " + head);
        }
        return clone;
    }

    /** {@code input.head_sha}, or "" when the run has none. */
    static String inputHead(Run run) {
        if (run.input() == null) return "";
        try {
            return Json.mapper().readTree(run.input().data()).path("head_sha").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private RunResult conclude(Run run, RunOutcome.Verification outcome) {
        runs.recordOutcome(run.id(), outcome.toJsonb());
        return lifecycle.finish(run, new RunResult(run.id(), RunStatus.SUCCEEDED, null, outcome, null, null,
                BigDecimal.ZERO));
    }

    /** @param timedOut the command ran into its timeout and was killed */
    private record CommandResult(int exitCode, String outputTail, boolean timedOut) {
        CommandResult(int exitCode, String outputTail) {
            this(exitCode, outputTail, false);
        }
    }

    /**
     * The run's evidence-docker container on {@code clone}, up and ready. Docker refusing to start it is docker's
     * trouble when docker does not answer, the image's when a project's image is missing; the daemon in it not
     * coming up is {@link DockerDown}.
     */
    private DockerEvidence.Started startDocker(Run run, Path clone, String image, UUID projectId) {
        if (stopping) throw new Interrupted();
        try {
            DockerEvidence.Started s = docker.start(run, clone, image);
            if (watch != null) watch.evidenceDockerPassed(projectId);
            log.info("verify run {}: its evidence container {} is up", run.id(), s.name());
            return s;
        } catch (DockerEvidence.Unavailable e) {
            if (stopping) throw new Interrupted();
            boolean answers = !e.dockerRefused() || containers.answers();
            switch (DockerEvidence.classify(e, answers, image != null)) {
                case CONTAINER_UNAVAILABLE -> throw new NoContainer(e.getMessage());
                case IMAGE_UNAVAILABLE -> throw new ImageUnavailable(e.getMessage());
                default -> throw new DockerDown(e.getMessage());
            }
        }
    }

    /** A session's or a trial's commands in the run's evidence-docker container, started at the first command. */
    private final class InDocker implements SessionChecks.Commands {
        private final Run run;
        private final String image;
        private final UUID projectId;
        private DockerEvidence.Started container;

        InDocker(Run run, String image, UUID projectId) {
            this.run = run;
            this.image = image;
            this.projectId = projectId;
        }

        @Override
        public Result run(Path dir, int n, String command, Duration budget) {
            if (container == null) {
                container = startDocker(run, dir, image, projectId);
                if (Boolean.FALSE.equals(lifecycle.renewLease(run))) throw new LeaseLost();
            }
            CommandResult r = runCommand(run, dir, command, budget, null, image, container);
            return new Result(r.exitCode(), r.outputTail());
        }

        @Override
        public void close() {
            docker.remove(container);
            container = null;
        }
    }

    /**
     * Runs one command to its end, its timeout, or the end of the run's lease.
     *
     * @param container the name of the container the command gets; null = a process on the host, or {@code inDocker}
     * @param image     the container's image: a project's own, or null for the default
     * @param inDocker  the run's evidence-docker container, in which the command is a {@code docker exec}; null = none
     */
    private CommandResult runCommand(Run run, Path dir, String command, Duration timeout, String container,
                                     String image, DockerEvidence.Started inDocker) {
        if (stopping) throw new Interrupted();
        Started s;
        try {
            if (inDocker != null) s = startInDocker(inDocker, command);
            else s = container == null ? startOnHost(dir, command) : startInContainer(run, container, dir, command, image);
        } catch (IOException e) {
            // ContainerUnavailableException included: no docker binary, no daemon, no run network.
            if (inDocker != null) throw new DockerDown("could not start docker exec: " + e.getMessage());
            if (container != null) throw new NoContainer(e.getMessage());
            return new CommandResult(-1, "could not start sh: " + e.getMessage());
        }
        Process p = s.process();
        live.add(s);
        try {
            // So the reaper of the next coordinator can kill it if this one dies mid-command.
            runs.recordPid(run.id(), p.pid());
        } catch (RuntimeException e) {
            log.warn("verify run {}: could not record the command's pid: {}", run.id(), e.getMessage());
        }
        // In a container stdout and stderr are read apart: the nonce is the first line of stderr alone.
        ContainerOutput tail = new ContainerOutput(props.outputTailChars(), s.nonce());
        boolean contained = container != null || inDocker != null;
        Thread[] readers = !contained
                ? new Thread[]{Thread.ofVirtual().start(() -> tail.readStdout(p.getInputStream()))}
                : tail.readBoth(p, "evidence-" + (inDocker != null ? inDocker.name() : container));
        long deadline = System.nanoTime() + timeout.toNanos();
        long nextBeat = System.nanoTime() + runsProps.heartbeat().toNanos();
        boolean killed = false;
        try {
            while (true) {
                long now = System.nanoTime();
                if (now >= deadline) {
                    killed = true;
                    s.kill().run();
                    ContainerOutput.join(readers, DRAIN_MILLIS);
                    return new CommandResult(-1, tail.withNote("[orange: timed out after " + timeout + "]"), true);
                }
                if (now >= nextBeat) {
                    nextBeat = now + runsProps.heartbeat().toNanos();
                    if (Boolean.FALSE.equals(lifecycle.renewLease(run))) {
                        killed = true;
                        s.kill().run();
                        throw new LeaseLost();
                    }
                }
                if (p.waitFor(Math.max(Math.min(deadline, nextBeat) - now, 1_000_000), TimeUnit.NANOSECONDS)) {
                    // Killed by a shutdown: that is no verdict on the work.
                    if (stopping) throw new Interrupted();
                    // Nor is the end of a command whose container the reaper took with the run's lease
                    // (the row was finished first: a database that was away, a laptop that slept).
                    if (contained && Boolean.FALSE.equals(lifecycle.renewLease(run))) throw new LeaseLost();
                    ContainerOutput.join(readers, DRAIN_MILLIS);
                    if (inDocker != null && !tail.nonceSeen()) {
                        // The command may never have started: no verdict on the work, and no row for it.
                        throw new DockerDown(docker.running(inDocker)
                                ? "the command's nonce never appeared (exit " + p.exitValue() + "): "
                                        + dockersReason(tail.text())
                                : inDocker.name() + " is gone");
                    }
                    // docker's own exit code for "the container could not be created or started": the
                    // command never ran. 126 and 127 are also what sh says of the user's own command.
                    if (container != null && DockerCommand.dockerFailed(p.exitValue(), tail.nonceSeen())) {
                        // Docker's own failure; the image's, when docker still answers and the image is a project's.
                        String why = dockersReason(tail.text());
                        if (image != null && containers.answers()) throw new ImageUnavailable(why);
                        throw new NoContainer(why);
                    }
                    return new CommandResult(p.exitValue(), tail.text());
                }
            }
        } catch (InterruptedException e) {
            killed = true;
            s.kill().run();
            Thread.currentThread().interrupt();
            throw new Interrupted();
        } finally {
            if (inDocker != null) {
                // The container is the run's, not the command's: it goes only with a kill (a timeout, a lost lease,
                // a shutdown), and at the run's end.
                if (killed || stopping) removeAgain(p, inDocker.name());
            } else if (container != null && (killed || stopping)) {
                // A kill can arrive while the daemon is still creating the container: once more, now that the client is gone.
                removeAgain(p, container);
            } else if (container != null) {
                // The client's end is not the container's (a client that was killed, or lost its daemon):
                // nothing may still run in the clone when it is deleted.
                containers.remove(container);
            }
            live.remove(s);
        }
    }

    /** A command that was started, and how to stop it with everything it started. */
    private record Started(Process process, Runnable kill, String nonce) {}

    private Started startOnHost(Path dir, String command) throws IOException {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", command).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(ClaudeCodeCommand.passThrough(hostEnv.get(), harnessProps.claudeCode().passEnv()));
        Process p = pb.start();
        p.getOutputStream().close();
        return new Started(p, () -> kill(p), null);
    }

    /**
     * The command in a container that holds {@code dir} and nothing else of the host: none of
     * orange's environment, not even the allowlisted part. The process is the docker client.
     */
    private Started startInContainer(Run run, String name, Path dir, String command, String image) throws IOException {
        String nonce = Nonce.fresh();
        ContainerSpec spec = new ContainerSpec(name,
                DockerCommand.labels(run.id(), run.kind().dbValue(), runsProps.workerId()), dir,
                List.of(new ContainerSpec.Mount(dir, false)), Map.of("HOME", containers.settings().home()), Map.of(),
                true, List.of("sh", "-c", command), image, containers.settings().limits("verify"), nonce, false);
        Process p = containers.command(spec).start();
        p.getOutputStream().close();
        return new Started(p, () -> {
            containers.remove(name);
            kill(p);
        }, nonce);
    }

    /**
     * The command by {@code docker exec} in the run's evidence-docker container. {@code docker exec} cannot stop
     * what it started: a kill removes the container.
     */
    private Started startInDocker(DockerEvidence.Started in, String command) throws IOException {
        String nonce = Nonce.fresh();
        Process p = docker.execProcess(in, command, nonce).start();
        p.getOutputStream().close();
        return new Started(p, () -> {
            docker.remove(in);
            kill(p);
        }, nonce);
    }

    private void removeAgain(Process client, String container) {
        boolean interrupted = Thread.interrupted();
        try {
            client.waitFor(CLIENT_EXIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        containers.remove(container);
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /** docker's reason: its last line that is not the pointer to its own help, which comes after. */
    private static String dockersReason(String output) {
        return output.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("Run 'docker "))
                .reduce((a, b) -> b).orElse("");
    }

    private String tail(String text) {
        return lastChars(text, props.outputTailChars());
    }

    private static String lastChars(String text, int max) {
        return text.length() <= max ? text : text.substring(text.length() - max);
    }

    private static final class LeaseLost extends RuntimeException {
        LeaseLost() {
            super(null, null, false, false);
        }
    }

    private static final class Interrupted extends RuntimeException {
        Interrupted() {
            super(null, null, false, false);
        }
    }

    /** The run's evidence-docker container did not come up, went away, or ran a command that never started. */
    private static final class DockerDown extends RuntimeException {
        DockerDown(String why) {
            super(why, null, false, false);
        }
    }

    /** The task ended (a cancel) between two commands of an evidence-docker run. */
    private static final class TaskEnded extends RuntimeException {
        TaskEnded() {
            super(null, null, false, false);
        }
    }

    /** Docker could not start the project's image, while docker itself answers. */
    private static final class ImageUnavailable extends RuntimeException {
        ImageUnavailable(String why) {
            super(why, null, false, false);
        }
    }

    /** Docker could not run a command's container; the message is docker's reason. */
    private static final class NoContainer extends RuntimeException {
        NoContainer(String why) {
            super(why, null, false, false);
        }
    }

    /** A project's {@code evidence} convention that is not a list of commands. */
    private static final class BadConvention extends RuntimeException {
        BadConvention(String message) {
            super(message, null, false, false);
        }
    }
}
