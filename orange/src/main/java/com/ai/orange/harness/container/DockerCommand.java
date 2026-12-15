package com.ai.orange.harness.container;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure: a {@link ContainerSpec} as a docker command line.
 *
 * <p>What a container gets is what is written here and nothing else: the mounts of its spec at
 * their own paths, no capabilities, no new privileges, a user that is not root, and either the
 * run network or no network. Never in the argv: {@code --privileged}, the Docker socket, the
 * value of a secret (a secret is {@code --env NAME}; docker takes its value from the client's
 * environment).
 */
public final class DockerCommand {

    public static final String LABEL_RUN = "orange.run";
    public static final String LABEL_KIND = "orange.kind";
    public static final String LABEL_WORKER = "orange.worker";

    /** {@code NAME=value} splits at the first {@code =}: a name that held one would put part of itself in the value. */
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** orange's entrypoint, in every image orange runs: it prints the container's nonce first. */
    public static final String ENTRY = "/opt/orange/bin/entry";
    /** Claude Code, pinned, in every image orange runs. */
    public static final String CLAUDE = "/opt/orange/bin/claude";
    /** The nonce reaches the container as this variable. */
    public static final String NONCE_ENV = "ORANGE_NONCE";
    private static final String SYSBOX = "--runtime=sysbox-runc";

    private DockerCommand() {}

    /** The name of a run's first container; its further ones append a suffix. */
    public static String runName(UUID runId) {
        return "orange-run-" + runId;
    }

    /** The labels of everything a run starts, so one filter on {@link #LABEL_RUN} finds it all. */
    public static Map<String, String> labels(UUID runId, String kind, String workerId) {
        Map<String, String> labels = new TreeMap<>();
        labels.put(LABEL_RUN, runId.toString());
        if (kind != null && !kind.isBlank()) labels.put(LABEL_KIND, kind);
        if (workerId != null && !workerId.isBlank()) labels.put(LABEL_WORKER, workerId);
        return labels;
    }

    /**
     * {@code docker run} for {@code c}.
     *
     * @param user {@code uid[:gid]} the command runs as
     */
    public static List<String> run(ContainerSpec c, RunnerProperties.Container p, String user) {
        if (c.system()) throw new IllegalArgumentException("a system container starts with runSystem: " + c.name());
        List<String> a = new ArrayList<>(p.docker());
        // --pull never: orange never fetches an image by itself, so a typo cannot run someone else's.
        // --init: a reaper for what the command leaves behind, and signals reach it.
        a.addAll(List.of("run", "--rm", "-i", "--pull", "never", "--init"));
        a.add("--name");
        a.add(c.name());
        new TreeMap<>(c.labels()).forEach((name, value) -> {
            a.add("--label");
            a.add(name + "=" + value);
        });
        a.addAll(List.of("--user", user, "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--pids-limit", Integer.toString(p.pidsLimit())));
        limits(a, c);
        a.add("--network");
        if (c.online()) {
            a.add(p.network());
            a.add("--add-host");
            a.add(ContainerUrls.HOST + ":" + p.hostAddress());
        } else {
            a.add("none");
        }
        a.add("--workdir");
        a.add(c.workdir().toString());
        for (ContainerSpec.Mount m : c.mounts()) {
            // --mount, not -v: -v creates a missing source as a directory owned by root; --mount fails.
            a.add("--mount");
            a.add(mount(m));
        }
        if (c.online() && c.sharedVolumes()) {
            for (String volume : p.volumes()) {
                a.add("--volume");
                a.add(volume);
            }
        }
        env(a, c);
        // Whatever the image says (its ENTRYPOINT included), orange's entrypoint comes first.
        a.add("--entrypoint");
        a.add(ENTRY);
        a.add(image(c, p));
        a.addAll(c.command());
        return a;
    }

