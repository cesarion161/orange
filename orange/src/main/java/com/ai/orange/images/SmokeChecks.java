package com.ai.orange.images;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.ContainerUnavailableException;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.Nonce;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What a freshly built image must do before any run gets it (spec §6.3). The plain checks run like an agent:
 * no network, the agent's uid, no capabilities, orange's entrypoint. Each check is a container of its own,
 * labelled with the build's run, and a failure is named {@code smoke: <check>}.
 */
public final class SmokeChecks {

    static final Duration TIMEOUT = Duration.ofMinutes(1);
    /** The note on an image whose docker check the host builder cannot run. */
    public static final String DOCKER_SKIPPED = "smoke: docker skipped (host builder)";
    /** The note on a docker-variant image built under sysbox while its docker check does not exist yet. */
    public static final String DOCKER_NOT_CHECKED = "smoke: docker not checked";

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
     * The docker variant's check. Under the host builder there is no sysbox to run it in: it is not run, and
     * the image's notes say so ({@link #DOCKER_SKIPPED}); the check under sysbox is not built yet either.
     *
     * @return the failure; empty when it passed or was not run
     */
    public Optional<String> docker(String tag) {
        return Optional.empty();
    }

    /** Whether {@link #docker} is skipped here: the image's notes then say {@link #DOCKER_SKIPPED}. */
    public boolean dockerSkipped() {
        return hostBuilder;
    }

    private ContainerRuntime.Result run(String tag, String... command) throws ContainerUnavailableException {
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
        String output = r.output() == null ? "" : r.output().strip();
        if (output.length() > 2000) output = output.substring(output.length() - 2000);
        return Optional.of("smoke: " + check + " (exit " + r.exitCode() + (r.nonceSeen() ? "" : ", orange's entrypoint never ran")
                + ")" + (output.isEmpty() ? "" : "\n" + output));
    }
}
