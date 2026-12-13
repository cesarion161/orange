package com.ai.orange.images;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.ContainerUnavailableException;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.run.Run;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where a project image is built (spec §6.4): {@link SysboxBackend} in a sysbox builder container with a
 * daemon of its own, whose {@code docker save} the host's {@code docker load} reads, or {@link HostBackend}
 * on the host's own daemon (tests and development).
 *
 * <p>Both build {@code Dockerfile.base} against {@code base/} when the context has it (tagged
 * {@link ImageInputs#BASE_STAGE_TAG}, which orange's {@code Dockerfile} starts {@code FROM}), then
 * {@code Dockerfile} against {@code fragment/}, without a cache. Interrupting the calling thread stops the
 * build: nothing it started is left running.
 */
public interface BuildBackend {

    /**
     * @param ok      whether the image is now in the host's Docker under its tag
     * @param logTail the last lines of the build's log
     */
    record BuildResult(boolean ok, String logTail) {}

    /**
     * The build arguments of each build: the devcontainer's for {@code Dockerfile.base}, orange's own (its pins
     * and the agent's uid:gid) for {@code Dockerfile}. Never one set in the other build.
     */
    record BuildArgs(Map<String, String> base, Map<String, String> layer) {
        public BuildArgs {
            base = base == null ? Map.of() : Map.copyOf(new TreeMap<>(base));
            layer = layer == null ? Map.of() : Map.copyOf(new TreeMap<>(layer));
        }

        static List<String> flags(Map<String, String> args) {
            List<String> out = new ArrayList<>();
            new TreeMap<>(args).forEach((k, v) -> {
                out.add("--build-arg");
                out.add(k + "=" + v);
            });
            return out;
        }
    }

    /** How many lines of the log a result keeps. */
    int TAIL_LINES = 200;

    /**
     * Builds {@code tag} from {@code contextTar} ({@link ImageInputs.Inputs#writeContext}).
     *
     * @param logLine gets every line of the builder's log, in order
     * @throws ContainerUnavailableException when docker cannot be started at all
     * @throws InterruptedException          when the calling thread was interrupted; the build is stopped
     */
    BuildResult build(Run run, InputStream contextTar, String tag, BuildArgs args, Consumer<String> logLine)
            throws ContainerUnavailableException, InterruptedException;

    /** The last {@link #TAIL_LINES} lines of a log, each also handed on. */
    final class Log implements Consumer<String> {
        private final Deque<String> lines = new ArrayDeque<>();
        private final Consumer<String> next;

        Log(Consumer<String> next) {
            this.next = next;
        }

        @Override
        public synchronized void accept(String line) {
            lines.addLast(line);
            while (lines.size() > TAIL_LINES) lines.removeFirst();
            try {
                next.accept(line);
            } catch (RuntimeException ignored) {
                // a log line that cannot be stored is no reason to stop the build
            }
        }

        synchronized String tail() {
            return String.join("\n", lines);
        }

        /** Reads {@code in} line by line into the log, on a thread of its own. */
        Thread pump(InputStream in, String name) {
            return Thread.ofVirtual().name(name).start(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) accept(line);
                } catch (IOException ignored) {
                    // the process went away
                }
            });
        }
    }

    /** Ends a process and everything it started. */
    static void kill(Process p) {
        if (p == null) return;
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /**
     * In a sysbox container of the pinned builder image ({@code orange.runner.container.builder-image}): the
     * run network, the builder limits, no mounts, root of a user namespace. The context goes in on stdin, a
     * fresh {@code dockerd} builds it and {@code docker save}s the image to stdout, which the host's
     * {@code docker load} reads; the log comes on stderr.
     */
    final class SysboxBackend implements BuildBackend {

        /** The builder's script: {@code $1} the mirror (or ""), {@code $2} the tag, {@code $3} how many of the rest are the base's build flags. */
        static final String SCRIPT = String.join("\n",
                "set -eu",
                "mirror=$1 tag=$2 nbase=$3",
                "shift 3",
                // The flags of each build, as references to the positional parameters: eval expands them, never their text.
                "base='' layer='' i=1",
                "while [ \"$i\" -le \"$nbase\" ]; do base=\"$base \\\"\\${$i}\\\"\"; i=$((i+1)); done",
                "while [ \"$i\" -le \"$#\" ]; do layer=\"$layer \\\"\\${$i}\\\"\"; i=$((i+1)); done",
                "mkdir -p /ctx/base /ctx/fragment",
                "tar -xf - -C /ctx",
                "if [ -n \"$mirror\" ]; then",
                "  dockerd --registry-mirror=\"$mirror\" >/var/log/orange-dockerd.log 2>&1 &",
                "else",
                "  dockerd >/var/log/orange-dockerd.log 2>&1 &",
                "fi",
                "n=0",
                "until docker version >/dev/null 2>&1; do",
                "  n=$((n+1))",
                "  if [ \"$n\" -ge 60 ]; then echo 'orange: the builder daemon did not start within 60s' >&2;"
                        + " tail -n 20 /var/log/orange-dockerd.log >&2; exit 90; fi",
                "  sleep 1",
                "done",
                "if [ -f /ctx/Dockerfile.base ]; then",
                "  eval \"docker build --progress=plain --no-cache -f /ctx/Dockerfile.base -t "
                        + ImageInputs.BASE_STAGE_TAG + " $base /ctx/base\" >&2",
                "fi",
                "eval \"docker build --progress=plain --no-cache -f /ctx/Dockerfile -t \\\"\\$tag\\\" $layer /ctx/fragment\" >&2",
                "docker save \"$tag\"",
                "");

        private static final Logger log = LoggerFactory.getLogger(SysboxBackend.class);
        private static final long DRAIN_MILLIS = 5_000;

        private final ContainerRuntime containers;
        private final String workerId;

        SysboxBackend(ContainerRuntime containers, String workerId) {
            this.containers = containers;
            this.workerId = workerId;
        }

        /** The builder container of {@code runId}. */
        static ContainerSpec spec(UUID runId, String tag, BuildArgs args, RunnerProperties.Container settings,
                                  String workerId) {
            List<String> command = new ArrayList<>(List.of("-c", SCRIPT, "orange-build", settings.mirror(), tag));
            List<String> base = BuildArgs.flags(args.base());
            command.add(Integer.toString(base.size()));
            command.addAll(base);
            command.addAll(BuildArgs.flags(args.layer()));
            return new ContainerSpec(DockerCommand.runName(runId) + "-build",
                    DockerCommand.labels(runId, "image_build", workerId), Path.of("/ctx"), List.of(), Map.of(),
                    Map.of(), true, command, settings.builderImage(), settings.limits("builder"), null, true);
        }

        /** The docker command line of the builder: pure, for the test that reads it. */
        static List<String> argv(UUID runId, String tag, BuildArgs args, RunnerProperties.Container settings,
                                 String workerId) {
            return DockerCommand.runSystem(spec(runId, tag, args, settings, workerId), settings, "/bin/sh", false);
        }

        @Override
        public BuildResult build(Run run, InputStream contextTar, String tag, BuildArgs args, Consumer<String> logLine)
                throws ContainerUnavailableException, InterruptedException {
            Log out = new Log(logLine);
            ContainerSpec spec = spec(run.id(), tag, args, containers.settings(), workerId);
            Process builder = null;
            Process load = null;
            try {
                try {
                    builder = containers.systemCommand(spec, "/bin/sh").start();
                } catch (IOException e) {
                    throw new ContainerUnavailableException("could not start the builder: " + e.getMessage(), e);
                }
                try {
                    load = containers.client(List.of("load")).redirectErrorStream(true).start();
                } catch (IOException e) {
                    throw new ContainerUnavailableException("could not start docker load: " + e.getMessage(), e);
                }
                Thread errs = out.pump(builder.getErrorStream(), "build-log-" + run.id());
                Thread loadOut = out.pump(load.getInputStream(), "build-load-" + run.id());
                Process b = builder;
                Process l = load;
                Thread image = Thread.ofVirtual().name("build-image-" + run.id()).start(() -> {
                    try (InputStream from = b.getInputStream(); OutputStream to = l.getOutputStream()) {
                        from.transferTo(to);
                    } catch (IOException ignored) {
                        // the builder or docker load went away; their exit codes say which
                    }
                });
                Thread context = Thread.ofVirtual().name("build-context-" + run.id()).start(() -> {
                    OutputStream to = b.getOutputStream();
                    try {
                        contextTar.transferTo(to);
                    } catch (IOException e) {
                        // A context that broke off must not reach the builder as a shorter one: no normal end of stdin.
                        out.accept("orange: the build context could not be written: " + e.getMessage());
                        containers.remove(spec.name());
                        kill(b);
                        return;
                    }
                    try {
                        to.close();
                    } catch (IOException ignored) {
                        // the builder has gone
                    }
                });
                int built = builder.waitFor();
                context.join(DRAIN_MILLIS);
                image.join(DRAIN_MILLIS);
                if (built != 0) {
                    kill(load);
                    errs.join(DRAIN_MILLIS);
                    return new BuildResult(false, out.tail());
                }
                if (!load.waitFor(10, TimeUnit.MINUTES)) {
                    kill(load);
                    out.accept("orange: docker load did not end");
                    return new BuildResult(false, out.tail());
                }
                errs.join(DRAIN_MILLIS);
                loadOut.join(DRAIN_MILLIS);
                if (load.exitValue() != 0) {
                    out.accept("orange: docker load failed with exit code " + load.exitValue());
                    return new BuildResult(false, out.tail());
                }
                return new BuildResult(true, out.tail());
            } catch (InterruptedException e) {
                log.info("run {}: stopping the build of {}", run.id(), tag);
                throw e;
            } finally {
                kill(builder);
                kill(load);
                // The client's end is not the container's.
                containers.remove(spec.name());
            }
        }
    }

    /**
     * On the host's own daemon: the context is unpacked under the run's directory and built there. For tests
     * and development only: the build's {@code RUN} lines run as the host daemon's root.
     */
    final class HostBackend implements BuildBackend {

        private static final Logger log = LoggerFactory.getLogger(HostBackend.class);
        /** The base stage has one tag on the host: one host build at a time. A stop does not wait for it. */
        private static final java.util.concurrent.locks.ReentrantLock LOCK = new java.util.concurrent.locks.ReentrantLock();
        private static final long DRAIN_MILLIS = 5_000;

        private final ContainerRuntime containers;
        private final Path runRoot;

        HostBackend(ContainerRuntime containers, Path runRoot) {
            this.containers = containers;
            this.runRoot = runRoot;
            if (containers.enabled() && System.getProperty("os.name", "").toLowerCase().contains("linux")) {
                log.warn("orange.images.builder is host: project images are built by the host's Docker daemon, whose "
                        + "builds run as its root. Use sysbox on a host that runs other people's repos.");
            }
        }

        @Override
        public BuildResult build(Run run, InputStream contextTar, String tag, BuildArgs args, Consumer<String> logLine)
                throws ContainerUnavailableException, InterruptedException {
            Log out = new Log(logLine);
            Path ctx = runRoot.resolve(run.id().toString()).resolve("context").toAbsolutePath();
            try {
                try {
                    deleteTree(ctx);
                    Tar.extract(contextTar, ctx);
                    Files.createDirectories(ctx.resolve("base"));
                    Files.createDirectories(ctx.resolve("fragment"));
                } catch (IOException e) {
                    out.accept("orange: the build context could not be written: " + e.getMessage());
                    return new BuildResult(false, out.tail());
                }
                LOCK.lockInterruptibly();
                try {
                    if (Files.isRegularFile(ctx.resolve("Dockerfile.base"), LinkOption.NOFOLLOW_LINKS)) {
                        List<String> base = new ArrayList<>(List.of("build", "--progress=plain", "--no-cache", "-f",
                                ctx.resolve("Dockerfile.base").toString(), "-t", ImageInputs.BASE_STAGE_TAG));
                        base.addAll(BuildArgs.flags(args.base()));
                        base.add(ctx.resolve("base").toString());
                        if (docker(run, base, out) != 0) return new BuildResult(false, out.tail());
                    }
                    List<String> image = new ArrayList<>(List.of("build", "--progress=plain", "--no-cache", "-f",
                            ctx.resolve("Dockerfile").toString(), "-t", tag));
                    image.addAll(BuildArgs.flags(args.layer()));
                    image.add(ctx.resolve("fragment").toString());
                    return new BuildResult(docker(run, image, out) == 0, out.tail());
                } finally {
                    LOCK.unlock();
                }
            } finally {
                try {
                    deleteTree(ctx);
                } catch (IOException e) {
                    log.warn("run {}: could not delete {}: {}", run.id(), ctx, e.toString());
                }
            }
        }

        private int docker(Run run, List<String> args, Log out) throws ContainerUnavailableException, InterruptedException {
            Process p;
            try {
                p = containers.client(args).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new ContainerUnavailableException("could not start docker: " + e.getMessage(), e);
            }
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
                // nothing to say to it anyway
            }
            Thread pump = out.pump(p.getInputStream(), "build-log-" + run.id());
            try {
                int exit = p.waitFor();
                pump.join(DRAIN_MILLIS);
                return exit;
            } finally {
                // Interrupted: the client ends, and BuildKit cancels the build it was running.
                kill(p);
            }
        }

        private static void deleteTree(Path root) throws IOException {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
            }
        }
    }
}