    /**
     * {@code docker run} for a system container: sysbox's runtime, root inside it (sysbox maps it to
     * an unprivileged user of the host), the run network, and nothing of the host but read-only
     * mounts. Not {@code --cap-drop}, not {@code --security-opt}: a daemon inside needs what sysbox
     * gives it. Never {@code --privileged}, never the Docker socket.
     *
     * @param entrypoint what the container starts with, e.g. {@link #ENTRY}
     * @param detached   {@code -d} instead of {@code -i}, and {@code --init}: the container stays up and commands
     *                   are run in it
     */
    public static List<String> runSystem(ContainerSpec c, RunnerProperties.Container p, String entrypoint,
                                         boolean detached) {
        if (!c.system()) throw new IllegalArgumentException("not a system container: " + c.name());
        for (ContainerSpec.Mount m : c.mounts()) {
            if (!m.readOnly()) {
                throw new IllegalArgumentException("a system container holds nothing writable of the host: " + m.path());
            }
            if (m.path().toString().contains("docker.sock")) {
                throw new IllegalArgumentException("a container never gets the Docker socket: " + m.path());
            }
        }
        List<String> a = new ArrayList<>(p.docker());
        a.addAll(List.of("run", "--rm", detached ? "-d" : "-i", SYSBOX, "--pull", "never"));
        // A container that stays up runs commands that leave children behind: --init reaps them.
        if (detached) a.add("--init");
        a.add("--name");
        a.add(c.name());
        new TreeMap<>(c.labels()).forEach((name, value) -> {
            a.add("--label");
            a.add(name + "=" + value);
        });
        a.addAll(List.of("--user", "0", "--network", p.network(), "--add-host", ContainerUrls.HOST + ":" + p.hostAddress()));
        limits(a, c);
        a.add("--pids-limit");
        a.add(Integer.toString(p.pidsLimit()));
        a.add("--workdir");
        a.add(c.workdir().toString());
        for (ContainerSpec.Mount m : c.mounts()) {
            a.add("--mount");
            a.add(mount(m));
        }
        env(a, c);
        a.add("--entrypoint");
        a.add(entrypoint);
        a.add(image(c, p));
        a.addAll(c.command());
        return a;
    }

    private static void limits(List<String> a, ContainerSpec c) {
        a.addAll(List.of("--memory", c.limits().memory(), "--memory-swap", c.limits().memory(),
                "--cpus", c.limits().cpus()));
    }

    private static void env(List<String> a, ContainerSpec c) {
        Map<String, String> env = new TreeMap<>(c.env());
        if (c.nonce() != null) env.put(NONCE_ENV, c.nonce());
        env.forEach((name, value) -> {
            a.add("--env");
            a.add(envName(name) + "=" + value);
        });
        for (String name : new TreeMap<>(c.secretEnv()).keySet()) {
            a.add("--env");
            a.add(envName(name));
        }
    }

    /** The spec's image, else the default; it is the first word docker does not read as an option. */
    private static String image(ContainerSpec c, RunnerProperties.Container p) {
        String image = c.image() == null ? p.image() : c.image();
        if (image.startsWith("-") || image.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("not an image name: " + image);
        }
        return image;
    }

    /** {@code docker rm -f}: kills and removes; exit code 0 when there is no such container. */
    public static List<String> remove(List<String> docker, List<String> namesOrIds) {
        List<String> a = new ArrayList<>(docker);
        a.add("rm");
        a.add("-f");
        a.addAll(namesOrIds);
        return a;
    }

    /** Prints the ids of every container of the run, running or not. */
    public static List<String> listByRun(List<String> docker, UUID runId) {
        List<String> a = new ArrayList<>(docker);
        a.addAll(List.of("ps", "-aq", "--filter", "label=" + LABEL_RUN + "=" + runId));
        return a;
    }

    /**
     * Whether {@code docker run} ended with one of its own exit codes: 125 (the daemon refused, e.g.
     * no such image), 126 (the command cannot be invoked) or 127 (the image has no such command).
     * A shell inside the container returns 126 and 127 for its own commands too, and a command may
     * exit with 125: once orange's entrypoint has printed the container's nonce ({@code nonceSeen})
     * the command was started, and every exit code is the command's.
     */
    public static boolean dockerFailed(int exitCode, boolean nonceSeen) {
        return !nonceSeen && (exitCode == 125 || exitCode == 126 || exitCode == 127);
    }

    private static String mount(ContainerSpec.Mount m) {
        String path = m.path().toString();
        // --mount is one CSV record: a comma would start the next field, a quote would open a quoted one.
        if (path.indexOf(',') >= 0 || path.indexOf('"') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("a mounted path must not contain a comma, a quote or a line break: " + path);
        }
        return "type=bind,source=" + path + ",target=" + path + (m.readOnly() ? ",readonly" : "");
    }

    private static String envName(String name) {
        if (name == null || !ENV_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("not a variable name: " + name);
        }
        return name;
    }
}
