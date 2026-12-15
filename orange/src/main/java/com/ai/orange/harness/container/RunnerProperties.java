package com.ai.orange.harness.container;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Where a task's runs execute ({@code orange.runner}).
 *
 * @param isolation {@code process}: an agent is a child process of orange and its Bash is not
 *                  confined (development). {@code container}: every run of a task (the agent, the
 *                  review of its diff, its evidence commands) runs in a container that holds one
 *                  directory of the host and none of orange's environment
 * @param container the container settings; unused in process mode
 * @param memoryBudget the sum of the memory limits of the containers running at once
 *                  ({@code orange.runner.memory-budget}); null = no memory gate
 */
@ConfigurationProperties(prefix = "orange.runner")
public record RunnerProperties(@DefaultValue("process") Isolation isolation, @DefaultValue Container container,
                               DataSize memoryBudget) {

    public enum Isolation { PROCESS, CONTAINER }

    @ConstructorBinding
    public RunnerProperties {
        if (isolation == null) isolation = Isolation.PROCESS;
        if (container == null) container = Container.defaults();
    }

    public RunnerProperties(Isolation isolation, Container container) {
        this(isolation, container, null);
    }

    public boolean contained() {
        return isolation == Isolation.CONTAINER;
    }

    /**
     * @param docker        argv prefix of the Docker CLI
     * @param image         the image every container starts from, built on this host
     *                      ({@code orange/worker/build.sh}); orange never pulls it
     * @param claudeCommand argv prefix that starts Claude Code inside the image; tests point it at a fake
     * @param network       the bridge online containers join; created when missing, without traffic
     *                      between containers. Never the host's network, never another container's
     * @param user          {@code uid[:gid]} inside the container; blank = orange's own, so what a
     *                      run writes is orange's to read. Never root
     * @param home          {@code HOME} inside the container
     * @param pidsLimit     {@code --pids-limit} per container (it counts threads)
     * @param volumes       extra mounts of online containers, {@code source:target[:ro]}, e.g. a
     *                      named volume for a dependency cache; shared by every run. Never the Docker socket
     * @param hostAddress   what online containers call {@code host.docker.internal}: Docker's
     *                      {@code host-gateway} (the default), or an IP address. On Linux host-gateway
     *                      is the default bridge's gateway, so the VPS names the run network's gateway,
     *                      the one address of the host orange listens on for runs
     * @param limits        {@code --memory} (and {@code --memory-swap}, the same) and {@code --cpus} per kind of
     *                      container: {@link #KEYS}. A key left out has its default; every container has limits
     * @param builderImage  the image of the sysbox container that builds project images (the pinned dind image, retagged)
     * @param mirror        a registry mirror the evidence daemon pulls through; blank = none
     * @param dockerStaticVersion Docker's static binaries that the docker variant of a project image carries
     * @param dockerStaticSha256  the checksum of their archive
     * @param buildxVersion       the buildx plugin that the docker variant carries beside them
     * @param buildxSha256        the checksum of its binary
     */
    public record Container(@DefaultValue("docker") List<String> docker,
                            @DefaultValue(Container.DEFAULT_IMAGE) String image,
                            @DefaultValue(Container.DEFAULT_CLAUDE) List<String> claudeCommand,
                            @DefaultValue(Container.DEFAULT_NETWORK) String network,
                            @DefaultValue("") String user,
                            @DefaultValue(Container.DEFAULT_HOME) String home,
                            @DefaultValue("4096") int pidsLimit,
                            List<String> volumes,
                            @DefaultValue(Container.HOST_GATEWAY) String hostAddress,
                            Map<String, ContainerSpec.Limits> limits,
                            @DefaultValue(Container.DEFAULT_BUILDER_IMAGE) String builderImage,
                            @DefaultValue("") String mirror,
                            @DefaultValue(Container.DEFAULT_DOCKER_VERSION) String dockerStaticVersion,
                            @DefaultValue(Container.DEFAULT_DOCKER_SHA256) String dockerStaticSha256,
                            @DefaultValue(Container.DEFAULT_BUILDX_VERSION) String buildxVersion,
                            @DefaultValue(Container.DEFAULT_BUILDX_SHA256) String buildxSha256) {

        static final String DEFAULT_IMAGE = "orange-worker:local";
        static final String DEFAULT_CLAUDE = "/opt/orange/bin/claude";
        static final String DEFAULT_BUILDER_IMAGE = "orange-builder:local";
        static final String DEFAULT_DOCKER_VERSION = "29.9.3";
        static final String DEFAULT_DOCKER_SHA256 = "3fb5d1f13014c18cc54945bc177c58a9056a482dada031e17d12cf2e6922c973";
        static final String DEFAULT_BUILDX_VERSION = "0.39.1";
        static final String DEFAULT_BUILDX_SHA256 = "903090816da68f8bc1a2ff5346dd163a5adacfce4548d003c75df42cd47a9bf4";
        static final String DEFAULT_NETWORK = "orange-runs";
        static final String DEFAULT_HOME = "/home/agent";
        static final int DEFAULT_PIDS_LIMIT = 4096;
        static final String HOST_GATEWAY = "host-gateway";
        /** An IPv4 or IPv6 literal: digits, hex, dots and colons only, so it cannot smuggle an option in. */
        private static final Pattern IP = Pattern.compile("[0-9A-Fa-f.:]+");
        private static final Pattern USER = Pattern.compile("\\d+(:\\d+)?");
        private static final Pattern NOT_A_WORD = Pattern.compile("\\S+");
        private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
        private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.\\-]*");

        /** The kinds of container that have limits: the key is what {@link #limits(String)} takes. */
        public static final List<String> KEYS = List.of("implement", "ci_fix", "verify", "evidence-docker", "builder",
                "diff_review", "plan", "export", "smoke");

        private static final Map<String, ContainerSpec.Limits> DEFAULT_LIMITS = Map.of(
                "implement", new ContainerSpec.Limits("2560m", "2"),
                "ci_fix", new ContainerSpec.Limits("2560m", "2"),
                "verify", new ContainerSpec.Limits("3g", "2"),
                "evidence-docker", new ContainerSpec.Limits("4g", "3"),
                "builder", new ContainerSpec.Limits("3g", "3"),
                "diff_review", new ContainerSpec.Limits("1g", "1"),
                "plan", new ContainerSpec.Limits("1g", "1"),
                "export", new ContainerSpec.Limits("256m", "1"),
                "smoke", new ContainerSpec.Limits("256m", "1"));

        @ConstructorBinding
        public Container {
            docker = docker == null || docker.isEmpty() ? List.of("docker") : List.copyOf(docker);
            // An empty variable in .env binds as an empty string, which must mean the default.
            image = image == null || image.isBlank() ? DEFAULT_IMAGE : image.strip();
            // The image is the first word docker does not read as an option: it must not look like one.
            if (image.startsWith("-") || image.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("orange.runner.container.image is not an image name: " + image);
            }
            claudeCommand = claudeCommand == null || claudeCommand.isEmpty() ? List.of(DEFAULT_CLAUDE) : List.copyOf(claudeCommand);
            network = network == null || network.isBlank() ? DEFAULT_NETWORK : network.strip();
            // The host's network is the host; another container's is that container.
            if (network.equalsIgnoreCase("host") || network.toLowerCase().startsWith("container:")) {
                throw new IllegalArgumentException("orange.runner.container.network must be a bridge of orange's own, not "
                        + network);
            }
            user = user == null ? "" : user.strip();
            if (!user.isEmpty()) {
                if (!USER.matcher(user).matches()) {
                    throw new IllegalArgumentException("orange.runner.container.user must be uid or uid:gid in digits: " + user);
                }
                if (new BigInteger(user.split(":")[0]).signum() == 0) {
                    throw new IllegalArgumentException("orange.runner.container.user must not be root: " + user);
                }
            }
            home = home == null || home.isBlank() ? DEFAULT_HOME : home.strip();
            if (pidsLimit < 1) throw new IllegalArgumentException("orange.runner.container.pids-limit must be positive");
            volumes = volumes == null ? List.of()
                    : volumes.stream().filter(v -> v != null && !v.isBlank()).map(String::strip).toList();
            for (String volume : volumes) {
                // Whoever holds the socket is root on the host.
                if (volume.contains("docker.sock")) {
                    throw new IllegalArgumentException("orange.runner.container.volumes must not mount the Docker socket: "
                            + volume);
                }
            }
            hostAddress = hostAddress == null || hostAddress.isBlank() ? HOST_GATEWAY : hostAddress.strip();
            if (!hostAddress.equals(HOST_GATEWAY) && !IP.matcher(hostAddress).matches()) {
                throw new IllegalArgumentException("orange.runner.container.host-address must be host-gateway or an IP address: "
                        + hostAddress);
            }
            Map<String, ContainerSpec.Limits> all = new LinkedHashMap<>(DEFAULT_LIMITS);
            if (limits != null) {
                limits.forEach((key, value) -> {
                    if (!KEYS.contains(key)) {
                        throw new IllegalArgumentException("orange.runner.container.limits." + key + " is not a kind of container: " + KEYS);
                    }
                    if (value != null) all.put(key, value);
                });
            }
            limits = Map.copyOf(all);
            builderImage = builderImage == null || builderImage.isBlank() ? DEFAULT_BUILDER_IMAGE : builderImage.strip();
            if (builderImage.startsWith("-") || !NOT_A_WORD.matcher(builderImage).matches()) {
                throw new IllegalArgumentException("orange.runner.container.builder-image is not an image name: " + builderImage);
            }
            mirror = mirror == null ? "" : mirror.strip();
            if (!mirror.isEmpty() && (mirror.startsWith("-") || !NOT_A_WORD.matcher(mirror).matches())) {
                throw new IllegalArgumentException("orange.runner.container.mirror is not a registry address: " + mirror);
            }
            dockerStaticVersion = dockerStaticVersion == null || dockerStaticVersion.isBlank()
                    ? DEFAULT_DOCKER_VERSION : dockerStaticVersion.strip();
            if (!VERSION.matcher(dockerStaticVersion).matches()) {
                throw new IllegalArgumentException("orange.runner.container.docker-static-version is not a version: " + dockerStaticVersion);
            }
            dockerStaticSha256 = dockerStaticSha256 == null || dockerStaticSha256.isBlank()
                    ? DEFAULT_DOCKER_SHA256 : dockerStaticSha256.strip().toLowerCase();
            if (!HEX64.matcher(dockerStaticSha256).matches()) {
                throw new IllegalArgumentException("orange.runner.container.docker-static-sha256 is not a sha256: " + dockerStaticSha256);
            }
            buildxVersion = buildxVersion == null || buildxVersion.isBlank()
                    ? DEFAULT_BUILDX_VERSION : buildxVersion.strip();
            if (!VERSION.matcher(buildxVersion).matches()) {
                throw new IllegalArgumentException("orange.runner.container.buildx-version is not a version: " + buildxVersion);
            }
            buildxSha256 = buildxSha256 == null || buildxSha256.isBlank()
                    ? DEFAULT_BUILDX_SHA256 : buildxSha256.strip().toLowerCase();
            if (!HEX64.matcher(buildxSha256).matches()) {
                throw new IllegalArgumentException("orange.runner.container.buildx-sha256 is not a sha256: " + buildxSha256);
            }
        }

        /** Every setting but the host's address (Docker's host-gateway) and the ones of the images, at their defaults. */
        public Container(List<String> docker, String image, List<String> claudeCommand, String network, String user,
                         String home, int pidsLimit, List<String> volumes) {
            this(docker, image, claudeCommand, network, user, home, pidsLimit, volumes, HOST_GATEWAY);
        }

        /** Every setting but the limits and the ones of the images, at their defaults. */
        public Container(List<String> docker, String image, List<String> claudeCommand, String network, String user,
                         String home, int pidsLimit, List<String> volumes, String hostAddress) {
            this(docker, image, claudeCommand, network, user, home, pidsLimit, volumes, hostAddress, null, null, null,
                    null, null, null, null);
        }

        /** The limits of one kind of container; an unknown key is a bug of the caller. */
        public ContainerSpec.Limits limits(String key) {
            ContainerSpec.Limits found = limits.get(key);
            if (found == null) throw new IllegalArgumentException("no container limits for " + key + "; known: " + KEYS);
            return found;
        }

        /** Every setting at its default. */
        public static Container defaults() {
            return new Container(null, null, null, null, null, null, DEFAULT_PIDS_LIMIT, null, null);
        }
    }
}
