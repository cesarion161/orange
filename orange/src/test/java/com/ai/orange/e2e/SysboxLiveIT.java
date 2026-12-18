package com.ai.orange.e2e;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static com.ai.orange.harness.container.ContainerTestSupport.containersOf;
import static com.ai.orange.harness.container.ContainerTestSupport.docker;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.Nonce;
import com.ai.orange.images.Detection;
import com.ai.orange.images.ImageBuilder;
import com.ai.orange.images.ImageDetector;
import com.ai.orange.images.ImageInputs;
import com.ai.orange.images.SmokeChecks;
import com.ai.orange.images.WorkerImage;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.images.WorkerImageRepository;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.FakeGithub;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.DockerEvidence;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * What only a host with sysbox can show (R5 spec §12), with orange's real code and orange's real layer: the
 * builder ({@code SysboxBackend}) builds the docker variant of a project image on {@code eclipse-temurin:27-jdk}
 * and the image passes both smoke checks (the docker one at the {@code smoke} limit); then that image, started as
 * {@link DockerEvidence} starts an evidence-docker run, brings its own {@code dockerd} up through
 * {@code worker/entry} (setpriv, the socket's group, the copy to {@code /work}, {@code --init} under
 * {@code sysbox-runc}), runs Testcontainers' Postgres on 127.0.0.1, shares {@code /work} between commands, is
 * removed when a command times out, and leaves nothing root-owned in the run's directory.
 *
 * <p>Skipped unless {@code docker info} lists {@code sysbox-runc}. On the VPS, as {@code orange}, from a checkout:
 * {@code cd orange && ./gradlew liveTest --tests '*SysboxLiveIT'}. It needs nothing set up but sysbox: it pulls
 * and tags the pinned builder image when {@code orange-builder:local} is missing, and it pulls through the
 * deployment's registry mirror when {@code SYSBOX_IT_MIRROR} names it ({@code http://<run gateway>:<port>};
 * otherwise straight from Docker Hub). The first test builds the image (a few minutes); the others use it.
 */
