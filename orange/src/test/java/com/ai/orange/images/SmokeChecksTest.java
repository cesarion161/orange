package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.harness.container.ContainerSpec;
import com.ai.orange.harness.container.DockerCommand;
import com.ai.orange.harness.container.RunnerProperties;
import com.ai.orange.run.DockerEvidence;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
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

    static final ContainerRuntime.Result NEVER_STARTED = new ContainerRuntime.Result(127,
            "docker: Error response from daemon: runc create failed: unable to start container process", false);

    /** A docker that answers, whose {@code home} check gets these results in turn; every other check passes. */
    static ContainerRuntime docker(List<String> names, ContainerRuntime.Result... home) throws Exception {
        ContainerRuntime containers = Mockito.mock(ContainerRuntime.class);
        Mockito.when(containers.settings()).thenReturn(SETTINGS);
        Mockito.when(containers.user()).thenReturn("1000:1000");
        Mockito.when(containers.answers()).thenReturn(true);
        Iterator<ContainerRuntime.Result> homes = List.of(home).iterator();
        Mockito.when(containers.run(Mockito.any(), Mockito.any())).thenAnswer(call -> {
            ContainerSpec c = call.getArgument(0);
            names.add(c.name());
            String command = String.join(" ", c.command());
            if (command.contains("orange-smoke")) return homes.next();
            if (command.endsWith("exit 7")) return new ContainerRuntime.Result(7, "", true);
            if (command.endsWith("--version")) return new ContainerRuntime.Result(0, "2.1.322 (Claude Code)", true);
            return new ContainerRuntime.Result(0, command.equals("id -u") ? "1000" : "", true);
        });
        return containers;
    }

    static Optional<String> plain(ContainerRuntime containers) throws Exception {
        return new SmokeChecks(containers, "2.1.322", true, UUID.randomUUID(), "w1").plain("orange-project-1:plain-1");
    }

    @Test
    void aContainerDockerFailedToStartIsTriedOnceMore() throws Exception {
        List<String> names = new ArrayList<>();

        assertThat(plain(docker(names, NEVER_STARTED, new ContainerRuntime.Result(0, "", true)))).isEmpty();

        assertThat(names).as("a container of its own for the second try").hasSize(7).doesNotHaveDuplicates();
    }

    @Test
    void anImageWhoseContainersNeverStartFails() throws Exception {
        assertThat(plain(docker(new ArrayList<>(), NEVER_STARTED, NEVER_STARTED))).hasValueSatisfying(why ->
                assertThat(why).startsWith("smoke: home (exit 127, orange's entrypoint never ran)")
                        .contains("runc create failed"));
    }

    @Test
    void aCheckThatRanAndFailedIsNotTriedAgain() throws Exception {
        List<String> names = new ArrayList<>();

        assertThat(plain(docker(names, new ContainerRuntime.Result(127, "no such command", true))))
                .hasValueSatisfying(why -> assertThat(why).startsWith("smoke: home (exit 127)"));

        assertThat(names).hasSize(6);
    }
}
