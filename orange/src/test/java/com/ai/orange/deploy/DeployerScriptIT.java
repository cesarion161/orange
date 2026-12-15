package com.ai.orange.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The supervisor, {@code deploy/vps/orange-deployer} (R7 spec §5.6, §7): {@code deploy/vps/test/deployer-test.sh}
 * runs it against a fake systemctl, a fake health endpoint and ntfy, and Postgres from here with orange's migrations,
 * reached through {@code docker exec} as on the VPS. Skipped without bash, python3, a Docker daemon or the Docker CLI
 * ({@code flock} and {@code timeout} are not needed: without them the supervisor does the same through python3).
 */
class DeployerScriptIT {

    static final Path SCRIPT = Path.of("..", "deploy", "vps", "test", "deployer-test.sh").toAbsolutePath().normalize();
    static final long TIMEOUT_MINUTES = 10;

    @TempDir Path tmp;

    @BeforeAll
    static void needsTools() {
        for (String tool : new String[] {"bash", "python3"}) {
            assumeTrue(runs(tool, "--version"), tool + " is not installed");
        }
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no Docker daemon");
        // The script reaches Postgres with docker exec: the CLI must talk to the daemon, not only exist.
        assumeTrue(runs("docker", "version"), "the docker CLI is not installed or does not reach the daemon");
        assertThat(SCRIPT).exists();
    }

    @Test
    void supervisorSwapsChecksAndRollsBack() throws Exception {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                .withDatabaseName("orange").withUsername("orange").withPassword("secret")) {
            postgres.start();
            Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration").load().migrate();

            Path output = tmp.resolve("deployer-test.out");
            ProcessBuilder b = new ProcessBuilder("bash", SCRIPT.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile());
            b.environment().put("PG_CONTAINER", postgres.getContainerId());
            Process p = b.start();
            boolean ended = p.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (!ended) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
            }
            String out = Files.readString(output, StandardCharsets.UTF_8);
            System.out.println(out);
            assertThat(ended).as("the script ends within %d minutes:%n%s", TIMEOUT_MINUTES, out).isTrue();
            assertThat(out).doesNotContain("FAIL").contains("all passed");
            assertThat(p.exitValue()).as(out).isZero();
        }
    }

    private static boolean runs(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
