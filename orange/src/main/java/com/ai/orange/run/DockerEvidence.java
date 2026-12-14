package com.ai.orange.run;

import com.ai.orange.harness.container.ContainerOutput;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Evidence with a Docker daemon of its own (R5 spec §7.2): one sysbox container per run of the project's docker
 * variant, {@code --user 0} (root of its own user namespace), no capability dropped, never {@code --privileged},
 * never the socket, the run's clone its one mount and read-only, labelled with the run so the reaper finds it.
 * orange's entrypoint starts {@code dockerd} in it, copies the clone to {@code /work} as the agent and says it is
 * ready; each command is then a {@code docker exec} as the agent, with exactly {@link #execArgs}'s environment.
 * The commands of a run share {@code /work}, as they share the clone elsewhere; the container's end takes its
 * inner store with it.
 */
public final class DockerEvidence {

    /** How long the container gets to say it is ready and its daemon to answer. */
    public static final Duration READY = Duration.ofSeconds(90);
    /** Where the entrypoint copies the clone; every command's working directory. */
    public static final String WORK = "/work";
    /** What the entrypoint writes once the daemon is up and {@code /work} holds the clone. */
    public static final String READY_MARKER = "/run/orange/ready";
    public static final String DOCKER_HOST = "unix:///var/run/docker.sock";
    /** The command the container itself runs, as the agent, until it is removed. */
    static final List<String> IDLE = List.of("sleep", "infinity");
    /** For {@code docker run -d}, {@code docker exec … test} and the like. */
    private static final Duration SHORT = Duration.ofSeconds(30);
    private static final long POLL_MILLIS = 1_000;
    private static final int OUTPUT_TAIL = 64 * 1024;

    private final ContainerRuntime containers;
    private final String workerId;

    public DockerEvidence(ContainerRuntime containers, String workerId) {
        this.containers = containers;
        this.workerId = workerId;
    }

    /** A container that is up: its daemon answers and {@code /work} holds the clone. */
    public record Started(String name, UUID runId) {}

    /**
     * The container did not come up: its daemon did not answer within {@link #READY}, or it died.
     * {@code dockerRefused} when {@code docker run} itself failed (no such image, docker away), so the caller can
     * tell docker's or the image's trouble from the daemon's.
     */
    public static final class Unavailable extends RuntimeException {
        private final boolean dockerRefused;

        public Unavailable(String why, boolean dockerRefused) {
            super(why, null, false, false);
            this.dockerRefused = dockerRefused;
        }

        public boolean dockerRefused() {
            return dockerRefused;
        }
    }

    /** What one command did: its exit code (-1 at the timeout), its output's end, and whether the nonce came first. */
    public record CommandResult(int exitCode, String output, boolean nonceSeen) {}

    /**
     * Starts the run's container on {@code clone} and waits until it is ready: the entrypoint's marker, then
     * {@code docker version} as the agent, within {@link #READY}. A container that does not come up is removed.
     *
     * @param tag the project's docker variant; null = {@code orange.runner.container.image}
     * @throws Unavailable when it did not come up
     */
    public Started start(Run run, Path clone, String tag) {
        ContainerSpec spec = spec(run.id(), run.kind().dbValue(), DockerCommand.runName(run.id()) + "-docker", clone,
                tag, containers.settings().limits("evidence-docker"), containers.settings(), containers.user(),
                workerId);
        return start(spec, READY);
    }

    /** Starts {@code spec} detached and waits up to {@code ready} for it, as {@link #start(Run, Path, String)}. */
    public Started start(ContainerSpec spec, Duration ready) {
        long deadline = System.nanoTime() + ready.toNanos();
        List<String> argv = startArgv(spec, containers.settings());
        ContainerRuntime.Result run = containers.call(argv.subList(containers.settings().docker().size(), argv.size()),
                SHORT);
        if (run.exitCode() != 0) {
            containers.remove(spec.name());
            throw new Unavailable("docker could not start " + spec.name() + ": " + lastLine(run.output()), true);
        }
        Started s = new Started(spec.name(), runOf(spec));
        try {
            awaitMarker(s, deadline, ready);
            CommandResult version = exec(s, "docker version", Duration.ofNanos(Math.max(0, deadline - System.nanoTime())),
                    null);
            if (version.exitCode() != 0) {
                throw new Unavailable("the daemon in " + s.name() + " does not answer the agent: "
                        + lastLine(version.output()), false);
            }
            return s;
        } catch (RuntimeException e) {
            remove(s);
            throw e instanceof Unavailable u ? u : new Unavailable(e.toString(), false);
        }
    }

    private void awaitMarker(Started s, long deadline, Duration ready) {
        while (true) {
            ContainerRuntime.Result test = containers.call(List.of("exec", s.name(), "test", "-f", READY_MARKER), SHORT);
            if (test.exitCode() == 0) return;
            // 125 or 126 from docker exec itself: the container is gone or not running any more.
            ContainerRuntime.Result running = containers.call(
                    List.of("inspect", "--format", "{{.State.Running}}", s.name()), SHORT);
            if (running.exitCode() != 0 || !running.output().strip().startsWith("true")) {
                throw new Unavailable(s.name() + " ended before it was ready: " + logs(s), false);
            }
            if (System.nanoTime() >= deadline) {
                throw new Unavailable(s.name() + " was not ready within " + ready.toSeconds() + "s: " + logs(s), false);
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable("interrupted while " + s.name() + " came up", false);
            }
        }
    }

    /** The end of the container's own output (the entrypoint says why the daemon did not come up). */
    private String logs(Started s) {
        return lastLine(containers.call(List.of("logs", "--tail", "20", s.name()), SHORT).output());
    }

    /**
     * Runs {@code command} in the container as the agent ({@code sh -c} in {@code /work}) to its end or its
     * timeout. At the timeout the container is removed: {@code docker exec} cannot stop what it started.
     *
     * @param nonce the command's nonce; null = none
     */
    public CommandResult exec(Started s, String command, Duration timeout, String nonce) {
        Process p;
        try {
            p = execProcess(s, command, nonce).start();
        } catch (IOException e) {
            return new CommandResult(-1, "could not start docker exec: " + e.getMessage(), false);
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            // already closed
        }
        ContainerOutput out = new ContainerOutput(OUTPUT_TAIL, nonce);
        Thread[] readers = out.readBoth(p, "docker-exec-" + s.name());
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                remove(s);
                p.destroyForcibly();
                ContainerOutput.join(readers, 1_000);
                return new CommandResult(-1, out.withNote("[orange: timed out after " + timeout + "]"), out.nonceSeen());
            }
            ContainerOutput.join(readers, 10_000);
        } catch (InterruptedException e) {
            remove(s);
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return new CommandResult(-1, out.text(), out.nonceSeen());
        }
        return new CommandResult(p.exitValue(), out.text(), out.nonceSeen());
    }

    /** The {@code docker exec} client of {@code command}, not started; its exit code is the command's. */
    public ProcessBuilder execProcess(Started s, String command, String nonce) {
        return containers.client(execArgs(s.name(), containers.user(), containers.settings().home(), nonce, command));
    }

    /** Whether the container is still there and running ({@code docker inspect}). */
    public boolean running(Started s) {
        ContainerRuntime.Result r = containers.call(List.of("inspect", "--format", "{{.State.Running}}", s.name()),
                SHORT);
        return r.exitCode() == 0 && r.output().strip().startsWith("true");
    }

    /** {@code docker rm -f}: the container, its daemon and its inner store. Never throws. */
    public void remove(Started s) {
        if (s != null) containers.remove(s.name());
    }

    // ─────────────────────────── pure ───────────────────────────

    /**
     * The container of a run: the docker variant (or the default image), orange's entrypoint as root with
     * {@code ORANGE_DOCKERD=1}, the agent's {@code uid:gid}, the mirror when there is one, and the clone, its only
     * mount, read-only.
     *
     * @param clone the run's clone; null = no mount and nothing to copy (the smoke check)
     */
    public static ContainerSpec spec(UUID runId, String kind, String name, Path clone, String tag,
                                     ContainerSpec.Limits limits, RunnerProperties.Container settings, String user,
                                     String workerId) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ORANGE_DOCKERD", "1");
        env.put("ORANGE_AGENT", user);
        if (!settings.mirror().isEmpty()) env.put("ORANGE_MIRROR", settings.mirror());
        if (clone != null) env.put("ORANGE_WORK_FROM", clone.toString());
        List<ContainerSpec.Mount> mounts = clone == null ? List.of() : List.of(new ContainerSpec.Mount(clone, true));
        return new ContainerSpec(name, DockerCommand.labels(runId, kind, workerId), Path.of("/"), mounts, env, Map.of(),
                true, IDLE, tag, limits, null, true);
    }

    /** {@code docker run -d} of {@code spec} under sysbox, with orange's entrypoint. */
    public static List<String> startArgv(ContainerSpec spec, RunnerProperties.Container settings) {
        return DockerCommand.runSystem(spec, settings, DockerCommand.ENTRY, true);
    }

    /**
     * {@code docker exec} of {@code command} (without the docker command itself): as the agent, in {@link #WORK},
     * with exactly {@code DOCKER_HOST}, {@code TESTCONTAINERS_HOST_OVERRIDE}, {@code TESTCONTAINERS_RYUK_DISABLED},
     * {@code HOME} and {@code ORANGE_NONCE}, through orange's entrypoint. Nothing of orange's environment.
     */
    static List<String> execArgs(String name, String user, String home, String nonce, String command) {
        List<String> a = new ArrayList<>(List.of("exec", "-u", user, "-w", WORK,
                "-e", "DOCKER_HOST=" + DOCKER_HOST,
                "-e", "TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1",
                "-e", "TESTCONTAINERS_RYUK_DISABLED=true",
                "-e", "HOME=" + home));
        if (nonce != null) {
            a.add("-e");
            a.add(DockerCommand.NONCE_ENV + "=" + nonce);
        }
        a.addAll(List.of(name, DockerCommand.ENTRY, "sh", "-c", command));
        return a;
    }

    /** The full argv of {@link #execArgs}, the docker command in front: for the test that reads it. */
    static List<String> execArgv(RunnerProperties.Container settings, String name, String user, String nonce,
                                 String command) {
        List<String> a = new ArrayList<>(settings.docker());
        a.addAll(execArgs(name, user, settings.home(), nonce, command));
        return a;
    }

    private static UUID runOf(ContainerSpec spec) {
        String id = spec.labels().get(DockerCommand.LABEL_RUN);
        return id == null ? null : UUID.fromString(id);
    }

    private static String lastLine(String output) {
        if (output == null) return "";
        return output.lines().map(String::strip).filter(l -> !l.isEmpty()).reduce((a, b) -> b).orElse("");
    }
}