@Tag("live")
@EnabledIf(value = "sysboxRuntime", disabledReason = "docker info lists no sysbox-runc")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SysboxLiveIT {

    /** {@code deploy/vps/setup.sh} pulls and tags the same digest. */
    static final String BUILDER_PIN =
            "docker:29.9.3-dind@sha256:7bf70dcb85c822e3fa6f2d332143e474b99147b9d7b39102b0cfe8b04a7dd61b";
    static final String BASE = "eclipse-temurin:27-jdk";
    static final Path RUN_ROOT = RunTestSupport.tempDir("sysbox-live-it-");
    static final FakeGithub GITHUB = new FakeGithub(RunTestSupport.tempDir("sysbox-live-gh-"));
    static final Path MIRRORS = RunTestSupport.tempDir("sysbox-live-mirrors-");
    /** The jars a one-class Testcontainers check needs, by file name, from this JVM's classpath. */
    static final Pattern TC_JARS = Pattern.compile("(testcontainers|testcontainers-(postgresql|jdbc|database-commons)"
            + "|docker-java-[a-z-]+|jna|duct-tape|slf4j-api|commons-(compress|io|lang3)|postgresql"
            + "|jackson-(annotations|core|databind))-[0-9][^/]*\\.jar");

    /** The image the first test built (or the reason it did not), shared by the others. */
    private static String builtTag;
    private static UUID builtImageId;
    private static String buildFailure;

    static boolean sysboxRuntime() {
        try {
            Process p = new ProcessBuilder("docker", "info", "--format", "{{json .Runtimes}}")
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out;
            try (InputStream in = p.getInputStream()) {
                out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && out.contains("\"sysbox-runc\"");
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("orange.runner.isolation", () -> "container");
        r.add("orange.harness.run-root", RUN_ROOT::toString);
        r.add("orange.repos.root", MIRRORS::toString);
        r.add("orange.repos.github-url", GITHUB::url);
        // orange's real layer, built by the sysbox builder: the defaults, said out loud.
        r.add("orange.images.builder", () -> "sysbox");
        r.add("orange.images.layer", () -> "worker/orange-layer.Dockerfile");
        String mirror = System.getenv("SYSBOX_IT_MIRROR");
        r.add("orange.runner.container.mirror", () -> mirror == null ? "" : mirror.strip());
    }

    @Autowired ContainerRuntime containers;
    @Autowired ImageBuilder builder;
    @Autowired WorkerImageRepository images;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runsProps;
    @Autowired RunWorkspaces workspaces;
    @Autowired ProjectRepository projects;
    @Autowired RepoRepository repos;
    @Autowired SpaceService space;
    @Autowired DSLContext dsl;

    @AfterAll
    static void removeTheImage() {
        if (builtTag == null) return;
        try {
            docker("image", "rm", "--force", builtTag);
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    // ─────────────────────────── the builder ───────────────────────────

    @Test
    @Order(1)
    void theBuilderBuildsAndBothSmokeChecksPass() {
        String tag = dockerImage();
        WorkerImage image = images.findById(builtImageId).orElseThrow();
        assertThat(image.tag()).isEqualTo(tag);
        assertThat(image.status()).isEqualTo(WorkerImage.READY);
        // The docker check ran: under sysbox it is never skipped.
        assertThat(image.notes()).doesNotContain(SmokeChecks.DOCKER_SKIPPED);
        // What the agent gets is orange's, at the pin.
        String claude = docker("run", "--rm", "--network", "none", "--entrypoint", "/opt/orange/bin/entry", tag,
                "/opt/orange/bin/claude", "--version");
        assertThat(claude).startsWith(builder.layer().claudeVersion());
        assertThat(docker("run", "--rm", "--network", "none", "--entrypoint", "/opt/orange/bin/entry", tag,
                "/opt/orange/bin/docker", "--version")).contains(containers.settings().dockerStaticVersion());
        assertThat(containersOf(image.runId())).isEmpty();
    }

    // ─────────────────────────── evidence-docker ───────────────────────────

    @Test
    @Order(2)
    void innerDockerdComesUpThroughEntry() throws Exception {
        Fixture f = fixture();
        Files.writeString(f.cloneDir().resolve("from-the-clone.txt"), "cloned\n");
        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            String[] uidGid = uidGid();
            // --init under sysbox-runc: pid 1 is docker's init, not the entrypoint.
            assertThat(asRoot(s, "cat /proc/1/comm").strip()).isEqualTo("docker-init");
            // setpriv: what the container idles in runs as the agent; the clone was copied to /work as the agent.
            assertThat(asRoot(s, "for p in /proc/[0-9]*; do [ \"$(cat $p/comm 2>/dev/null)\" = sleep ]"
                    + " && stat -c %u $p; done; true").strip()).isEqualTo(uidGid[0]);
            assertThat(asRoot(s, "stat -c %u:%g /work /work/from-the-clone.txt").strip().lines())
                    .containsOnly(uidGid[0] + ":" + uidGid[1]);
            // The agent reaches the daemon through its socket's group.
            assertThat(asRoot(s, "stat -c %g /var/run/docker.sock").strip()).isEqualTo(uidGid[1]);

            DockerEvidence.CommandResult who = d.exec(s, "id -u; cat from-the-clone.txt; env | grep -c"
                    + " '^ORANGE_\\(DOCKERD\\|AGENT\\|WORK_FROM\\|MIRROR\\)=' || true", Duration.ofSeconds(30),
                    Nonce.fresh());
            assertThat(who.nonceSeen()).isTrue();
            assertThat(who.exitCode()).as(who.output()).isZero();
            assertThat(who.output()).contains(uidGid[0] + "\n").contains("cloned\n").contains("\n0");

            DockerEvidence.CommandResult hello = d.exec(s, "docker run --rm hello-world", Duration.ofMinutes(3),
                    Nonce.fresh());
            assertThat(hello.exitCode()).as(hello.output()).isZero();
            assertThat(hello.output()).contains("Hello from Docker!");
            DockerEvidence.CommandResult seven = d.exec(s, "docker run --rm hello-world >/dev/null && exit 7",
                    Duration.ofMinutes(1), Nonce.fresh());
            assertThat(seven.nonceSeen()).isTrue();
            assertThat(seven.exitCode()).as(seven.output()).isEqualTo(7);
        } finally {
            d.remove(s);
        }
        assertThat(containersOf(f.runId())).isEmpty();
    }

    @Test
    @Order(3)
    void testcontainersPostgresAnswersOnLoopback() throws Exception {
        Fixture f = fixture();
        Path lib = Files.createDirectories(f.cloneDir().resolve("lib"));
        int jars = 0;
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            Path jar = Path.of(entry);
            if (TC_JARS.matcher(jar.getFileName().toString()).matches() && Files.isRegularFile(jar)) {
                Files.copy(jar, lib.resolve(jar.getFileName()));
                jars++;
            }
        }
        assertThat(lib.resolve("testcontainers-postgresql-" + versionOf(lib, "testcontainers-postgresql") + ".jar"))
                .as("Testcontainers' jars on this JVM's classpath (%d found)", jars).exists();
        Files.writeString(f.cloneDir().resolve("TcCheck.java"), TC_CHECK);

        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            DockerEvidence.CommandResult r = d.exec(s, "java -cp 'lib/*' TcCheck.java", Duration.ofMinutes(10),
                    Nonce.fresh());
            assertThat(r.exitCode()).as(r.output()).isZero();
            assertThat(r.output()).contains("orange-tc-check 42 jdbc:postgresql://127.0.0.1:");
        } finally {
            d.remove(s);
        }
        assertThat(containersOf(f.runId())).isEmpty();
    }

    @Test
    @Order(4)
    void twoCommandsShareWork() throws Exception {
        Fixture f = fixture();
        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            DockerEvidence.CommandResult first = d.exec(s, "mkdir -p build && echo built > build/out.txt"
                    + " && docker pull -q hello-world >/dev/null", Duration.ofMinutes(3), Nonce.fresh());
            assertThat(first.exitCode()).as(first.output()).isZero();
            DockerEvidence.CommandResult second = d.exec(s, "pwd; cat build/out.txt;"
                    + " docker image inspect -f ok hello-world", Duration.ofSeconds(30), Nonce.fresh());
            assertThat(second.exitCode()).as(second.output()).isZero();
            // The second command sees the first's files in /work and the image it pulled into the inner daemon.
            assertThat(second.output()).contains(DockerEvidence.WORK + "\n").contains("built\n").contains("ok");
        } finally {
            d.remove(s);
        }
        // Nothing of /work reaches the host: the clone is as it was.
        assertThat(f.cloneDir().resolve("build")).doesNotExist();
    }

    @Test
    @Order(5)
    void aTimedOutCommandRemovesTheContainer() {
        Fixture f = fixture();
        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            long started = System.nanoTime();
            DockerEvidence.CommandResult r = d.exec(s, "echo started; sleep 600", Duration.ofSeconds(5), Nonce.fresh());
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMinutes(1));
            assertThat(r.exitCode()).isEqualTo(-1);
            assertThat(r.output()).contains("timed out");
            assertThat(d.running(s)).isFalse();
            assertThat(containersOf(f.runId())).isEmpty();
        } finally {
            d.remove(s);
        }
    }

    @Test
    @Order(6)
    void theReapersLabelPathRemovesARunsSysboxContainer() {
        Fixture f = fixture();
        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            assertThat(containersOf(f.runId())).hasSize(1);
            // What RunReaper (a lost lease, a previous instance's run) and a cancel do: by the run's label.
            assertThat(containers.removeByRun(f.runId())).isEqualTo(1);
            assertThat(containersOf(f.runId())).isEmpty();
            assertThat(d.running(s)).isFalse();
        } finally {
            d.remove(s);
        }
    }

    @Test
    @Order(7)
    void nothingRootOwnedIsLeftInTheRunDirectory() throws Exception {
        Fixture f = fixture();
        Files.writeString(f.cloneDir().resolve("README.md"), "the clone\n");
        List<String> before = listing(f.runDir());
        DockerEvidence d = new DockerEvidence(containers, runsProps.workerId());
        DockerEvidence.Started s = d.start(f.spec(), DockerEvidence.READY);
        try {
            // Neither the agent nor the container's root can write the clone: its one mount is read-only.
            DockerEvidence.CommandResult agent = d.exec(s, "touch " + f.cloneDir() + "/agent-was-here",
                    Duration.ofSeconds(30), Nonce.fresh());
            assertThat(agent.exitCode()).as(agent.output()).isNotZero();
            ContainerRuntime.Result root = containers.call(List.of("exec", "-u", "0", s.name(), "sh", "-c",
                    "touch " + f.cloneDir() + "/root-was-here; mkdir " + f.cloneDir() + "/root-dir"), Duration.ofSeconds(30));
            assertThat(root.exitCode()).as(root.output()).isNotZero();
            // Work that writes as root inside: the inner daemon's store and a root-run inner container.
            DockerEvidence.CommandResult work = d.exec(s, "echo x > made.txt && docker run --rm hello-world >/dev/null",
                    Duration.ofMinutes(3), Nonce.fresh());
            assertThat(work.exitCode()).as(work.output()).isZero();
        } finally {
            d.remove(s);
        }
        assertThat(containersOf(f.runId())).isEmpty();
        assertThat(listing(f.runDir())).isEqualTo(before);
        // Sysbox maps the container's root to a high uid of the host, never 0: what counts is that every path is
        // orange's, so orange can read and delete all of it.
        int orangeUid = Integer.parseInt(uidGid()[0]);
        try (Stream<Path> walk = Files.walk(f.runDir())) {
            List<String> notOrange = walk.filter(p -> uid(p) != orangeUid).map(p -> p + " (uid " + uid(p) + ")")
                    .toList();
            assertThat(notOrange).isEmpty();
        }
    }

    // ─────────────────────────── helpers ───────────────────────────

    /** A run's directory with a clone in it, and the evidence-docker container of that run on the built image. */
    record Fixture(UUID runId, Path runDir, Path cloneDir, ContainerSpec spec) {}

    Fixture fixture() {
        String tag = dockerImage();
        UUID runId = UUID.randomUUID();
        Path runDir = RUN_ROOT.resolve(runId.toString()).toAbsolutePath();
        Path clone;
        try {
            clone = Files.createDirectories(runDir.resolve("clone"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ContainerSpec spec = DockerEvidence.spec(runId, "verify", DockerCommand.runName(runId) + "-docker", clone, tag,
                containers.settings().limits("evidence-docker"), containers.settings(), containers.user(),
                runsProps.workerId());
        return new Fixture(runId, runDir, clone, spec);
    }

    /**
     * The docker variant of a project on {@link #BASE}, built once by the sysbox builder through orange's own
     * {@code image_build} run: the inputs as orange derives them, the record, the run claimed as the scheduler
     * would, then {@link ImageBuilder#execute}.
     */
    String dockerImage() {
        if (builtTag != null) return builtTag;
        if (buildFailure != null) throw new IllegalStateException("the image did not build: " + buildFailure);
        try {
            builderImage();
            String name = UUID.randomUUID().toString().substring(0, 8);
            RepoKey key = GITHUB.create("sysbox/r" + name);
            String head = GITHUB.head(key, "main");
            Project p = projects.insert("sysbox-" + name, Project.ACTIVE, null);
            repos.insertIfAbsent(p.id(), key, "main");
            space.setConvention(p.id(), null, WorkConventions.WORKER_IMAGE, TextNode.valueOf(BASE),
                    SpaceService.Author.USER);
            Path dir = RunTestSupport.tempDir("sysbox-inputs-");
            Detection det;
            ImageInputs.Inputs inputs;
            try {
                Path clone = workspaces.cloneRef(GITHUB.bare(key), "refs/heads/main", dir);
                det = ImageDetector.detect(clone, BASE, List.of());
                inputs = ImageInputs.of(clone, det, Variant.DOCKER, builder.layer());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                workspaces.discard(dir);
            }
            assertThat(inputs.refusal()).isEmpty();
            String tag = inputs.tag(p.id(), Variant.DOCKER);
            WorkerImage image = images.ensure(p.id(), null, inputs.hash(), Variant.DOCKER, tag, "convention", BASE,
                    head, det.notes());
            UUID runId = builder.queue(p.id(), null, head, image);
            assertThat(runId).isNotNull();
            OffsetDateTime now = OffsetDateTime.now();
            int claimed = dsl.update(RUNS).set(RUNS.STATUS, RunStatus.RUNNING.dbValue())
                    .set(RUNS.WORKER_ID, runsProps.workerId()).set(RUNS.LEASE_EXPIRES_AT, now.plus(runsProps.leaseTtl()))
                    .set(RUNS.STARTED_AT, now)
                    .where(RUNS.ID.eq(runId).and(RUNS.STATUS.eq(RunStatus.QUEUED.dbValue()))).execute();
            assertThat(claimed).isEqualTo(1);

            RunResult result = builder.execute(runs.findById(runId).orElseThrow());

            WorkerImage after = images.findById(image.id()).orElseThrow();
            if (result.status() != RunStatus.SUCCEEDED || !WorkerImage.READY.equals(after.status())) {
                throw new IllegalStateException(result.status() + " (" + result.reason() + "), image " + after.status()
                        + "\n" + after.logTail());
            }
            builtTag = tag;
            builtImageId = image.id();
            return tag;
        } catch (RuntimeException | AssertionError e) {
            buildFailure = String.valueOf(e.getMessage());
            throw e;
        }
    }

    /** {@code orange-builder:local}, as {@code setup.sh} makes it, when this host does not have it yet. */
    void builderImage() {
        String image = containers.settings().builderImage();
        try {
            docker("image", "inspect", image);
        } catch (RuntimeException missing) {
            docker("pull", "-q", BUILDER_PIN);
            docker("tag", BUILDER_PIN, image);
        }
    }

    /** A command as root of the container (its own user namespace), outside orange's entrypoint. */
    String asRoot(DockerEvidence.Started s, String command) {
        ContainerRuntime.Result r = containers.call(List.of("exec", "-u", "0", s.name(), "sh", "-c", command),
                Duration.ofSeconds(30));
        assertThat(r.exitCode()).as(r.output()).isZero();
        return r.output();
    }

    String[] uidGid() {
        String[] parts = containers.user().split(":", 2);
        return new String[] {parts[0], parts.length > 1 ? parts[1] : parts[0]};
    }

    static List<String> listing(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.forEach(p -> out.add(root.relativize(p).toString()));
        }
        return out.stream().sorted().toList();
    }

    static int uid(Path p) {
        try {
            return (Integer) Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String versionOf(Path lib, String artifact) throws IOException {
        Pattern p = Pattern.compile(Pattern.quote(artifact) + "-([0-9][^/]*)\\.jar");
        try (Stream<Path> files = Files.list(lib)) {
            return files.map(f -> p.matcher(f.getFileName().toString())).filter(java.util.regex.Matcher::matches)
                    .map(m -> m.group(1)).findFirst().orElse("missing");
        }
    }

    /** One class, run with {@code java -cp 'lib/*' TcCheck.java} as the agent in {@code /work}. */
    static final String TC_CHECK = """
            import java.sql.Connection;
            import java.sql.DriverManager;
            import java.sql.ResultSet;
            import org.testcontainers.postgresql.PostgreSQLContainer;
            import org.testcontainers.utility.DockerImageName;

            public class TcCheck {
                public static void main(String[] args) throws Exception {
                    try (PostgreSQLContainer pg = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                            .withStartupAttempts(3)) {
                        pg.start();
                        try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                             ResultSet r = c.createStatement().executeQuery("select 41 + 1")) {
                            r.next();
                            System.out.println("orange-tc-check " + r.getInt(1) + " " + pg.getJdbcUrl());
                        }
                    }
                }
            }
            """;

}
