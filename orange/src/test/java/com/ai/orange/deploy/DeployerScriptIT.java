package com.ai.orange.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The supervisor, {@code deploy/vps/orange-deployer} (R7 spec §5.6, §7): {@code deploy/vps/test/deployer-test.sh}
 * runs it against a fake systemctl, a fake health endpoint and ntfy, and Postgres from here with orange's migrations,
 * reached through {@code docker exec} as on the VPS. Skipped without bash, python3 or the Docker CLI ({@code flock}
 * is not needed: without it the supervisor locks through python3's {@code fcntl.flock}, the same lock).
 */
@Testcontainers
class DeployerScriptIT {

    static final Path SCRIPT = Path.of("..", "deploy", "vps", "test", "deployer-test.sh").toAbsolutePath().normalize();

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                    .withDatabaseName("orange").withUsername("orange").withPassword("secret");

    @BeforeAll
    static void needsTools() {
        for (String tool : new String[] {"bash", "python3", "docker"}) {
            assumeTrue(runs(tool, "--version"), tool + " is not installed");
        }
        assertThat(SCRIPT).exists();
    }

    @Test
    void supervisorSwapsChecksAndRollsBack() throws Exception {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();

        ProcessBuilder b = new ProcessBuilder("bash", SCRIPT.toString()).redirectErrorStream(true);
        b.environment().put("PG_CONTAINER", POSTGRES.getContainerId());
        Process p = b.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(10, TimeUnit.MINUTES)).as("the script ends").isTrue();
        System.out.println(out);
        assertThat(out).doesNotContain("FAIL").contains("all passed");
        assertThat(p.exitValue()).as(out).isZero();
    }

    private static boolean runs(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
