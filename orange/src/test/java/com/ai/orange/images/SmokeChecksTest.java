package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.run.DockerEvidence;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The docker variant's smoke check as docker sees it: pure, its live run is SysboxLiveIT's. */
class SmokeChecksTest {

    static final RunnerProperties.Container SETTINGS = RunnerProperties.Container.defaults();

    static List<String> values(List<String> argv, String flag) {
        List<String> found = new ArrayList<>();
        for (int i = 0; i < argv.size() - 1; i++) if (argv.get(i).equals(flag)) found.add(argv.get(i + 1));
        return found;
    }

    @Test
    void theDockerCheckStartsTheImageUnderSysboxAsRootWithItsDaemon() {
        UUID run = UUID.randomUUID();
        List<String> a = DockerEvidence.startArgv(
                SmokeChecks.dockerSpec(run, "orange-project-12345678:docker-0123456789abcdef", SETTINGS, "1000:1000",
                        "w1"), SETTINGS);

        assertThat(a).contains("--runtime=sysbox-runc", "-d").doesNotContain("--privileged", "--cap-drop");
        assertThat(values(a, "--user")).containsExactly("0");
        assertThat(values(a, "--entrypoint")).containsExactly(DockerCommand.ENTRY);
        assertThat(values(a, "--mount")).as("no clone, nothing of the host").isEmpty();
        assertThat(values(a, "--memory")).containsExactly(SETTINGS.limits("smoke").memory());
        assertThat(values(a, "--label")).contains("orange.run=" + run, "orange.kind=smoke");
        assertThat(values(a, "--env")).contains("ORANGE_DOCKERD=1", "ORANGE_AGENT=1000:1000")
                .noneMatch(e -> e.startsWith("ORANGE_WORK_FROM"));
        assertThat(a).contains("orange-project-12345678:docker-0123456789abcdef");
    }

    @Test
    void theHostBuilderSkipsIt() throws Exception {
        ContainerRuntime containers = Mockito.mock(ContainerRuntime.class);
        SmokeChecks host = new SmokeChecks(containers, "2.1.322", true, UUID.randomUUID(), "w1");

        assertThat(host.dockerSkipped()).isTrue();
        assertThat(host.docker("orange-project-12345678:docker-0123456789abcdef")).isEmpty();
        Mockito.verifyNoInteractions(containers);
    }
}
