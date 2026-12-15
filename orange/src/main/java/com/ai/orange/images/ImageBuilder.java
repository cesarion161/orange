package com.ai.orange.images;

import com.ai.orange.evidence.EvidenceProperties;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerUnavailableException;
import com.ai.orange.images.BuildBackend.BuildArgs;
import com.ai.orange.images.BuildBackend.BuildResult;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.json.Json;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunEventRepository;
import com.ai.orange.run.RunExecutor;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunLifecycle;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunSecrets;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.RepoUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes {@code image_build} runs (spec §6.4): orange's own code, not an agent. The run clones the head it
 * was queued for from the project's mirror, derives the image's inputs there again, builds them
 * ({@link BuildBackend}) and runs the smoke checks ({@link SmokeChecks}) on the result.
 *
 * <p>It owns its image record at every end of its run: {@code ready} when the image passed, {@code retrying}
 * or {@code failed} by {@link BuildFailures} when it did not, and {@code retrying} when the run was cancelled,
 * timed out, lost its lease or orange stopped, with none of its containers left.
 */
@Component
public class ImageBuilder implements RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(ImageBuilder.class);

    /** Ahead of evidence trials (50) and task work. */
    public static final int PRIORITY = 40;
    public static final String ROLE = "image_build";
    /** The run event every line of the builder's log becomes. */
    public static final String BUILD_LOG = "build_log";
    /** The lines of the log an image record keeps. */
    static final int LOG_TAIL_LINES = 40;
    /** The mirror ref the build's head is cloned from, while it is. */
    static final String REF_PREFIX = "refs/orange/images/";
    private static final int MAX_LINE = 2000;
    private static final Duration STOP_GRACE = Duration.ofSeconds(60);
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(20);
    private static final Pattern BASE_DIGEST = Pattern.compile("FROM \\S+?@(sha256:[0-9a-f]{64})");

    private final WorkerImageRepository images;
    private final RunRepository runs;
    private final RunEventRepository runEvents;
    private final RunSecrets secrets;
    private final RunLifecycle lifecycle;
    private final RunsProperties runsProps;
    private final HarnessProperties harness;
    private final ContainerRuntime containers;
    private final RunWorkspaces workspaces;
    private final Mirrors mirrors;
    private final RepoRepository repos;
    private final WorkConventions work;
    private final ImagesProperties props;
    private final TransactionTemplate tx;
    private final BuildBackend backend;
    private final Map<UUID, Active> active = new ConcurrentHashMap<>();
    private volatile Layer layer;
    private volatile boolean stopping;

    public ImageBuilder(WorkerImageRepository images, RunRepository runs, RunEventRepository runEvents,
                        RunSecrets secrets, RunLifecycle lifecycle, RunsProperties runsProps, HarnessProperties harness,
                        ContainerRuntime containers, RunWorkspaces workspaces, Mirrors mirrors, RepoRepository repos,
                        WorkConventions work, ImagesProperties props, PlatformTransactionManager txManager) {
        this.images = images;
        this.runs = runs;
        this.runEvents = runEvents;
        this.secrets = secrets;
        this.lifecycle = lifecycle;
        this.runsProps = runsProps;
        this.harness = harness;
        this.containers = containers;
        this.workspaces = workspaces;
        this.mirrors = mirrors;
        this.repos = repos;
        this.work = work;
        this.props = props;
        this.tx = new TransactionTemplate(txManager);
        this.backend = hostBuilder()
                ? new BuildBackend.HostBackend(containers, harness.runRoot())
                : new BuildBackend.SysboxBackend(containers, runsProps.workerId(), harness.runRoot());
    }

    @Override
    public Set<RunKind> kinds() {
        return EnumSet.of(RunKind.IMAGE_BUILD);
    }

    private boolean hostBuilder() {
        return "host".equalsIgnoreCase(props.builder());
    }

    /** orange's layer as every project image gets it: the same for whoever computes an image's inputs. */
    public Layer layer() {
        Layer l = layer;
        if (l == null) {
            l = new Layer(Layer.load(props.layer(), "worker/entry"), props.claudeVersion(),
                    containers.settings().dockerStaticVersion(), containers.settings().dockerStaticSha256(),
                    containers.settings().buildxVersion(), containers.settings().buildxSha256(),
                    containers.user());
            layer = l;
        }
        return l;
    }

    // ─────────────────────────── queueing ───────────────────────────

    /**
     * Queues the build of {@code image} from {@code headSha} of the project's repo: an {@code image_build} run
     * without a task (a candidate's task is in its input), and the record {@code building} under it.
     *
     * @return the run's id; null when the image is not to be built (it is ready or failed, or a run of it is
     *         queued or running already)
     */
    public UUID queue(UUID projectId, UUID taskIdOrNull, String headSha, WorkerImage image) {
        ObjectNode input = Json.mapper().createObjectNode().put("project_id", projectId.toString());
        if (taskIdOrNull != null) input.put("task_id", taskIdOrNull.toString());
        input.put("head_sha", headSha).put("hash", image.inputsHash()).put("variant", image.variant().dbValue())
                .put("image_id", image.id().toString());
        UUID runId = tx.execute(s -> {
            Run run = runs.queueDetached(RunKind.IMAGE_BUILD, ROLE, PRIORITY, JSONB.valueOf(input.toString()));
            if (!images.startBuild(image.id(), run.id())) {
                s.setRollbackOnly();
                return null;
            }
            return run.id();
        });
        if (runId != null) log.info("image build of {} queued from {} (run {})", image.tag(), shortSha(headSha), runId);
        return runId;
    }

    /**
     * Stops the build of {@code runId} if this coordinator is running it: its containers go, its run ends
     * {@code cancelled} and its image waits for another try.
     *
     * @return false when it is not running here
     */
    public boolean cancel(UUID runId) {
        Active a = active.get(runId);
        if (a == null) return false;
        log.info("cancelling image build run {}", runId);
        a.stop("cancelled");
        return true;
    }

    /** Stopping orange stops its builds; their images wait for another try. */
    @PreDestroy
    public void shutdown() {
        stopping = true;
        if (active.isEmpty()) return;
        log.warn("stopping: stopping {} image build(s)", active.size());
        active.values().forEach(a -> a.stop("coordinator_restart"));
        long deadline = System.nanoTime() + SHUTDOWN_GRACE.toNanos();
        while (!active.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ─────────────────────────── executing ───────────────────────────

    /** What the run was queued with. */
    record Input(UUID projectId, UUID taskId, String headSha, String hash, Variant variant, UUID imageId) {
        static Input of(Run run) {
            try {
                JsonNode n = Json.mapper().readTree(run.input().data());
                String task = n.path("task_id").asText("");
                return new Input(UUID.fromString(n.path("project_id").asText()),
                        task.isBlank() ? null : UUID.fromString(task), n.path("head_sha").asText(""),
                        n.path("hash").asText(""), Variant.fromDb(n.path("variant").asText()),
                        UUID.fromString(n.path("image_id").asText()));
            } catch (Exception e) {
                throw new IllegalArgumentException("not an image build's input: " + e.getMessage(), e);
            }
        }
    }

    /** How one attempt went. */
    sealed interface Attempt {}

    record Ready(String baseDigest) implements Attempt {}

    /** The inputs at the head are not the record's: another record is built instead (F2). */
    record Changed(String note) implements Attempt {}

    /** The build itself failed: its log decides transient or not. */
    record Failed(String log) implements Attempt {}

    /** The inputs are refused, or the built image failed a smoke check: deterministic whatever the log says. */
    record Refused(String log) implements Attempt {}

    /** Nothing about the image: the repo, docker or orange. Tried again later. */
    record Unavailable(String reason, String why) implements Attempt {}

    record Stopped() implements Attempt {}

    /** A build in progress, and how to stop it. */
    private static final class Active {
        volatile Thread worker;
        volatile String stopReason;
        volatile Attempt attempt;

        synchronized void stop(String reason) {
            if (stopReason == null) stopReason = reason;
            Thread w = worker;
            if (w != null) w.interrupt();
        }
    }

    @Override
    public RunResult execute(Run run) {
        if (Boolean.FALSE.equals(lifecycle.renewLease(run))) {
            log.warn("image build run {} is no longer this worker's to run; skipping it", run.id());
            return lifecycle.fromRow(run.id());
        }
        Input in;
        try {
            in = Input.of(run);
        } catch (IllegalArgumentException e) {
            log.error("image build run {}: {}", run.id(), e.getMessage());
            return finish(run, RunStatus.FAILED, "bad_input");
        }
        WorkerImage image = images.findById(in.imageId()).orElse(null);
        if (image == null || !WorkerImage.BUILDING.equals(image.status()) || !run.id().equals(image.runId())) {
            log.info("image build run {}: its image {} is not this run's to build any more", run.id(), in.imageId());
            return finish(run, RunStatus.CANCELLED, "cancelled");
        }
        if (stopping) {
            giveBack(run, image, "the coordinator stopped before the build");
            return finish(run, RunStatus.FAILED, "coordinator_restart");
        }
        boolean unknownBefore = WorkerImage.UNKNOWN.equals(image.failureKind());
        AtomicInteger seq = new AtomicInteger();
        Active a = new Active();
        active.put(run.id(), a);
        try {
            synchronized (a) {
                a.worker = Thread.ofVirtual().name("image-build-" + run.id()).unstarted(() -> {
                    try {
                        a.attempt = attempt(run, in, image, seq);
                    } catch (RuntimeException e) {
                        log.error("image build run {} failed: {}", run.id(), e.toString(), e);
                        a.attempt = new Failed("orange: the build failed: " + e.getMessage());
                    }
                });
                if (a.stopReason == null) a.worker.start();
            }
            if (a.worker.isAlive()) supervise(run, a);
        } finally {
            active.remove(run.id());
        }
        // Whatever ended the build, none of its containers is left.
        if (containers.enabled()) containers.removeByRun(run.id());
        return conclude(run, image, unknownBefore, a);
    }

    /** Waits for the build, renewing the lease; stops it at the timeout, a lost lease or orange's stop. */
    private void supervise(Run run, Active a) {
        long deadline = System.nanoTime() + timeout().toNanos();
        long beat = runsProps.heartbeat().toNanos();
        try {
            while (true) {
                long wait = Math.max(1_000_000L, Math.min(beat, deadline - System.nanoTime()));
                if (a.worker.join(Duration.ofNanos(wait))) return;
                if (a.stopReason != null) break;
                if (System.nanoTime() >= deadline) a.stop("timeout");
                else if (stopping) a.stop("coordinator_restart");
                else if (Boolean.FALSE.equals(lifecycle.renewLease(run))) a.stop("lease_lost");
                if (a.stopReason != null) break;
            }
            if (!a.worker.join(STOP_GRACE)) log.warn("image build run {}: the build did not stop within {}", run.id(), STOP_GRACE);
        } catch (InterruptedException e) {
            a.stop("coordinator_restart");
            Thread.currentThread().interrupt();
        }
    }

    private RunResult conclude(Run run, WorkerImage image, boolean unknownBefore, Active a) {
        Attempt attempt = a.attempt;
        String stop = a.stopReason;
        if (attempt instanceof Ready r) {
            if (images.ready(image.id(), run.id(), r.baseDigest())) {
                log.info("image build run {}: {} is ready", run.id(), image.tag());
            } else {
                notOwn(run, image, "ready");
            }
            return finish(run, RunStatus.SUCCEEDED, null);
        }
        if (attempt instanceof Changed c) {
            log.info("image build run {}: {}", run.id(), c.note());
            return finish(run, RunStatus.SUCCEEDED, null);
        }
        if ("timeout".equals(stop)) {
            // A build that outlasts its time says something about its inputs: an attempt, by the transient schedule.
            attemptFailed(run, image, BuildFailures.Kind.TRANSIENT, false, "orange: the build did not finish within "
                    + timeout());
            return finish(run, RunStatus.FAILED, "timeout");
        }
        if (stop != null || attempt == null || attempt instanceof Stopped) {
            String reason = stop != null ? stop : "coordinator_restart";
            giveBack(run, image, "the build was stopped (" + reason + ")");
            if ("lease_lost".equals(reason)) return lifecycle.fromRow(run.id());
            return finish(run, "cancelled".equals(reason) ? RunStatus.CANCELLED : RunStatus.FAILED, reason);
        }
        if (attempt instanceof Unavailable u && "repo_unavailable".equals(u.reason())) {
            // A repo that stays away (deleted, a revoked token) must reach a person: an attempt, transient.
            attemptFailed(run, image, BuildFailures.Kind.TRANSIENT, false, "orange: " + u.why());
            return finish(run, RunStatus.FAILED, u.reason());
        }
        if (attempt instanceof Unavailable u) {
            giveBack(run, image, u.why());
            return finish(run, RunStatus.FAILED, u.reason());
        }
        if (attempt instanceof Refused f) {
            if (images.failed(image.id(), run.id(), WorkerImage.DETERMINISTIC, lastLines(f.log(), LOG_TAIL_LINES))) {
                log.warn("image build run {}: {} failed (deterministic)", run.id(), image.tag());
            } else {
                notOwn(run, image, "failed");
            }
            return finish(run, RunStatus.FAILED, "image_build_failed");
        }
        Failed f = (Failed) attempt;
        attemptFailed(run, image, BuildFailures.classify(f.log(), unknownBefore), unknownBefore, f.log());
        return finish(run, RunStatus.FAILED, "image_build_failed");
    }

    /** A failed attempt of the image: {@code retrying} or {@code failed} by {@link BuildFailures#next}. */
    private void attemptFailed(Run run, WorkerImage image, BuildFailures.Kind kind, boolean unknownBefore, String text) {
        BuildFailures.Next next = BuildFailures.next(image.attempts(), kind, unknownBefore);
        String tail = lastLines(text, LOG_TAIL_LINES);
        if (WorkerImage.FAILED.equals(next.status())) {
            String recorded = kind == BuildFailures.Kind.TRANSIENT ? WorkerImage.TRANSIENT : WorkerImage.DETERMINISTIC;
            if (images.failed(image.id(), run.id(), recorded, tail)) {
                log.warn("image build run {}: {} failed ({}, attempt {})", run.id(), image.tag(), recorded,
                        image.attempts());
            } else {
                notOwn(run, image, "failed");
            }
        } else {
            String recorded = kind == BuildFailures.Kind.UNKNOWN ? WorkerImage.UNKNOWN : WorkerImage.TRANSIENT;
            if (images.retrying(image.id(), run.id(), OffsetDateTime.now().plus(next.retryAfter()), recorded, tail)) {
                log.warn("image build run {}: {} failed ({}), trying again in {}", run.id(), image.tag(),
                        recorded, next.retryAfter());
            } else {
                notOwn(run, image, "retrying");
            }
        }
    }

    /**
     * The run ended without an attempt of the image (a stop, or orange's repo or docker): {@code retrying} after
     * the first wait, the attempt given back, the last failure's kind and log kept. Never {@code failed}.
     */
    private void giveBack(Run run, WorkerImage image, String why) {
        log.warn("image build run {}: {}; {} waits for another try", run.id(), why, image.tag());
        if (!images.giveBack(image.id(), run.id(), OffsetDateTime.now().plus(BuildFailures.RETRIES.getFirst()))) {
            notOwn(run, image, "retrying");
        }
    }

    /** The image was removed or is built by another run meanwhile: this run's end changes nothing of it. */
    private static void notOwn(Run run, WorkerImage image, String would) {
        log.info("image build run {}: {} is no longer building under this run; not marking it {}", run.id(),
                image.tag(), would);
    }

    private Duration timeout() {
        return runsProps.timeout(RunKind.IMAGE_BUILD);
    }

    private RunResult finish(Run run, RunStatus status, String reason) {
        return lifecycle.finish(run, new RunResult(run.id(), status, reason, null, null, null, BigDecimal.ZERO));
    }

    /** One attempt, on the build's own thread: clone, derive, build, check. */
    private Attempt attempt(Run run, Input in, WorkerImage image, AtomicInteger seq) {
        if (!containers.enabled()) {
            return new Unavailable("not_contained", "orange is not in container mode: project images are not built");
        }
        Path runDir = harness.runRoot().resolve(run.id().toString()).toAbsolutePath();
        try {
            Path clone = cloneHead(run, in, runDir);
            Detection d = ImageDetector.detect(clone, work.workerImage(in.projectId()).orElse(null),
                    evidenceCommands(in.projectId()));
            ImageInputs.Inputs inputs = ImageInputs.of(clone, d, image.variant(), layer());
            if (inputs.refusal().isPresent()) return new Refused("inputs: " + inputs.refusal().get());
            if (!inputs.hash().equals(image.inputsHash())) return changed(run, in, image, d, inputs, seq);
            line(run, seq, "orange: building " + image.tag() + " (" + source(d) + ") from " + shortSha(in.headSha()));
            BuildResult built;
            try (InputStream context = context(inputs, run.id())) {
                built = backend.build(run, context, image.tag(), args(d), l -> line(run, seq, l));
            }
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            // An archive orange refused to load is the build's own doing: failed for good.
            if (!built.ok()) return built.refused() ? new Refused(built.logTail()) : new Failed(built.logTail());
            line(run, seq, "orange: built " + image.tag() + "; running the smoke checks");
            SmokeChecks smoke = new SmokeChecks(containers, props.claudeVersion(), hostBuilder(), run.id(),
                    runsProps.workerId());
            Optional<String> bad = smoke.plain(image.tag());
            if (bad.isEmpty() && image.variant() == Variant.DOCKER) {
                if (smoke.dockerSkipped()) images.addNote(image.id(), SmokeChecks.DOCKER_SKIPPED);
                else bad = smoke.docker(image.tag());
            }
            if (Thread.currentThread().isInterrupted() || bad.isPresent()) {
                // Nothing may start from an image that did not pass its checks.
                boolean stopped = Thread.interrupted();
                removeImage(image.tag());
                if (stopped) return new Stopped();
                line(run, seq, bad.get());
                // A failed check is the image's, whatever network noise its successful build logged.
                return new Refused(tail(built.logTail(), bad.get()));
            }
            line(run, seq, "orange: " + image.tag() + " passed the smoke checks");
            return new Ready(baseDigest(built.logTail()));
        } catch (InterruptedException e) {
            return new Stopped();
        } catch (ContainerUnavailableException e) {
            return new Unavailable("container_unavailable", "docker could not run the build: " + e.getMessage());
        } catch (RepoUnavailableException | GitException e) {
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            return new Unavailable("repo_unavailable", e.getMessage());
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            // The clone or the context: orange's own trouble, not the image's.
            return new Unavailable("workspace_unavailable", "the build's workspace failed: " + e.getMessage());
        } finally {
            // The clone is orange's: only orange's git wrote it, and no container ever held it.
            workspaces.discard(run.id(), runDir);
            try {
                Files.deleteIfExists(runDir);
            } catch (IOException ignored) {
                // not empty: left for RunRetention
            }
        }
    }

    /** The head, cloned from the project's mirror into the run's directory by orange's own git. */
    private Path cloneHead(Run run, Input in, Path runDir) throws IOException {
        Repo repo = repos.ofProject(in.projectId()).stream().findFirst()
                .orElseThrow(() -> new RepoUnavailableException("the project has no repo", null));
        Path mirror;
        try {
            mirror = mirrors.ensure(repo.key());
            if (!hasCommit(mirror, in.headSha())) mirrors.fetch(repo.key());
        } catch (GitException e) {
            throw new RepoUnavailableException("could not fetch " + repo.key() + ": " + e.getMessage(), e);
        }
        if (in.headSha().isBlank() || !hasCommit(mirror, in.headSha())) {
            throw new RepoUnavailableException(repo.key() + " has no commit " + in.headSha(), null);
        }
        String ref = REF_PREFIX + run.id();
        Git.run(mirror, Git.QUICK, "update-ref", ref, in.headSha());
        try {
            return workspaces.cloneRef(mirror, ref, runDir);
        } finally {
            Git.exitCode(mirror, Git.QUICK, "update-ref", "-d", ref);
        }
    }

    private static boolean hasCommit(Path mirror, String sha) {
        return !sha.isBlank() && Git.exitCode(mirror, Git.QUICK, "cat-file", "-e", sha + "^{commit}") == 0;
    }

    /** The inputs moved under the queued build: that record is retired and the new inputs' is built instead. */
    private Attempt changed(Run run, Input in, WorkerImage image, Detection d, ImageInputs.Inputs inputs,
                            AtomicInteger seq) {
        String tag = inputs.tag(in.projectId(), image.variant());
        WorkerImage fresh = tx.execute(s -> {
            // Only while the image is still this run's to build: otherwise it was removed or rebuilt meanwhile.
            if (!images.markRemoved(image.id(), run.id())) return null;
            return images.ensure(in.projectId(), in.taskId(), inputs.hash(), image.variant(), tag, source(d),
                    baseRef(d), in.headSha(), d.notes());
        });
        if (fresh == null) {
            String note = "orange: the inputs at " + shortSha(in.headSha()) + " changed, but " + image.tag()
                    + " is no longer this run's to build";
            line(run, seq, note);
            return new Changed(note);
        }
        // Not when those inputs failed for good, or are being built already.
        UUID next = queue(in.projectId(), in.taskId(), in.headSha(), fresh);
        String note = "orange: the inputs at " + shortSha(in.headSha()) + " are not the ones queued ("
                + image.inputsHash().substring(0, Math.min(16, image.inputsHash().length())) + "); "
                + (next != null ? "building " + tag + " instead (run " + next + ")" : tag + " is not built again");
        line(run, seq, note);
        return new Changed(note);
    }

    /** The project's evidence commands, which tell the detector where its build files are; none when broken. */
    List<String> evidenceCommands(UUID projectId) {
        try {
            return work.evidence(projectId, null).stream().map(EvidenceProperties.Command::command).toList();
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    /** The devcontainer's build arguments for its own build; orange's pins and the agent's uid:gid for orange's. */
    private BuildArgs args(Detection d) {
        String[] uidGid = containers.user().split(":", 2);
        return new BuildArgs(d.buildArgs(), Map.of("CLAUDE_CODE_VERSION", props.claudeVersion(),
                "AGENT_UID", uidGid[0], "AGENT_GID", uidGid.length > 1 ? uidGid[1] : uidGid[0]));
    }

    static String source(Detection d) {
        return d.source().name().toLowerCase(java.util.Locale.ROOT);
    }

    /** What a record says it was built on: the image, a devcontainer build's Dockerfile, or the default. */
    static String baseRef(Detection d) {
        if (d.baseRef() != null) return d.baseRef();
        if (d.dockerfile() != null) return "build: " + d.dockerfile().getFileName();
        return ImageInputs.DEFAULT_BASE;
    }

    /** {@code build_log {"line": …}}, redacted like every run event. */
    private void line(Run run, AtomicInteger seq, String text) {
        String redacted = secrets.redact(run.id(), text);
        if (redacted.length() > MAX_LINE) redacted = redacted.substring(0, MAX_LINE - 1) + "…";
        ObjectNode payload = Json.mapper().createObjectNode().put("line", redacted);
        try {
            runEvents.append(run.id(), seq.incrementAndGet(), BUILD_LOG, JSONB.valueOf(payload.toString()));
        } catch (RuntimeException e) {
            log.debug("image build run {}: could not store a log line: {}", run.id(), e.toString());
        }
    }

    private void removeImage(String tag) {
        try {
            Process p = containers.client(List.of("image", "rm", "--force", tag)).redirectErrorStream(true).start();
            p.getOutputStream().close();
            p.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            p.waitFor();
        } catch (IOException e) {
            log.warn("could not remove the image {}: {}", tag, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String baseDigest(String log) {
        Matcher m = BASE_DIGEST.matcher(log == null ? "" : log);
        return m.find() ? m.group(1) : null;
    }

    /** The end of the build's log, then the failed check whole: at most {@link #LOG_TAIL_LINES} lines. */
    static String tail(String buildLog, String failure) {
        List<String> check = failure.strip().lines().limit(LOG_TAIL_LINES).toList();
        String before = lastLines(buildLog, LOG_TAIL_LINES - check.size());
        return (before.isEmpty() ? "" : before + "\n") + String.join("\n", check);
    }

    static String lastLines(String text, int n) {
        if (text == null) return "";
        if (n <= 0) return "";
        List<String> lines = text.strip().lines().toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - n), lines.size()));
    }

    private static String shortSha(String sha) {
        return sha == null || sha.length() < 8 ? String.valueOf(sha) : sha.substring(0, 8);
    }

    /**
     * The context as a stream, written on a thread of its own. A context that cannot be written whole never
     * ends normally: the reader gets an error, never a shorter archive.
     */
    static InputStream context(ImageInputs.Inputs inputs, UUID runId) throws IOException {
        return context(inputs::writeContext, runId);
    }

    /** Something that writes a context. */
    interface ContextWriter {
        void write(java.io.OutputStream out) throws IOException;
    }

    static InputStream context(ContextWriter writer, UUID runId) throws IOException {
        ContextPipe in = new ContextPipe();
        PipedOutputStream out = new PipedOutputStream(in);
        Thread.ofVirtual().name("image-context-" + runId).start(() -> {
            try {
                writer.write(out);
            } catch (IOException | RuntimeException e) {
                // The failure first: a reader woken by the close below must see it, not an end.
                in.fail(e);
            }
            try {
                out.close();
            } catch (IOException ignored) {
                // the reader has gone
            }
        });
        return in;
    }

    /** A pipe whose reader learns why its writer stopped. */
    private static final class ContextPipe extends PipedInputStream {
        private volatile Exception failure;

        ContextPipe() {
            super(64 * 1024);
        }

        void fail(Exception e) {
            failure = e;
        }

        private void check() throws IOException {
            Exception f = failure;
            if (f != null) throw new IOException("the context could not be written: " + f.getMessage(), f);
        }

        @Override
        public synchronized int read() throws IOException {
            check();
            try {
                int b = super.read();
                check();
                return b;
            } catch (IOException e) {
                check();
                throw e;
            }
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) throws IOException {
            check();
            try {
                int n = super.read(b, off, len);
                check();
                return n;
            } catch (IOException e) {
                check();
                throw e;
            }
        }
    }
}
