package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ai.orange.images.WorkerImage.Variant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WorkerDockerfileTest {

    private static final Detection D = new Detection(Detection.Source.DEFAULT, null, null, null, Map.of(), null,
            List.of(), Optional.empty());
    private static final Layer LAYER = new Layer(Layer.load("worker/orange-layer.Dockerfile", "worker/entry"),
            "2.1.322", "29.9.3", "deadbeef", "0.39.1", "cafe", "1234:5678");

    private static List<String> instructions(String text) {
        return DockerfileText.parse(text).stream().map(i -> i.name() + " " + i.args()).toList();
    }

    @Test
    void layerAfterFragment() {
        String text = WorkerDockerfile.render(D, "RUN apt-get install -y maven\n", Variant.PLAIN, LAYER, "node:20");
        assertThat(text).startsWith("FROM node:20\n");
        assertThat(text.indexOf("RUN apt-get install -y maven")).isLessThan(text.lastIndexOf("USER root"));
        List<String> ins = instructions(text);
        int user = ins.size() - 1;
        while (!ins.get(user).startsWith("USER ")) user--;
        assertThat(ins.get(user)).isEqualTo("USER ${AGENT_UID}:${AGENT_GID}");
        assertThat(ins.get(user + 1)).isEqualTo("ENTRYPOINT []");
        assertThat(ins.subList(user + 2, ins.size())).allMatch(s -> s.startsWith("WORKDIR "));
        assertThat(text).contains("ARG AGENT_UID=1234").contains("ARG AGENT_GID=5678")
                .contains("ARG CLAUDE_CODE_VERSION=2.1.322");
        assertThat(text).contains("ENV PATH=/opt/orange/bin:$PATH");
        assertThat(text).contains("/opt/orange/bin/entry").doesNotContain("# @ENTRY@");
    }

    @Test
    void fragmentWithFromRefused() {
        assertThat(WorkerDockerfile.refusal("FROM alpine\nRUN true\n")).isPresent();
        assertThat(WorkerDockerfile.refusal("RUN <<EOF\nFROM x\nEOF\n")).isEmpty();
        assertThat(WorkerDockerfile.refusal(null)).isEmpty();
        assertThatThrownBy(() -> WorkerDockerfile.render(D, "from alpine", Variant.PLAIN, LAYER, "node:20"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dockerVariantAddsBuildx() {
        String docker = WorkerDockerfile.render(D, null, Variant.DOCKER, LAYER, "node:20");
        assertThat(docker)
                .contains("https://github.com/docker/buildx/releases/download/v0.39.1/buildx-v0.39.1.linux-amd64")
                .contains("cafe  /usr/local/libexec/docker/cli-plugins/docker-buildx")
                .contains("chmod 0755 /usr/local/libexec/docker/cli-plugins/docker-buildx");
        assertThat(WorkerDockerfile.render(D, null, Variant.PLAIN, LAYER, "node:20")).doesNotContain("buildx");
    }

    @Test
    void dockerVariantAddsStaticBinariesAndIptables() {
        String docker = WorkerDockerfile.render(D, null, Variant.DOCKER, LAYER, "node:20");
        assertThat(docker).contains("docker-29.9.3.tgz").contains("deadbeef  /tmp/docker.tgz").contains("sha256sum -c")
                .contains("iptables").contains("apt-get install -y --no-install-recommends setpriv");
        String plain = WorkerDockerfile.render(D, null, Variant.PLAIN, LAYER, "node:20");
        assertThat(plain).doesNotContain("docker-29.9.3.tgz").doesNotContain("sha256sum").doesNotContain("iptables");
    }
}
