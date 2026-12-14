package com.ai.orange.deploy;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.ContainerUnavailableException;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.Nonce;
import com.ai.orange.json.Json;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunExecutor;
import com.ai.orange.run.RunImages;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunLifecycle;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.RepoUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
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
 * The build of a deploy (R7 spec §5.4): the step that takes a {@code building} deploy on, and the executor of its
 * {@code deploy_build} run, orange's own code. In container mode only: the head is cloned from the project's mirror
 * under the run's directory ({@link RunWorkspaces#cloneRef}), one container of the project's worker image runs
 * {@code ./gradlew --no-daemon bootJar -x test} in its {@code orange/} directory with the network on and
 * {@code orange.deploy.build-memory} as its {@code --memory} (counted in the memory budget like every run's), and a
 * second container without network copies {@code orange/build/libs/orange-*.jar} (not the {@code -plain} one) out as
 * one file, as the export container does for a coding run's bundle. orange never runs git in the clone after the
 * build container had it; it only deletes it. The one file is copied into {@code orange.deploy.releases-dir}, checked
 * ({@link JarCheck}) and kept as {@code <head>.jar}.
 *
 * <p>When the run ends (its post-run step, or the sweep for a run that ended without it): the jar is there and
 * passes its check → {@code built} with its path, its SHA-256 and the run; the build failed → {@code build_failed}
 * and one normal {@code deploy_failed} item with the end of its output. A build that only stopped
 * ({@link DeployEvidence#STOPPED}) is queued again, up to {@link DeployEvidence#MAX_VERIFIES} runs, as a deploy's
 * verify is. Only the deploy's newest build decides. Then the deploys are taken on ({@link DeployService#advance}).
 */
@Component
public class DeployBuilder implements DeployStep, RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(DeployBuilder.class);

    /** The key of a build run's input that names the deploy. */
    public static final String INPUT_KEY = DeployEvidence.INPUT_KEY;
    static final String ROLE = "deploy_build";
    /** Below task work (100): a deploy waits for the work it would interrupt. */
    static final int PRIORITY = 200;
    /** The Gradle project in orange's repo. */
    static final String GRADLE_DIR = "orange";
    static final List<String> COMMAND = List.of("./gradlew", "--no-daemon", "bootJar", "-x", "test");
    static final String CONTAINER_ONLY = "container mode only: orange builds its jar in a container, never on the host";
    /** The export's directory, as {@link RunWorkspaces} names it, so that its discard (and the reaper's) finds it. */
    static final String EXPORT = "export";
    private static final String EXPORTED = "orange.jar";
    private static final Duration EXPORT_TIMEOUT = Duration.ofMinutes(2);
    /** Where a deploy's head is kept in the mirror while it is cloned. */
    static final String REF_PREFIX = "refs/orange/deploy-builds/";
    static final int TAIL_LINES = 40;
    /**
     * Runs in the clone (read-only) without network: {@code $1} = the file to write. 5: no boot jar; 6: more than
     * one; 7: it could not be copied. A link is never followed.
     */
    private static final String EXPORT_SCRIPT = """
            found=
            for f in orange/build/libs/orange-*.jar; do
              case "$f" in *-plain.jar) continue ;; esac
              if [ -f "$f" ] && [ ! -L "$f" ]; then
                [ -z "$found" ] || exit 6
                found=$f
              fi
            done
            [ -n "$found" ] || exit 5
            cat -- "$found" > "$1" || exit 7
            """;
    private static final Map<Integer, String> EXPORT_EXITS = Map.of(
            5, "the build left no orange-*.jar in orange/build/libs",
            6, "the build left more than one orange-*.jar in orange/build/libs",
            7, "the jar could not be copied out of the build");
    private static final Duration STOP_GRACE = Duration.ofSeconds(60);

    private final DeployRepository deploys;
    private final DeployProperties props;
    private final ProjectService projectService;
    private final ProjectRepository projects;
    private final RepoRepository repos;
    private final Mirrors mirrors;
    private final RunRepository runs;
    private final RunLifecycle lifecycle;
    private final RunsProperties runsProps;
    private final HarnessProperties harness;
    private final ContainerRuntime containers;
    private final RunWorkspaces workspaces;
    private final RunImages images;
    private final AttentionService attention;
    private final ObjectProvider<DeployService> service;
    private final TransactionTemplate tx;

    public DeployBuilder(DeployRepository deploys, DeployProperties props, ProjectService projectService,
                         ProjectRepository projects, RepoRepository repos, Mirrors mirrors, RunRepository runs,
                         RunLifecycle lifecycle, RunsProperties runsProps, HarnessProperties harness,
                         ContainerRuntime containers, RunWorkspaces workspaces, RunImages images,
                         AttentionService attention, ObjectProvider<DeployService> service,
                         PlatformTransactionManager txManager) {
        this.deploys = deploys;
        this.props = props;
        this.projectService = projectService;
        this.projects = projects;
        this.repos = repos;
        this.mirrors = mirrors;
        this.runs = runs;
        this.lifecycle = lifecycle;
        this.runsProps = runsProps;
        this.harness = harness;
        this.containers = containers;
        this.workspaces = workspaces;
        this.images = images;
        this.attention = attention;
        this.service = service;
        this.tx = new TransactionTemplate(txManager);
    }

    // ─────────────────────────── the step ───────────────────────────

    @Override
    public String from() {
        return Deploy.BUILDING;
    }

    /**
     * Queues the deploy's build and leaves it {@code building} until the run ends. In process mode, or with no GitHub
     * repo to build from: {@code build_failed} with its item.
     */
    @Override
    public Optional<String> start(Deploy d) {
        if (!containers.enabled()) return Optional.of(failNow(d, CONTAINER_ONLY));
        Repo repo = projectService.githubRepos(d.projectId()).stream().findFirst().orElse(null);
        if (repo == null) return Optional.of(failNow(d, "the project has no GitHub repo to build from"));
        Run run = queue(d, repo.id());
        log.info("deploy {}: building {} in run {}", d.id(), DeployText.shortSha(d.headSha()), run.id());
        return Optional.empty();
    }

    @Override
    public String failedStatus() {
        return Deploy.BUILD_FAILED;
    }

    private Run queue(Deploy d, UUID repoId) {
        var input = Json.mapper().createObjectNode().put(INPUT_KEY, d.id().toString())
                .put("project_id", d.projectId().toString()).put("repo_id", repoId.toString())
                .put("head_sha", d.headSha());
        return runs.queueDetached(RunKind.DEPLOY_BUILD, ROLE, PRIORITY, JSONB.valueOf(input.toString()));
    }

    private String failNow(Deploy d, String why) {
        deploys.note(d.id(), oneLine(why));
        fileItem(d, why, null);
        log.info("deploy {}: {}", d.id(), why);
        return Deploy.BUILD_FAILED;
    }

    private void fileItem(Deploy d, String why, String output) {
        String name = projects.findById(d.projectId()).map(Project::name).orElse("orange");
        attention.raise(AttentionItem.DEPLOY_FAILED, AttentionItem.DEPLOY_FAILED + ":" + d.id(), AttentionItem.NORMAL,
                d.projectId(), null, DeployText.buildFailedTitle(name, d.headSha()),
                DeployText.buildFailedBody(name, d.headSha(), why, output));
    }

    // ─────────────────────────── the run ───────────────────────────

    @Override
    public Set<RunKind> kinds() {
        return EnumSet.of(RunKind.DEPLOY_BUILD);
    }

    /** What the run was queued with. */
    record Input(UUID deployId, UUID projectId, UUID repoId, String headSha) {
        static Input of(Run run) {
            try {
                JsonNode n = Json.mapper().readTree(run.input().data());
                String head = n.path("head_sha").asText("");
                if (!head.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IllegalArgumentException("no head");
                return new Input(UUID.fromString(n.path(INPUT_KEY).asText()),
                        UUID.fromString(n.path("project_id").asText()), UUID.fromString(n.path("repo_id").asText()),
                        head);
            } catch (Exception e) {
                throw new IllegalArgumentException("not a deploy build's input: " + e.getMessage(), e);
            }
        }
    }

    /** How one build went. */
    sealed interface Attempt {}

    /** The jar is checked and kept at {@code jar}. */
    record Built(Path jar) implements Attempt {}

    /** The build failed, or what it left is refused: the deploy's end. */
    record Failed(String why, String output) implements Attempt {}

    /** Nothing about the head: the repo, docker or the image. Tried again, up to the cap. */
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
            log.warn("deploy build run {} is no longer this worker's to run; skipping it", run.id());
            return lifecycle.fromRow(run.id());
        }
        Input in;
        try {
            in = Input.of(run);
        } catch (IllegalArgumentException e) {
            log.error("deploy build run {}: {}", run.id(), e.getMessage());
            return finish(run, RunStatus.FAILED, "bad_input", null);
        }
        Deploy d = deploys.findById(in.deployId()).orElse(null);
        if (d == null || !Deploy.BUILDING.equals(d.status())) {
            log.info("deploy build run {}: its deploy is no longer building; nothing to build", run.id());
            return finish(run, RunStatus.CANCELLED, "cancelled", null);
        }
        if (!containers.enabled()) return finish(run, RunStatus.FAILED, "not_contained", CONTAINER_ONLY);
        Active a = new Active();
        long deadline = System.nanoTime() + runsProps.timeout(RunKind.DEPLOY_BUILD).toNanos();
        synchronized (a) {
            a.worker = Thread.ofVirtual().name("deploy-build-" + run.id()).unstarted(() -> {
                try {
                    a.attempt = attempt(run, in, deadline);
                } catch (RuntimeException e) {
                    log.error("deploy build run {} failed: {}", run.id(), e.toString(), e);
                    a.attempt = new Unavailable("workspace_unavailable", "orange: the build failed: " + e.getMessage());
                }
            });
            a.worker.start();
        }
        supervise(run, a, deadline);
        // Whatever ended the build, none of its containers is left.
        containers.removeByRun(run.id());
        return conclude(run, a);
    }

    /** Waits for the build, renewing the lease; stops it at the timeout or a lost lease. */
    private void supervise(Run run, Active a, long deadline) {
        long beat = runsProps.heartbeat().toNanos();
        try {
            while (true) {
                long wait = Math.max(1_000_000L, Math.min(beat, deadline - System.nanoTime()));
                if (a.worker.join(Duration.ofNanos(wait))) return;
                if (System.nanoTime() >= deadline) a.stop("timeout");
                else if (Boolean.FALSE.equals(lifecycle.renewLease(run))) a.stop("lease_lost");
                if (a.stopReason != null) break;
            }
            if (!a.worker.join(STOP_GRACE)) log.warn("deploy build run {}: the build did not stop within {}", run.id(), STOP_GRACE);
        } catch (InterruptedException e) {
            a.stop("coordinator_restart");
            Thread.currentThread().interrupt();
        }
    }

    private RunResult conclude(Run run, Active a) {
        Attempt attempt = a.attempt;
        String stop = a.stopReason;
        if (attempt instanceof Built) return finish(run, RunStatus.SUCCEEDED, null, null);
        if ("timeout".equals(stop)) {
            return finish(run, RunStatus.FAILED, "timeout", "the build did not finish within "
                    + runsProps.timeout(RunKind.DEPLOY_BUILD).toMinutes() + " minutes");
        }
        if ("lease_lost".equals(stop)) return lifecycle.fromRow(run.id());
        if (stop != null || attempt == null || attempt instanceof Stopped) {
            return finish(run, RunStatus.FAILED, stop != null ? stop : "coordinator_restart", null);
        }
        if (attempt instanceof Unavailable u) {
            log.warn("deploy build run {}: {}", run.id(), u.why());
            return finish(run, RunStatus.FAILED, u.reason(), u.why());
        }
        Failed f = (Failed) attempt;
        String text = f.output() == null || f.output().isBlank() ? f.why() : f.why() + "\n" + f.output();
        return finish(run, RunStatus.FAILED, "deploy_build_failed", text);
    }

    /**
     * The run's end, with what it said in {@code resultText}: for a failed build orange's words on its first line,
     * then the end of the build's output.
     */
    private RunResult finish(Run run, RunStatus status, String reason, String text) {
        return lifecycle.finish(run, new RunResult(run.id(), status, reason, null, null, text, BigDecimal.ZERO));
    }

    /** One build, on its own thread: clone, build, export, check, keep. */
    private Attempt attempt(Run run, Input in, long deadline) {
        Path runDir = harness.runRoot().resolve(run.id().toString()).toAbsolutePath();
        String image = null;
        try {
            Path clone = cloneHead(run, in, runDir);
            if (!Files.isDirectory(clone.resolve(GRADLE_DIR), LinkOption.NOFOLLOW_LINKS)) {
                return new Failed("the repo has no " + GRADLE_DIR + "/ directory to build", null);
            }
            image = images.imageFor(run);
            ContainerSpec build = new ContainerSpec(DockerCommand.runName(run.id()) + "-build",
                    DockerCommand.labels(run.id(), RunKind.DEPLOY_BUILD.dbValue(), runsProps.workerId()),
                    clone.resolve(GRADLE_DIR), List.of(new ContainerSpec.Mount(clone, false)),
                    Map.of("HOME", containers.settings().home()), Map.of(), true, COMMAND, image,
                    new ContainerSpec.Limits(props.buildMemory(), containers.settings().limits("verify").cpus()), Nonce.fresh(), false);
            Duration left = Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
            ContainerRuntime.Result built = containers.run(build, left);
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            if (DockerCommand.dockerFailed(built.exitCode(), built.nonceSeen())) {
                return unavailable(run, image, "docker could not run the build (exit " + built.exitCode() + "): "
                        + lastLines(built.output(), 3));
            }
            if (built.exitCode() == -1 && System.nanoTime() >= deadline) {
                return new Failed("the build did not finish within "
                        + runsProps.timeout(RunKind.DEPLOY_BUILD).toMinutes() + " minutes", lastLines(built.output(), TAIL_LINES));
            }
            if (built.exitCode() != 0) {
                return new Failed("the build exited " + built.exitCode(), lastLines(built.output(), TAIL_LINES));
            }
            Path export = runDir.resolve(EXPORT);
            Files.createDirectories(export);
            Path out = export.resolve(EXPORTED);
            // Without network, the clone read-only: nothing but the copy of one file.
            ContainerRuntime.Result exported = containers.run(new ContainerSpec(
                    DockerCommand.runName(run.id()) + "-export",
                    DockerCommand.labels(run.id(), "export", runsProps.workerId()), clone,
                    List.of(new ContainerSpec.Mount(clone, true), new ContainerSpec.Mount(export, false)),
                    Map.of("HOME", containers.settings().home()), Map.of(), false,
                    List.of("sh", "-c", EXPORT_SCRIPT, "export", out.toString()), image,
                    containers.settings().limits("export"), Nonce.fresh(), false), EXPORT_TIMEOUT);
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            if (DockerCommand.dockerFailed(exported.exitCode(), exported.nonceSeen())) {
                return unavailable(run, image, "docker could not run the export (exit " + exported.exitCode() + "): "
                        + lastLines(exported.output(), 3));
            }
            if (exported.exitCode() != 0) {
                return new Failed(EXPORT_EXITS.getOrDefault(exported.exitCode(),
                        "the jar could not be exported (exit " + exported.exitCode() + ")"),
                        lastLines(exported.output(), TAIL_LINES));
            }
            return keep(out, in.headSha());
        } catch (ContainerUnavailableException e) {
            return new Unavailable("container_unavailable", "docker could not run the build: " + e.getMessage());
        } catch (RepoUnavailableException | GitException e) {
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            return new Unavailable("repo_unavailable", e.getMessage());
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) return new Stopped();
            return new Unavailable("workspace_unavailable", "the build's workspace failed: " + e.getMessage());
        } finally {
            // Only deleted, once none of the run's containers is left: orange runs no git in what they wrote.
            workspaces.discard(run.id(), runDir);
            try {
                Files.deleteIfExists(runDir);
            } catch (IOException ignored) {
                // not empty: left for RunRetention
            }
        }
    }

    /** Docker could not start the build: the project's image is to be built again when docker itself answers. */
    private Attempt unavailable(Run run, String image, String why) {
        if (image != null && containers.answers()) {
            images.unavailable(run, image);
            return new Unavailable("image_unavailable", why);
        }
        return new Unavailable("container_unavailable", why);
    }

    /** The head, cloned from the project's mirror into the run's directory by orange's own git. */
    private Path cloneHead(Run run, Input in, Path runDir) throws IOException {
        Repo repo = repos.findById(in.repoId())
                .orElseThrow(() -> new RepoUnavailableException("the deploy's repo is gone", null));
        Path mirror;
        try {
            mirror = mirrors.ensure(repo.key());
            if (!hasCommit(mirror, in.headSha())) mirrors.fetch(repo.key());
        } catch (GitException e) {
            throw new RepoUnavailableException("could not fetch " + repo.key() + ": " + e.getMessage(), e);
        }
        if (!hasCommit(mirror, in.headSha())) {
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
        return Git.exitCode(mirror, Git.QUICK, "cat-file", "-e", sha + "^{commit}") == 0;
    }

    /**
     * The exported file, copied (never through a link, at most {@link JarCheck#MAX_BYTES} and one byte) next to its
     * place in the releases directory, checked there and moved into place: the bytes checked are the bytes kept.
     */
    private Attempt keep(Path exported, String head) throws IOException {
        if (!Files.isRegularFile(exported, LinkOption.NOFOLLOW_LINKS)) {
            return new Failed("the export left no jar file", null);
        }
        Path releases = Path.of(props.releasesDir()).toAbsolutePath();
        Files.createDirectories(releases);
        Path part = releases.resolve(head + ".jar.part");
        Path jar = releases.resolve(head + ".jar");
        try {
            try (InputStream from = Files.newInputStream(exported, LinkOption.NOFOLLOW_LINKS);
                 OutputStream to = Files.newOutputStream(part, StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                // One byte over the limit is enough for the check to refuse it.
                from.transferTo(new Capped(to, JarCheck.MAX_BYTES + 1));
            }
            Optional<String> refused = JarCheck.check(part);
            if (refused.isPresent()) return new Failed("the jar it built is refused: " + refused.get(), null);
            Files.move(part, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return new Built(jar);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Writes at most {@code max} bytes; the rest is dropped. */
    private static final class Capped extends OutputStream {
        private final OutputStream out;
        private long left;

        Capped(OutputStream out, long max) {
            this.out = out;
            this.left = max;
        }

        @Override
        public void write(int b) throws IOException {
            if (left-- > 0) out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int n = (int) Math.min(len, Math.max(0, left));
            if (n > 0) out.write(b, off, n);
            left -= len;
        }
    }

    // ─────────────────────────── its end ───────────────────────────

    /** The deploy a {@code deploy_build} run is for; null for any other run. */
    static UUID deployOf(Run run) {
        if (run.kind() != RunKind.DEPLOY_BUILD || run.input() == null) return null;
        try {
            String id = Json.mapper().readTree(run.input().data()).path(INPUT_KEY).asText("");
            return id.isBlank() ? null : UUID.fromString(id);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The build run's post-run step: {@code built} with its jar, or {@code build_failed} with its item; a build that
     * only stopped is queued again. Only the deploy's newest build decides. Then the deploys are taken on.
     */
    public void after(Run run, RunResult result) {
        UUID deployId = deployOf(run);
        if (deployId == null) return;
        Deploy before = deploys.findById(deployId).orElse(null);
        if (before == null) return;
        // The jar is read outside the deploy's lock: hashing 300 MB takes a while.
        Path jar = Path.of(props.releasesDir()).toAbsolutePath().resolve(before.headSha() + ".jar");
        String refused = null;
        String sha = null;
        if (result.status() == RunStatus.SUCCEEDED && result.reason() == null) {
            refused = JarCheck.check(jar).orElse(null);
            if (refused == null) sha = JarCheck.sha256(jar);
        }
        String jarRefused = refused;
        String jarSha = sha;
        Boolean moved = tx.execute(s -> {
            deploys.lockAll();
            Deploy d = deploys.lock(deployId).orElse(null);
            if (d == null || !Deploy.BUILDING.equals(d.status())) return false;
            List<Run> its = runs.findDetached(RunKind.DEPLOY_BUILD, INPUT_KEY, deployId);
            if (!its.isEmpty() && !its.getFirst().id().equals(run.id())) {
                log.info("deploy {}: build run {} is not its newest; ignoring how it ended", d.id(), run.id());
                return false;
            }
            if (result.status() == RunStatus.SUCCEEDED && result.reason() == null) {
                if (jarSha != null) {
                    deploys.built(d.id(), jar.toString(), jarSha, run.id());
                    log.info("deploy {}: built {} ({})", d.id(), jar, jarSha);
                    return true;
                }
                return fail(d, "the jar it built is refused: " + jarRefused, null);
            }
            String reason = result.reason() == null ? "no_result" : result.reason();
            if (DeployEvidence.STOPPED.contains(reason)) {
                int tries = its.size();
                if (tries < DeployEvidence.MAX_VERIFIES) {
                    Run again = queue(d, repoOf(run));
                    deploys.note(d.id(), "its build stopped (" + reason + "); building again in run " + again.id());
                    log.info("deploy {}: build run {} stopped ({}); queued {}", d.id(), run.id(), reason, again.id());
                    return false;
                }
                return fail(d, "its build stopped " + tries + " times, the last time with " + reason, null);
            }
            String text = result.resultText();
            if ("deploy_build_failed".equals(reason) && text != null && !text.isBlank()) {
                List<String> lines = text.strip().lines().toList();
                return fail(d, lines.getFirst(), String.join("\n", lines.subList(1, lines.size())));
            }
            String why = text != null && !text.isBlank() ? text.strip().lines().findFirst().orElse(reason)
                    : "its build could not run (" + reason + ")";
            return fail(d, why, null);
        });
        if (Boolean.TRUE.equals(moved)) takeOn(deployId);
    }

    /** {@code build_failed} with the note and the deploy's item; in the caller's transaction. */
    private boolean fail(Deploy d, String why, String output) {
        String note = "build failed: " + why;
        deploys.move(d.id(), Deploy.BUILDING, Deploy.BUILD_FAILED, oneLine(note));
        fileItem(d, why, output);
        log.info("deploy {}: {}", d.id(), note);
        return true;
    }

    /** The deploy itself (now built, a later step's), then the approved ones that waited for it. */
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
        try {
            return UUID.fromString(Json.mapper().readTree(run.input().data()).path("repo_id").asText());
        } catch (Exception e) {
            throw new IllegalStateException("deploy build run " + run.id() + " names no repo", e);
        }
    }

    // ─────────────────────────── the sweep ───────────────────────────

    @Scheduled(fixedDelayString = "${orange.deploy.poll:2m}", initialDelayString = "${orange.deploy.poll:2m}")
    void tick() {
        if (!props.enabled()) return;
        sweep();
    }

    /**
     * A deploy in {@code building} with no build gets one (the evidence step can leave it there without a step after
     * it); one whose newest build ended without its post-run step (the reaper, a previous instance) is decided from
     * that run, as its step would have. Never throws.
     */
    public void sweep() {
        for (Deploy d : deploys.inStatus(List.of(Deploy.BUILDING))) {
            try {
                Run run = runs.findDetached(RunKind.DEPLOY_BUILD, INPUT_KEY, d.id()).stream().findFirst().orElse(null);
                if (run == null) {
                    service.getObject().advance(d.id());
                    continue;
                }
                if (run.status() == RunStatus.QUEUED || run.status() == RunStatus.RUNNING) continue;
                String reason = run.status() == RunStatus.SUCCEEDED ? null
                        : run.error() == null ? "no_result" : run.error();
                after(run, new RunResult(run.id(), run.status(), reason, null, null, null, BigDecimal.ZERO));
            } catch (RuntimeException e) {
                log.warn("deploy {}: could not look at its build: {}", d.id(), e.toString());
            }
        }
    }

    static String lastLines(String text, int n) {
        if (text == null || n <= 0) return "";
        List<String> lines = text.strip().lines().toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - n), lines.size()));
    }

    /** A note on one line, as shown ({@link DeployText#visible}). */
    private static String oneLine(String s) {
        if (s == null) return "";
        return DeployText.visible(s.replaceAll("\\s+", " ").strip());
    }
}
