package com.ai.orange.images;

import com.ai.orange.images.WorkerImage.Variant;
import java.util.Optional;

/**
 * The Dockerfile of a project image (spec §6.3): {@code FROM}, the repo's own layers as root, then orange's
 * layer, so a fragment cannot replace what orange installs. Pure.
 */
public final class WorkerDockerfile {

    /** Where the docker variant's static binaries go in the layer. */
    static final String VARIANT_MARKER = "# @VARIANT@";

    private WorkerDockerfile() {}

    /** Why a {@code .orange/worker.Dockerfile} cannot be used; empty when it can. */
    public static Optional<String> refusal(String fragment) {
        if (fragment == null) return Optional.empty();
        for (var i : DockerfileText.parse(fragment)) {
            if (i.name().equals("FROM")) {
                return Optional.of(".orange/worker.Dockerfile has a FROM: it holds only the layers added to the base image"
                        + " (set worker-image to change the base)");
            }
        }
        return Optional.empty();
    }

    /** {@code d} is kept for the signature of the plan: the Dockerfile is a function of the rest. */
    public static String render(Detection d, String fragmentOrNull, Variant v, Layer layer, String fromRef) {
        Optional<String> bad = refusal(fragmentOrNull);
        if (bad.isPresent()) throw new IllegalArgumentException(bad.get());
        StringBuilder sb = new StringBuilder();
        sb.append("FROM ").append(fromRef).append('\n');
        if (fragmentOrNull != null && !fragmentOrNull.isBlank()) {
            sb.append("USER root\n").append(fragmentOrNull);
            if (!fragmentOrNull.endsWith("\n")) sb.append('\n');
        }
        String text = layerText(v, layer);
        sb.append(text);
        if (!text.endsWith("\n")) sb.append('\n');
        return sb.toString();
    }

    private static String layerText(Variant v, Layer layer) {
        String[] uidGid = layer.uidGid().split(":", 2);
        String t = layer.text()
                .replaceAll("(?m)^ARG CLAUDE_CODE_VERSION=.*$", "ARG CLAUDE_CODE_VERSION=" + java.util.regex.Matcher.quoteReplacement(layer.claudeVersion()))
                .replaceAll("(?m)^ARG AGENT_UID=.*$", "ARG AGENT_UID=" + java.util.regex.Matcher.quoteReplacement(uidGid[0]))
                .replaceAll("(?m)^ARG AGENT_GID=.*$", "ARG AGENT_GID=" + java.util.regex.Matcher.quoteReplacement(uidGid.length > 1 ? uidGid[1] : uidGid[0]));
        if (v == Variant.DOCKER) {
            if (!t.contains(VARIANT_MARKER)) throw new IllegalStateException("the layer has no " + VARIANT_MARKER);
            return t.replace(VARIANT_MARKER, dockerBlock(layer));
        }
        return t.replace(VARIANT_MARKER + "\n", "");
    }

    private static final String BUILDX_DIR = "/usr/local/libexec/docker/cli-plugins";
    private static final String BUILDX_PATH = BUILDX_DIR + "/docker-buildx";

    private static String dockerBlock(Layer l) {
        // Docker publishes one archive per architecture; the hosts that build are x86_64.
        String url = "https://download.docker.com/linux/static/stable/x86_64/docker-" + l.dockerStaticVersion() + ".tgz";
        String buildxUrl = "https://github.com/docker/buildx/releases/download/v" + l.buildxVersion()
                + "/buildx-v" + l.buildxVersion() + ".linux-amd64";
        return "RUN apt-get update \\\n"
                + " && apt-get install -y --no-install-recommends iptables \\\n"
                // entry's setpriv: in util-linux on older releases, a package of its own on newer ones.
                + " && { command -v setpriv >/dev/null 2>&1"
                + " || apt-get install -y --no-install-recommends setpriv; } \\\n"
                + " && command -v setpriv >/dev/null \\\n"
                + " && rm -rf /var/lib/apt/lists/*\n"
                + "RUN curl -fsSL -o /tmp/docker.tgz " + url + " \\\n"
                + " && echo \"" + l.dockerStaticSha256() + "  /tmp/docker.tgz\" | sha256sum -c - \\\n"
                + " && tar -xzf /tmp/docker.tgz --strip-components=1 -C /opt/orange/bin \\\n"
                + " && rm /tmp/docker.tgz\n"
                // The docker CLI's static archive has no buildx: without it `docker build` is the legacy builder,
                // which refuses heredocs and --chmod. A system-wide plugin dir, so the agent user finds it too.
                + "RUN mkdir -p " + BUILDX_DIR + " \\\n"
                + " && curl -fsSL -o " + BUILDX_PATH + " " + buildxUrl + " \\\n"
                + " && echo \"" + l.buildxSha256() + "  " + BUILDX_PATH + "\" | sha256sum -c - \\\n"
                + " && chmod 0755 " + BUILDX_PATH;
    }
}
