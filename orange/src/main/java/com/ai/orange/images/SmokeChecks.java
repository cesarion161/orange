package com.ai.orange.images;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.ContainerUnavailableException;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.Nonce;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.run.DockerEvidence;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What a freshly built image must do before any run gets it (spec §6.3). The plain checks run like an agent:
 * no network, the agent's uid, no capabilities, orange's entrypoint. Each check is a container of its own,
 * labelled with the build's run, and a failure is named {@code smoke: <check>}.
 */
public final class SmokeChecks {

    private static final Logger log = LoggerFactory.getLogger(SmokeChecks.class);
    static final Duration TIMEOUT = Duration.ofMinutes(1);
    /** The note on an image whose docker check the host builder cannot run. */
    public static final String DOCKER_SKIPPED = "smoke: docker skipped (host builder)";
    /** How long the docker variant's daemon gets to come up. */
    static final Duration DOCKER_READY = Duration.ofSeconds(60);

    private final ContainerRuntime containers;
    private final String claudeVersion;
    private final boolean hostBuilder;
    private final UUID runId;
    private final String workerId;
    private int n;

    /**
     * @param claudeVersion the pinned Claude Code version the image must report
     * @param hostBuilder   whether images are built on the host ({@code orange.images.builder=host})
     * @param runId         the build's run, whose label every check's container carries
     */
    public SmokeChecks(ContainerRuntime containers, String claudeVersion, boolean hostBuilder, UUID runId,
                       String workerId) {
        this.containers = containers;
        this.claudeVersion = claudeVersion;
        this.hostBuilder = hostBuilder;
        this.runId = runId;
        this.workerId = workerId;
    }

    /**
     * The plain checks: {@code sh -c 'exit 7'} returns 7 and {@code sh -c true} 0, the pinned {@code claude}
     * answers its version, {@code git init} and {@code git commit} work in a temporary directory, {@code id -u}
     * is orange's uid and {@code $HOME} is writable.
     *
     * @return the first failure; empty when all passed
     * @throws ContainerUnavailableException when docker cannot start a container at all
     */
    public Optional<String> plain(String tag) throws ContainerUnavailableException {
        ContainerRuntime.Result seven = run(tag, "sh", "-c", "exit 7");
        if (!seven.nonceSeen() || seven.exitCode() != 7) return failed("exit 7", seven);
        ContainerRuntime.Result zero = run(tag, "sh", "-c", "true");
        if (!zero.nonceSeen() || zero.exitCode() != 0) return failed("exit 0", zero);
        ContainerRuntime.Result claude = run(tag, DockerCommand.CLAUDE, "--version");
        String[] words = claude.output().strip().split("\\s+", 2);
        if (claude.exitCode() != 0 || !words[0].equals(claudeVersion)) return failed("claude", claude);
        ContainerRuntime.Result git = run(tag, "sh", "-c", "d=$(mktemp -d) && cd \"$d\" && git init -q"
                + " && git -c user.name=orange -c user.email=orange@localhost commit -q --allow-empty -m smoke");
        if (git.exitCode() != 0) return failed("git", git);
        ContainerRuntime.Result id = run(tag, "id", "-u");
        String uid = containers.user().split(":", 2)[0];
        if (id.exitCode() != 0 || !id.output().strip().equals(uid)) return failed("uid", id);
        ContainerRuntime.Result home = run(tag, "sh", "-c",
                "f=\"$HOME/.orange-smoke-$$\" && : > \"$f\" && rm \"$f\"");
        if (home.exitCode() != 0) return failed("home", home);
        return Optional.empty();
    }

