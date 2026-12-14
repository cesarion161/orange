package com.ai.orange.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deploy scripts (R7 spec §5.3, §5.6): {@code deploy/vps/setup.sh} installs the supervisor and checks it, and
 * {@code deploy/deploy.sh} deploys only a clean head that is on {@code origin/orange-e2e-base} and leaves a record.
 * Static checks on the scripts' text, and {@code deploy.sh --check-only} run in a throwaway git repository with a
 * bare "origin". Offline and fast: no ssh, no Docker.
 */
class DeployScriptsTest {

    static final Path DEPLOY = Path.of("..", "deploy").toAbsolutePath().normalize();
    static final Path DEPLOY_SH = DEPLOY.resolve("deploy.sh");
    static final Path SETUP_SH = DEPLOY.resolve("vps/setup.sh");

    @TempDir Path tmp;

    @Test
    void deployShRefusesBeforeAnyBuild() throws IOException {
        String s = read(DEPLOY_SH);
        assertThat(s).contains("--check-only", "status --porcelain",
                "merge-base --is-ancestor HEAD origin/orange-e2e-base", "fetch");
        int build = s.indexOf("gradlew");
        assertThat(build).isPositive();
        assertThat(s.indexOf("status --porcelain")).isLessThan(build);
        assertThat(s.indexOf("merge-base --is-ancestor")).isLessThan(build);
        // --check-only leaves before the build, the copy and ssh.
        assertThat(s.indexOf("CHECK_ONLY\" = 1")).isPositive().isLessThan(build)
                .isLessThan(s.indexOf("rsync"));
    }

    @Test
    void deployShLeavesARecordAfterAHealthyDeploy() throws IOException {
        String s = read(DEPLOY_SH);
        int setup = s.indexOf("setup.sh\"");
        assertThat(setup).isPositive();
        assertThat(s.lastIndexOf("/opt/orange/DEPLOYED")).isGreaterThan(setup);
        assertThat(s).contains("'laptop'", "-v head=", ":'head'",
                // the supervisor's psql path
                "docker exec -i orange-postgres-1 psql -U orange -d orange -v ON_ERROR_STOP=1");
    }

    @Test
    void setupInstallsTheSupervisorAndChecksIt() throws IOException {
        String s = read(SETUP_SH);
        assertThat(s).contains(
                "/usr/local/sbin/orange-deployer",
                "orange-deployer.service", "orange-deployer.timer",
                "enable --now orange-deployer.timer",
                "is-active orange-deployer.timer",
                "/var/lib/orange-deployer",
                "/var/log/orange",
                "bash -n",
                "ORANGE_DEPLOY_RELEASES_DIR", "ORANGE_DEPLOY_DEPLOYED_FILE",
                "pg_dump --version", "pg_restore --version");
        assertThat(s).containsPattern("-o orange -g orange -m 0750 \"\\$HOME_DIR/releases\"");
        assertThat(s).containsPattern("-o root -g root -m 0755 \"\\$OPT\" \"\\$OPT/releases\"");
        assertThat(s).containsPattern("-o root -g root -m 0700 \"\\$DEPLOYER_STATE\" \"\\$DEPLOYER_STATE/dumps\"");
        // The env keys are written once: a value already set stays.
        assertThat(s).contains("env.setdefault(\"ORANGE_DEPLOY_RELEASES_DIR\"",
                "env.setdefault(\"ORANGE_DEPLOY_DEPLOYED_FILE\"");
    }

    @Test
    void setupHoldsTheSupervisorWhileItSwapsTheJar() throws IOException {
        String s = read(SETUP_SH);
        int hold = s.indexOf("\nhold_deployer\n");
        int swap = s.indexOf("mv -f \"$OPT/orange.jar.new\" \"$OPT/orange.jar\"");
        int compose = s.indexOf("compose up -d --wait");
        assertThat(hold).isPositive();
        assertThat(swap).isPositive();
        // Held before anything that can stop orange or Postgres, and so before the swap.
        assertThat(hold).isLessThan(compose).isLessThan(swap).isLessThan(s.indexOf("systemctl restart docker"));
        assertThat(s).contains("systemctl stop orange-deployer.timer", "flock -w", "/run/orange-deployer.lock");
        // On a failed setup the EXIT trap starts the timer again.
        String trap = s.substring(s.indexOf("on_exit() {"), s.indexOf("trap on_exit EXIT"));
        assertThat(trap).contains("release_deployer");
    }

