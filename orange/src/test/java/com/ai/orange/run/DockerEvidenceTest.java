package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The evidence-docker container's command lines (R5 spec §7.2): pure. */
class DockerEvidenceTest {

    static final RunnerProperties.Container SETTINGS = RunnerProperties.Container.defaults();
    static final UUID RUN = UUID.randomUUID();
    static final Path CLONE = Path.of("/var/lib/orange/runs/" + RUN + "/workspace");

    static List<String> startArgv() {
        ContainerSpec spec = DockerEvidence.spec(RUN, "verify", DockerCommand.runName(RUN) + "-docker", CLONE,
                "orange-project-12345678:docker-0123456789abcdef", SETTINGS.limits("evidence-docker"), SETTINGS,
                "1000:1000", "w1");
        return DockerEvidence.startArgv(spec, SETTINGS);
    }

    /** The value after each occurrence of {@code flag}. */
    static List<String> values(List<String> argv, String flag) {
        List<String> found = new ArrayList<>();
        for (int i = 0; i < argv.size() - 1; i++) if (argv.get(i).equals(flag)) found.add(argv.get(i + 1));
        return found;
    }

    @Test
    void startIsSysboxReadOnlyAndLabelled() {
        List<String> a = startArgv();

        assertThat(a).contains("--runtime=sysbox-runc", "-d", "--init");
        assertThat(values(a, "--user")).containsExactly("0");
        assertThat(values(a, "--memory")).containsExactly("4g");
        assertThat(values(a, "--memory-swap")).containsExactly("4g");
        assertThat(values(a, "--cpus")).containsExactly("3");
        assertThat(values(a, "--mount")).singleElement()
                .isEqualTo("type=bind,source=" + CLONE + ",target=" + CLONE + ",readonly");
        assertThat(values(a, "--label")).contains("orange.run=" + RUN);
        assertThat(values(a, "--entrypoint")).containsExactly(DockerCommand.ENTRY);
        assertThat(a).doesNotContain("--privileged", "--cap-drop");
        assertThat(a).noneMatch(arg -> arg.contains("docker.sock"));
        assertThat(values(a, "--env")).contains("ORANGE_DOCKERD=1", "ORANGE_AGENT=1000:1000",
                "ORANGE_WORK_FROM=" + CLONE);
        assertThat(a.subList(a.size() - 3, a.size()))
                .containsExactly("orange-project-12345678:docker-0123456789abcdef", "sleep", "infinity");
    }

    @Test
    void theMirrorGoesToTheDaemonWhenThereIsOne() {
        RunnerProperties.Container mirrored = new RunnerProperties.Container(null, null, null, null, null, null, 4096,
                null, null, null, null, "http://10.0.0.1:5000", null, null, null, null);
        ContainerSpec spec = DockerEvidence.spec(RUN, "verify", "n", CLONE, null, mirrored.limits("evidence-docker"),
                mirrored, "1000:1000", "w1");
        assertThat(values(DockerEvidence.startArgv(spec, mirrored), "--env")).contains("ORANGE_MIRROR=http://10.0.0.1:5000");
        assertThat(values(startArgv(), "--env")).noneMatch(e -> e.startsWith("ORANGE_MIRROR"));
    }

    @Test
    void execCarriesExactlyItsEnvironment() {
        List<String> a = DockerEvidence.execArgv(SETTINGS, "orange-run-x-docker", "1000:1000", "abcdef0123456789",
                "./gradlew test");

        assertThat(a.subList(0, 2)).containsExactly("docker", "exec");
        assertThat(values(a, "-u")).containsExactly("1000:1000");
        assertThat(values(a, "-w")).containsExactly("/work");
        assertThat(values(a, "-e")).containsExactlyInAnyOrder("DOCKER_HOST=unix:///var/run/docker.sock",
                "TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1", "TESTCONTAINERS_RYUK_DISABLED=true",
                "HOME=" + SETTINGS.home(), "ORANGE_NONCE=abcdef0123456789");
        assertThat(Collections.frequency(a, "-e")).isEqualTo(5);
        assertThat(a).doesNotContain("--env", "--env-file", "-i", "--privileged");
        assertThat(a.subList(a.size() - 5, a.size()))
                .containsExactly("orange-run-x-docker", DockerCommand.ENTRY, "sh", "-c", "./gradlew test");
    }

    // What docker 29 prints when docker run fails (captured): the reason, a blank line, the pointer to its help.
    static final String NO_SUCH_IMAGE = "docker: Error response from daemon: No such image: "
            + "orange-project-12345678:docker-0123456789abcdef\n\nRun 'docker run --help' for more information\n";
    static final String OLD_CLI_NO_SUCH_IMAGE = "docker: Error response from daemon: No such image: orange-worker:local.\n"
            + "See 'docker run --help'.\n";
    static final String NO_RUNTIME = "docker: Error response from daemon: unknown or invalid runtime name: "
            + "sysbox-runc\n\nRun 'docker run --help' for more information\n";
    static final String NO_DAEMON = "docker: Cannot connect to the Docker daemon at unix:///var/run/docker.sock. "
            + "Is the docker daemon running?\n\nRun 'docker run --help' for more information\n";

    static DockerEvidence.Failure classify(boolean refused, String output, boolean answers, boolean projectImage) {
        return DockerEvidence.classify(new DockerEvidence.Unavailable("x", refused, output), answers, projectImage);
    }

    @Test
    void dockersReasonIsNotItsHelpPointer() {
        assertThat(DockerEvidence.reason(NO_SUCH_IMAGE)).startsWith("docker: Error response from daemon: No such image");
        assertThat(DockerEvidence.reason(OLD_CLI_NO_SUCH_IMAGE)).contains("No such image: orange-worker:local");
    }

    @Test
    void aMissingProjectImageIsTheImagesAMissingDefaultImagePauses() {
        assertThat(classify(true, NO_SUCH_IMAGE, true, true)).isEqualTo(DockerEvidence.Failure.IMAGE_UNAVAILABLE);
        assertThat(classify(true, OLD_CLI_NO_SUCH_IMAGE, true, false))
                .isEqualTo(DockerEvidence.Failure.CONTAINER_UNAVAILABLE);
        assertThat(classify(true, NO_SUCH_IMAGE, true, false)).isEqualTo(DockerEvidence.Failure.CONTAINER_UNAVAILABLE);
    }

    @Test
    void dockerAwayPausesAndOnlyADaemonThatNeverCameUpIsTheEvidenceContainers() {
        assertThat(classify(true, NO_DAEMON, false, true)).isEqualTo(DockerEvidence.Failure.CONTAINER_UNAVAILABLE);
        assertThat(classify(true, NO_RUNTIME, true, true))
                .isEqualTo(DockerEvidence.Failure.EVIDENCE_DOCKER_UNAVAILABLE);
        assertThat(classify(false, "", true, true)).isEqualTo(DockerEvidence.Failure.EVIDENCE_DOCKER_UNAVAILABLE);
    }
}
