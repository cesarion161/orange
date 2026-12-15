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
        assertThat(s).contains("--check-only", "status --porcelain", "status --porcelain --ignored -- orange/src",
                "BASE=orange-e2e-base", "merge-base --is-ancestor HEAD \"origin/$BASE\"", "fetch");
        int build = s.indexOf("gradlew");
        assertThat(build).isPositive();
        assertThat(s.indexOf("status --porcelain")).isLessThan(build);
        assertThat(s.indexOf("--ignored")).isLessThan(build);
        assertThat(s.indexOf("merge-base --is-ancestor")).isLessThan(build);
        // --check-only leaves before the build, the copy and ssh.
        assertThat(s.indexOf("CHECK_ONLY\" = 1")).isPositive().isLessThan(build)
                .isLessThan(s.indexOf("rsync"));
    }

    @Test
    void deployShUploadsUnderSetupsOwnNameWithItsShaAndHead() throws IOException {
        String s = read(DEPLOY_SH);
        assertThat(s).contains("\"$HOST:/opt/orange/orange.jar.laptop\"",
                "ORANGE_DEPLOY_HEAD=$HEAD_SHA", "ORANGE_JAR_SHA256=$JAR_SHA");
        // orange.jar.new is the supervisor's staging name; the laptop never writes it, nor the record itself.
        assertThat(s).doesNotContain("orange.jar.new\"", "INSERT INTO deploys");
    }

    @Test
    void setupRecordsTheLaptopDeployUnderTheHoldOnceHealthy() throws IOException {
        String s = read(SETUP_SH);
        int swap = s.indexOf("mv -f \"$LAPTOP_JAR\" \"$OPT/orange.jar\"");
        int sha = s.indexOf("[ \"$got\" = \"$LAPTOP_SHA\" ]");
        int healthy = s.indexOf("fail \"orange is not healthy\"");
        int record = s.indexOf("INSERT INTO deploys");
        int deployed = s.indexOf("\"$OPT/DEPLOYED\"");
        int release = s.indexOf("\nrelease_deployer\n");
        int checks = s.indexOf("say \"checks\"");
        assertThat(List.of(swap, sha, healthy, record, deployed, release, checks)).allMatch(i -> i > 0);
        assertThat(s.indexOf("\nhold_deployer\n")).isLessThan(sha);
        assertThat(sha).isLessThan(swap);
        assertThat(healthy).isLessThan(record);
        assertThat(record).isLessThan(deployed);
        assertThat(deployed).isLessThan(s.indexOf("say \"the memory budget\"")).isLessThan(release);
        assertThat(release).isLessThan(checks);
        String sql = s.substring(s.indexOf("BEGIN;", healthy), s.indexOf("COMMIT;", healthy));
        assertThat(sql).contains(
                "SET status = 'superseded', note = 'a laptop deploy replaced it'",
                "WHERE status IN ('approved', 'verifying', 'building', 'built', 'draining', 'ready', 'deploying')",
                "DELETE FROM settings WHERE key = 'deploy_hold'",
                "d.status = 'rollback_failed'",
                "VALUES (NULL, :'head', 'laptop',");
        assertThat(s).contains("-v head=\"$LAPTOP_HEAD\"",
                "docker exec -i \"$PG_CONTAINER\" psql -U orange -d orange -v ON_ERROR_STOP=1",
                "PG_CONTAINER=orange-postgres-1");
        // A dead tick's phase goes with its superseded row, once the record is written.
        assertThat(s.indexOf("rm -f \"$DEPLOYER_STATE/phase\"", record)).isGreaterThan(deployed).isLessThan(release);
        // setup no longer takes the supervisor's staging file.
        assertThat(s).doesNotContain("mv -f \"$OPT/orange.jar.new\"");
    }

    @Test
    void setupRefusesWhileTheSupervisorRestoresOrLeftOrangeStopped() throws IOException {
        String s = read(SETUP_SH);
        int hold = s.indexOf("\nhold_deployer\n");
        int refuse = s.indexOf("restoring|leave_stopped)");
        int marker = s.indexOf("[ ! -e \"$DEPLOYER_STATE/restoring\" ]");
        assertThat(hold).isPositive();
        // Under the lock (no tick writes the phase meanwhile), and before anything that stops or starts orange.
        assertThat(refuse).isGreaterThan(hold).isLessThan(s.indexOf("compose up -d --wait"));
        assertThat(marker).isGreaterThan(hold).isLessThan(s.indexOf("compose up -d --wait"));
        assertThat(s.substring(refuse, marker)).contains("fail \"the supervisor left a deploy", "deploy/README.md");
        String service = read(DEPLOY.resolve("vps/orange.service"));
        assertThat(service).contains("ConditionPathExists=!/var/lib/orange-deployer/restoring");
        String deployer = read(DEPLOY.resolve("vps/orange-deployer"));
        assertThat(deployer).contains("RESTORING=${RESTORING:-$STATE_DIR/restoring}", ": > \"$RESTORING\"",
                "rm -f \"$RESTORING\"");
    }

    @Test
    void claudeAtPinMatchesTheWholeVersion() throws IOException {
        String s = read(SETUP_SH);
        String fn = s.substring(s.indexOf("claude_at_pin() {"), s.indexOf("\n}\n", s.indexOf("claude_at_pin() {")));
        assertThat(fn).contains("== *\" $CLAUDE_CODE_VERSION \"* ]]").doesNotContain("grep -F \"$CLAUDE");
    }

    @Test
    void setupInstallsTheSupervisorAndChecksIt() throws IOException {
        String s = read(SETUP_SH);
        assertThat(s).contains(
                "/usr/local/sbin/orange-deployer",
                "orange-deployer.service", "orange-deployer.timer",
                "/var/lib/orange-deployer",
                "/var/log/orange",
                "bash -n",
                "pg_dump --version", "pg_restore --version");
        assertThat(s).containsPattern("-o root -g root -m 0755 \"\\$OPT\" \"\\$OPT/releases\"");
        assertThat(s).containsPattern("-o root -g root -m 0700 \"\\$DEPLOYER_STATE\" \"\\$DEPLOYER_STATE/dumps\"");
    }

    @Test
    void setupStartsTheTimerOnlyWhenItWasOnOrIsNew() throws IOException {
        String s = read(SETUP_SH);
        assertThat(s).contains(
                "[ ! -f /etc/systemd/system/orange-deployer.timer ] || systemctl is-enabled -q orange-deployer.timer",
                "if [ \"$DEPLOYER_WANTED\" = 1 ]; then systemctl enable --now orange-deployer.timer");
        // Every enable and the active/enabled checks are under DEPLOYER_WANTED.
        String checks = s.substring(s.indexOf("say \"checks\""));
        int wanted = checks.indexOf("if [ \"$DEPLOYER_WANTED\" = 1 ]; then");
        assertThat(wanted).isPositive().isLessThan(checks.indexOf("is-active orange-deployer.timer"));
        assertThat(checks).contains("stays disabled, as the user left it");
        Matcher m = Pattern.compile("(?m)^(?!\\s*echo)[^#\\n]*systemctl enable[^\\n]*orange-deployer\\.timer").matcher(s);
        int enables = 0;
        while (m.find()) {
            enables++;
            String before = s.substring(Math.max(0, m.start() - 120), m.end());
            assertThat(before).as("enable at %d", m.start()).contains("DEPLOYER_WANTED\" = 1");
        }
        assertThat(enables).isEqualTo(2);
    }

    @Test
    void theEnvKeysAreTheSupervisorsPaths() throws IOException {
        String s = read(SETUP_SH);
        String deployer = read(DEPLOY.resolve("vps/orange-deployer"));
        // Written every time (env.update), never only once.
        assertThat(s).contains("\"ORANGE_DEPLOY_RELEASES_DIR\": h + \"/releases\",",
                "\"ORANGE_DEPLOY_DEPLOYED_FILE\": \"/opt/orange/DEPLOYED\",", "HOME_DIR=/var/lib/orange\n",
                "OPT=/opt/orange\n");
        assertThat(s).doesNotContain("setdefault(\"ORANGE_DEPLOY");
        assertThat(deployer).contains("RELEASES_IN=${RELEASES_IN:-/var/lib/orange/releases}",
                "OPT=${OPT:-/opt/orange}", "\"$OPT/DEPLOYED\"");
    }

    @Test
    void setupHoldsTheSupervisorWhileItSwapsTheJar() throws IOException {
        String s = read(SETUP_SH);
        int hold = s.indexOf("\nhold_deployer\n");
        int swap = s.indexOf("mv -f \"$LAPTOP_JAR\" \"$OPT/orange.jar\"");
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
    void setupNeverFollowsALinkInOrangesHome() throws IOException {
        String s = read(SETUP_SH);
        // orange's directories go through orange-dirs.py only, releases among them.
        assertThat(s).doesNotContainPattern("install -d -o orange");
        assertThat(s).containsPattern("orange_dirs 0750 [^\\n]*\\\\\\n\\s*\"\\$HOME_DIR/releases\"");
        assertThat(s).contains("orange_dirs 0750 \"$HOME_DIR\"\n", "\"$HOME_DIR/runs\" \"$HOME_DIR/worktrees\" \"$HOME_DIR/repos\" \"$HOME_DIR/logs\" \"$MIRROR_DIR\"");
        // Root writes nothing into orange's home itself: no chown, chmod or redirect onto a path in it.
        for (String line : s.split("\n")) {
            String code = line.strip();
            if (code.startsWith("#")) continue;
            assertThat(code).as(line).doesNotContainPattern("(chown|chmod)[^|;&]*\\$(HOME_DIR|MIRROR_DIR)");
            assertThat(code).as(line).doesNotContainPattern("(^|[^'])> ?\"\\$HOME_DIR");
        }
    }

    @Test
    void theWorkerBuildLogIsOrangesOwn() throws IOException {
        String s = read(SETUP_SH);
        // A log root left from an earlier setup is removed by orange (logs/ is orange's) before orange writes its own.
        assertThat(s).contains("sudo -u orange -H bash -c \"cd '$OPT/worker' && rm -f '$HOME_DIR/logs/worker-build.log'"
                + " && ./build.sh > '$HOME_DIR/logs/worker-build.log' 2>&1\"");
        assertThat(s).contains("\"$ETC/worker-inputs\"").doesNotContain(".worker-inputs");
    }

    @Test
    void rootInstallsClaudeItselfAndNeverRunsIt() throws IOException {
        String s = read(SETUP_SH);
        assertThat(s).contains("CLAUDE_RELEASES=https://downloads.claude.ai/claude-code-releases",
                "\"$CLAUDE_RELEASES/$CLAUDE_CODE_VERSION/manifest.json\"",
                "\"$CLAUDE_RELEASES/$CLAUDE_CODE_VERSION/linux-x64/claude\"",
                "| sha256sum -c --quiet -",
                "install -o root -g root -m 0755 \"$CLAUDE_DL/claude\" /usr/local/bin/claude.new");
        // Nothing read from orange's home, no installer run as orange, and claude runs only as orange.
        assertThat(s).doesNotContain("readlink -f \"$HOME_DIR", ".local/bin/claude", "install.sh");
        for (String line : s.split("\n")) {
            String code = line.strip();
            if (code.startsWith("#") || !code.contains("/usr/local/bin/claude --version")) continue;
            assertThat(code).as(line).contains("sudo -u orange");
        }
        assertThat(s.indexOf("sha256sum -c --quiet - \\\n    || fail \"Claude Code"))
                .isPositive().isLessThan(s.indexOf("/usr/local/bin/claude.new"));
    }

    @Test
    void orangeDirsSaysWhatStandsInTheWay() throws Exception {
        assumeTrue(runs(tmp, "python3", "--version") == 0, "python3 is not installed");
        Path helper = DEPLOY.resolve("vps/orange-dirs.py");
        String uid = String.valueOf(Files.getAttribute(tmp, "unix:uid"));
        String gid = String.valueOf(Files.getAttribute(tmp, "unix:gid"));
        // A directory orange made unreadable: open() is refused (EACCES), which is no access, not "not a directory".
        Path locked = Files.createDirectory(tmp.resolve("locked"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            Process p = new ProcessBuilder("python3", "-I", helper.toString(), uid, gid, "0750", locked.toString())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).isEqualTo(1);
            assertThat(out).contains("orange-dirs:", "no access").doesNotContain("Traceback", "not a directory");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void orangeDirsRefusesALinkOrAFile() throws Exception {
        assumeTrue(runs(tmp, "python3", "--version") == 0, "python3 is not installed");
        Path helper = DEPLOY.resolve("vps/orange-dirs.py");
        String uid = String.valueOf(Files.getAttribute(tmp, "unix:uid"));
        String gid = String.valueOf(Files.getAttribute(tmp, "unix:gid"));
        Path home = Files.createDirectory(tmp.resolve("home"));
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rwx------"));

        // Made, and given the mode.
        assertThat(runs(tmp, "python3", "-I", helper.toString(), uid, gid, "0750", home.resolve("releases").toString()))
                .isZero();
        assertThat(Files.isDirectory(home.resolve("releases"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(home.resolve("releases"))))
                .isEqualTo("rwxr-x---");

        // A link where a directory should be: refused, and what it points at is left alone.
        Path link = Files.createSymbolicLink(home.resolve("runs"), outside);
        assertThat(runs(tmp, "python3", "-I", helper.toString(), uid, gid, "0755", link.toString())).isNotZero();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(outside))).isEqualTo("rwx------");

        // A file where a directory should be: refused.
        Path file = Files.writeString(home.resolve("logs"), "x");
        assertThat(runs(tmp, "python3", "-I", helper.toString(), uid, gid, "0750", file.toString())).isNotZero();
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
        Files.writeString(repo.resolve(".gitignore"), "*.local\n");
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

        // An ignored file under orange/src: refused (it would go into the jar); ignored elsewhere: fine.
        Files.createDirectories(repo.resolve("orange/src"));
        Files.createDirectories(repo.resolve("orange/build"));
        Files.writeString(repo.resolve("orange/build/out.local"), "z");
        assertThat(checkOnly(repo)).isZero();
        Files.writeString(repo.resolve("orange/src/secret.local"), "z");
        assertThat(checkOnly(repo)).isNotZero();
        Files.delete(repo.resolve("orange/src/secret.local"));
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
