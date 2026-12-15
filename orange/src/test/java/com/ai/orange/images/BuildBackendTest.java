package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.images.BuildBackend.BuildArgs;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The sysbox builder's command line and script, read without running them (the live check is SysboxLiveIT). */
class BuildBackendTest {

    static final UUID RUN = UUID.fromString("01900000-0000-7000-8000-0000000000aa");
    static final String TAG = "orange-project-000000aa:plain-0123456789abcdef";

    static RunnerProperties.Container settings(String mirror) {
        RunnerProperties.Container d = RunnerProperties.Container.defaults();
        return new RunnerProperties.Container(d.docker(), d.image(), d.claudeCommand(), d.network(), d.user(), d.home(),
                d.pidsLimit(), d.volumes(), d.hostAddress(), null, null, mirror, null, null, null, null);
    }

    static List<String> argv(String mirror) {
        BuildArgs args = new BuildArgs(Map.of("VARIANT", "21 bookworm"),
                Map.of("CLAUDE_CODE_VERSION", "2.1.322", "AGENT_UID", "1001", "AGENT_GID", "1002"));
        return BuildBackend.SysboxBackend.argv(RUN, TAG, args, settings(mirror), "w1");
    }

    @Test
    void theBuilderIsASysboxContainerOfThePinnedImageWithItsLimitsAndNoMounts() {
        List<String> a = argv("");

        assertThat(a).startsWith("docker", "run", "--rm", "-i", "--runtime=sysbox-runc", "--pull", "never");
        assertThat(a).doesNotContain("--privileged", "--mount", "--volume", "-v", "--cap-drop");
        assertThat(String.join(" ", a)).doesNotContain("docker.sock");
        assertThat(a).containsSequence("--name", "orange-run-" + RUN + "-build");
        assertThat(a).containsSequence("--label", "orange.run=" + RUN);
        assertThat(a).containsSequence("--network", "orange-runs");
        assertThat(a).containsSequence("--memory", "3g", "--memory-swap", "3g", "--cpus", "3");
        assertThat(a).containsSequence("--entrypoint", "/bin/sh", "orange-builder:local", "-c",
                BuildBackend.SysboxBackend.SCRIPT);
        // The positional parameters: the mirror, the tag, how many flags the base build gets, then each build's.
        int script = a.indexOf(BuildBackend.SysboxBackend.SCRIPT);
        assertThat(a.subList(script + 1, a.size())).containsExactly("orange-build", "", TAG, "2",
                "--build-arg", "VARIANT=21 bookworm",
                "--build-arg", "AGENT_GID=1002", "--build-arg", "AGENT_UID=1001",
                "--build-arg", "CLAUDE_CODE_VERSION=2.1.322");
    }

    @Test
    void theScriptStartsADaemonBuildsTwiceAndSavesTheImage() {
        String s = BuildBackend.SysboxBackend.SCRIPT;
        assertThat(s).contains("tar -xf - -C /ctx");
        assertThat(s).contains("dockerd --registry-mirror=\"$mirror\"");
        assertThat(s).contains("until docker version");
        assertThat(s).contains("docker build --progress=plain --no-cache -f /ctx/Dockerfile.base -t "
                + ImageInputs.BASE_STAGE_TAG);
        assertThat(s).contains("docker build --progress=plain --no-cache -f /ctx/Dockerfile -t");
        assertThat(s).contains("docker save \"$tag\"");
        // Every build's log goes to stderr: stdout is the image alone.
        assertThat(s.lines().filter(l -> l.contains("docker build"))).allMatch(l -> l.endsWith(">&2"));
    }

    @Test
    void aMirrorIsPassedToTheDaemon() {
        assertThat(argv("http://mirror.invalid:5000")).contains("http://mirror.invalid:5000");
    }

    /** The script itself, run by sh with docker and dockerd faked: each build gets exactly its own flags. */
    @Test
    void eachBuildGetsOnlyItsOwnFlags(@TempDir Path dir) throws IOException, InterruptedException {
        Path bin = dir.resolve("bin");
        Files.createDirectories(bin);
        Path calls = dir.resolve("calls");
        script(bin.resolve("docker"), "#!/bin/sh\n[ \"$1\" = version ] && exit 0\n"
                + "for a in \"$@\"; do printf '[%s]' \"$a\" >> " + calls + "; done; echo >> " + calls + "\n");
        script(bin.resolve("dockerd"), "#!/bin/sh\nexit 0\n");
        script(bin.resolve("tar"), "#!/bin/sh\ncat > /dev/null\n");
        script(bin.resolve("mkdir"), "#!/bin/sh\nexit 0\n");
        // The script reads /ctx/Dockerfile.base: point it at the temp dir.
        String text = BuildBackend.SysboxBackend.SCRIPT.replace("/ctx", dir.resolve("ctx").toString())
                .replace("/var/log/orange-dockerd.log", dir.resolve("dockerd.log").toString());
        Files.createDirectories(dir.resolve("ctx"));
        Files.writeString(dir.resolve("ctx/Dockerfile.base"), "FROM x\n");
        List<String> a = argv("");
        List<String> params = a.subList(a.indexOf(BuildBackend.SysboxBackend.SCRIPT) + 1, a.size());
        List<String> cmd = new java.util.ArrayList<>(List.of("sh", "-c", text));
        cmd.addAll(params);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();

        List<String> lines = Files.readAllLines(calls);
        assertThat(lines).hasSize(3);
        assertThat(lines.get(0)).contains("[-t][" + ImageInputs.BASE_STAGE_TAG + "][--build-arg][VARIANT=21 bookworm]")
                .doesNotContain("AGENT_UID");
        assertThat(lines.get(1)).contains("[-t][" + TAG + "][--build-arg][AGENT_GID=1002]")
                .contains("[CLAUDE_CODE_VERSION=2.1.322]").doesNotContain("VARIANT");
        assertThat(lines.get(2)).isEqualTo("[save][" + TAG + "]");
    }

    private static void script(Path p, String text) throws IOException {
        Files.writeString(p, text);
        p.toFile().setExecutable(true);
    }
}