    @Test
    void nothingHostSpecific() throws IOException {
        Pattern ipv4 = Pattern.compile("\\b(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\b");
        for (Path f : List.of(DEPLOY_SH, SETUP_SH, DEPLOY.resolve("vps/orange-deployer"),
                DEPLOY.resolve("vps/orange-deployer.service"), DEPLOY.resolve("vps/orange-deployer.timer"))) {
            String s = read(f);
            assertThat(s).as(f.toString()).doesNotContainIgnoringCase(".ts.net");
            Matcher m = ipv4.matcher(s);
            List<String> found = new ArrayList<>();
            while (m.find()) {
                int a = Integer.parseInt(m.group(1));
                int b = Integer.parseInt(m.group(2));
                boolean fine = a == 127 || a == 10 || a == 0 || (a == 172 && b >= 16 && b < 32)
                        || (a == 192 && b == 168) || m.group().equals("169.254.169.254")
                        || m.group().equals("100.100.100.100");
                if (!fine) found.add(m.group());
            }
            assertThat(found).as("addresses in %s", f).isEmpty();
        }
    }

    @Test
    void deployShRefusesDirtyTree() throws Exception {
        assumeTrue(runs(tmp, "git", "--version") == 0, "git is not installed");
        assumeTrue(runs(tmp, "bash", "--version") == 0, "bash is not installed");
        Path origin = tmp.resolve("origin.git");
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve("deploy"));
        assertThat(runs(tmp, "git", "init", "-q", "--bare", origin.toString())).isZero();
        assertThat(runs(repo, "git", "init", "-q", "-b", "work")).isZero();
        Path script = repo.resolve("deploy/deploy.sh");
        Files.copy(DEPLOY_SH, script);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(git(repo, "add", "-A")).isZero();
        assertThat(git(repo, "commit", "-q", "-m", "first")).isZero();
        assertThat(git(repo, "remote", "add", "origin", origin.toString())).isZero();
        assertThat(git(repo, "push", "-q", "origin", "HEAD:refs/heads/orange-e2e-base")).isZero();

        // Clean and on origin/orange-e2e-base: passes.
        assertThat(checkOnly(repo)).isZero();

        // An untracked file: refused.
        Files.writeString(repo.resolve("stray.txt"), "x");
        assertThat(checkOnly(repo)).isNotZero();
        Files.delete(repo.resolve("stray.txt"));

        // A tracked change: refused.
        Files.writeString(script, "\n# edited\n", java.nio.file.StandardOpenOption.APPEND);
        assertThat(checkOnly(repo)).isNotZero();
        assertThat(git(repo, "checkout", "-q", "--", "deploy/deploy.sh")).isZero();
        assertThat(checkOnly(repo)).isZero();

        // A commit that is not pushed: refused.
        Files.writeString(repo.resolve("more.txt"), "y");
        assertThat(git(repo, "add", "-A")).isZero();
        assertThat(git(repo, "commit", "-q", "-m", "second")).isZero();
        assertThat(checkOnly(repo)).isNotZero();

        // Pushed: passes, the fetch sees it.
        assertThat(git(repo, "push", "-q", "origin", "HEAD:refs/heads/orange-e2e-base")).isZero();
        assertThat(checkOnly(repo)).isZero();
    }

    private int checkOnly(Path repo) throws Exception {
        return runs(tmp, "bash", repo.resolve("deploy/deploy.sh").toString(), "--check-only");
    }

    private int git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com",
                "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"));
        cmd.addAll(List.of(args));
        return runs(dir, cmd.toArray(String[]::new));
    }

    private static int runs(Path dir, String... command) throws Exception {
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("timed out: " + String.join(" ", command));
        }
        if (!out.isBlank()) System.out.println(String.join(" ", command) + ":\n" + out);
        return p.exitValue();
    }

    private static String read(Path p) throws IOException {
        assertThat(p).exists();
        return Files.readString(p, StandardCharsets.UTF_8);
    }
}