    /**
     * The docker variant's check, as an evidence-docker run uses the image: under sysbox, {@code --user 0},
     * orange's entrypoint brings {@code dockerd} up within 60 seconds; then, as the agent, {@code docker version}
     * reaches the server and {@code sh -c 'exit 7'} returns 7. Under the host builder there is no sysbox to run it
     * in: it is not run, and the image's notes say so ({@link #DOCKER_SKIPPED}).
     *
     * @return the failure; empty when it passed or was not run
     * @throws ContainerUnavailableException when docker refuses to start the container at all
     */
    public Optional<String> docker(String tag) throws ContainerUnavailableException {
        if (hostBuilder) return Optional.empty();
        DockerEvidence d = new DockerEvidence(containers, workerId);
        DockerEvidence.Started s;
        try {
            s = d.start(dockerSpec(runId, tag, containers.settings(), containers.user(), workerId), DOCKER_READY);
        } catch (DockerEvidence.Unavailable e) {
            // docker refusing the image it has just loaded is docker's trouble (sysbox, the daemon), not the image's.
            if (e.dockerRefused()) throw new ContainerUnavailableException(e.getMessage());
            return Optional.of("smoke: docker (" + e.getMessage() + ")");
        }
        try {
            DockerEvidence.CommandResult version = d.exec(s, "docker version", TIMEOUT, Nonce.fresh());
            if (!version.nonceSeen() || version.exitCode() != 0 || !version.output().contains("Server")) {
                return failed("docker version", version.exitCode(), version.nonceSeen(), version.output());
            }
            DockerEvidence.CommandResult buildx = d.exec(s, "docker buildx version", TIMEOUT, Nonce.fresh());
            if (!buildx.nonceSeen() || buildx.exitCode() != 0) {
                return failed("docker buildx version", buildx.exitCode(), buildx.nonceSeen(), buildx.output());
            }
            DockerEvidence.CommandResult seven = d.exec(s, "exit 7", TIMEOUT, Nonce.fresh());
            if (!seven.nonceSeen() || seven.exitCode() != 7) {
                return failed("docker exit 7", seven.exitCode(), seven.nonceSeen(), seven.output());
            }
            return Optional.empty();
        } finally {
            d.remove(s);
        }
    }

    /** The docker check's container: the image under sysbox as an evidence run starts it, with no clone. */
    static ContainerSpec dockerSpec(UUID runId, String tag, RunnerProperties.Container settings, String user,
                                    String workerId) {
        return DockerEvidence.spec(runId, "smoke", DockerCommand.runName(runId) + "-smoke-docker", null, tag,
                settings.limits("smoke"), settings, user, workerId);
    }

    /** Whether {@link #docker} is skipped here: the image's notes then say {@link #DOCKER_SKIPPED}. */
    public boolean dockerSkipped() {
        return hostBuilder;
    }

    /**
     * One check in a container of its own. A container that docker, which answers, failed to start is tried once
     * more: such a start can fail once for no reason of the image (runc could not make a mountpoint), and a failed
     * check is for good. An image that cannot start fails the second time too.
     */
    private ContainerRuntime.Result run(String tag, String... command) throws ContainerUnavailableException {
        ContainerRuntime.Result r = start(tag, command);
        if (!DockerCommand.dockerFailed(r.exitCode(), r.nonceSeen())) return r;
        log.warn("docker could not start a smoke check of {} (exit {}); trying once more: {}", tag, r.exitCode(),
                DockerEvidence.reason(r.output()));
        return start(tag, command);
    }

    private ContainerRuntime.Result start(String tag, String... command) throws ContainerUnavailableException {
        n++;
        ContainerSpec spec = new ContainerSpec(DockerCommand.runName(runId) + "-smoke" + n,
                DockerCommand.labels(runId, "smoke", workerId), Path.of("/tmp"), List.of(),
                Map.of("HOME", containers.settings().home()), Map.of(), false, List.of(command), tag,
                containers.settings().limits("smoke"), Nonce.fresh(), false);
        ContainerRuntime.Result r = containers.run(spec, TIMEOUT);
        // docker's own failure while docker itself is away says nothing about the image.
        if (DockerCommand.dockerFailed(r.exitCode(), r.nonceSeen()) && !containers.answers()) {
            throw new ContainerUnavailableException("docker does not answer: " + r.output().strip());
        }
        return r;
    }

    private static Optional<String> failed(String check, ContainerRuntime.Result r) {
        return failed(check, r.exitCode(), r.nonceSeen(), r.output());
    }

    private static Optional<String> failed(String check, int exitCode, boolean nonceSeen, String out) {
        String output = out == null ? "" : out.strip();
        if (output.length() > 2000) output = output.substring(output.length() - 2000);
        return Optional.of("smoke: " + check + " (exit " + exitCode + (nonceSeen ? "" : ", orange's entrypoint never ran")
                + ")" + (output.isEmpty() ? "" : "\n" + output));
    }
}
