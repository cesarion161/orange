package com.ai.orange.harness.container;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * One command in a container of its own. Every mount has the same path inside and outside, so a
 * path in an argument, a variable or an event means the same file on the host.
 *
 * @param name      the container's name ({@link DockerCommand#runName}, plus a suffix for a run's further containers)
 * @param labels    {@link DockerCommand#labels}: how a run's containers are found again
 * @param workdir   the command's working directory; one of the mounts, or below one
 * @param mounts    the only directories and files of the host the container holds
 * @param env       variables whose values may be read by anyone: they are in the argv as {@code --env NAME=value}
 * @param secretEnv variables that are in the argv as {@code --env NAME}; their values exist only in
 *                  the docker client's environment
 * @param online    false = {@code --network none}
 * @param command   the argv inside the container
 * @param image     the image to start from; null = {@code orange.runner.container.image}
 * @param limits    {@code --memory}, {@code --memory-swap} and {@code --cpus}; every container has them
 * @param nonce     set as {@code --env ORANGE_NONCE=<nonce>}, which orange's entrypoint prints first; null = none
 * @param system    a container that runs under sysbox, as root, with read-only mounts and no capability dropped
 *                  ({@link DockerCommand#runSystem}); never {@link DockerCommand#run}
 * @param sharedVolumes whether an online container gets {@code orange.runner.container.volumes} (the caches every
 *                  run shares); false for what must not read or write them (orange's own jar's build)
 */
public record ContainerSpec(String name, Map<String, String> labels, Path workdir, List<Mount> mounts,
                            Map<String, String> env, Map<String, String> secretEnv, boolean online,
                            List<String> command, String image, Limits limits, String nonce, boolean system,
                            boolean sharedVolumes) {

    /** A container that gets the shared volumes when it is online. */
    public ContainerSpec(String name, Map<String, String> labels, Path workdir, List<Mount> mounts,
                         Map<String, String> env, Map<String, String> secretEnv, boolean online,
                         List<String> command, String image, Limits limits, String nonce, boolean system) {
        this(name, labels, workdir, mounts, env, secretEnv, online, command, image, limits, nonce, system, true);
    }

    public ContainerSpec {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("a container needs a name");
        if (workdir == null || !workdir.isAbsolute()) throw new IllegalArgumentException("workdir must be absolute: " + workdir);
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("a container needs a command");
        labels = labels == null ? Map.of() : Map.copyOf(labels);
        mounts = mounts == null ? List.of() : List.copyOf(mounts);
        env = env == null ? Map.of() : Map.copyOf(env);
        secretEnv = secretEnv == null ? Map.of() : Map.copyOf(secretEnv);
        command = List.copyOf(command);
        if (limits == null) throw new IllegalArgumentException("a container needs its limits: " + name);
        if (image != null && image.isBlank()) image = null;
        if (nonce != null && nonce.isBlank()) nonce = null;
    }

    /**
     * What one container may use. Swap is never more than the memory, so a limit is a limit.
     *
     * @param memory {@code --memory}, e.g. {@code 2560m}
     * @param cpus   {@code --cpus}, e.g. {@code 2}
     */
    public record Limits(String memory, String cpus) {
        public Limits {
            memory = memory == null ? "" : memory.strip();
            cpus = cpus == null ? "" : cpus.strip();
            if (!memory.matches("[0-9]+[bkmgBKMG]?")) {
                throw new IllegalArgumentException("not a memory limit: " + memory);
            }
            if (!cpus.matches("[0-9]+(\\.[0-9]+)?")) throw new IllegalArgumentException("not a cpu limit: " + cpus);
        }
    }

    /** A bind mount of {@code path} at {@code path}. */
    public record Mount(Path path, boolean readOnly) {
        public Mount {
            if (path == null || !path.isAbsolute()) throw new IllegalArgumentException("a mount must be absolute: " + path);
        }
    }
}
