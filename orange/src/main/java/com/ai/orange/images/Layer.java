package com.ai.orange.images;

import com.ai.orange.harness.container.DockerCommand;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * orange's layer, the part of every worker image that is orange's: its text with the entrypoint script put
 * in where the layer says {@code # @ENTRY@}, and the pins the layer installs.
 *
 * @param text                the layer with the entrypoint resolved
 * @param claudeVersion       the Claude Code version it installs
 * @param dockerStaticVersion Docker's static binaries of the docker variant
 * @param dockerStaticSha256  the checksum of their archive
 * @param buildxVersion       the buildx plugin of the docker variant
 * @param buildxSha256        the checksum of its binary
 * @param uidGid              the agent user's {@code uid:gid}
 */
public record Layer(String text, String claudeVersion, String dockerStaticVersion, String dockerStaticSha256,
                    String buildxVersion, String buildxSha256, String uidGid) {

    public static final String ENTRY_MARKER = "# @ENTRY@";

    /** Puts {@code entry} where the layer says {@code # @ENTRY@}, the way {@code worker/build.sh} does. */
    public static String resolveEntry(String layer, String entry) {
        if (!layer.contains(ENTRY_MARKER)) throw new IllegalStateException("the layer has no " + ENTRY_MARKER);
        String copy = "COPY --chmod=0755 <<'ORANGE_ENTRY_EOF' " + DockerCommand.ENTRY + "\n" + entry
                + (entry.endsWith("\n") ? "" : "\n") + "ORANGE_ENTRY_EOF";
        return layer.replace(ENTRY_MARKER, copy);
    }

    /** Reads the layer and the entrypoint script from the classpath. */
    public static String load(String layerResource, String entryResource) {
        return resolveEntry(resource(layerResource), resource(entryResource));
    }

    private static String resource(String name) {
        String path = name.startsWith("/") ? name : "/" + name;
        try (InputStream in = Layer.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("missing on the classpath: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
