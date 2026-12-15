package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.images.WorkerImage.Variant;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImageInputsTest {

    private static final String LAYER_TEXT = "ARG CLAUDE_CODE_VERSION=1\nUSER root\n# @VARIANT@\nUSER 1000:1000\nENTRYPOINT []\n";
    private static final String HINT = "use .orange/worker.Dockerfile or set worker-image";

    @TempDir Path root;

    private static Layer layer() {
        return new Layer(LAYER_TEXT, "2.1.322", "29.9.3", "abc", "0.39.1", "def", "1000:1000");
    }

    private void write(String path, String content) throws IOException {
        Path p = root.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    private static Detection base(String ref) {
        return new Detection(Detection.Source.CONVENTION, ref, null, null, Map.of(), null, List.of(), Optional.empty());
    }

    private Detection devcontainer(String dockerfile, String context) {
        Path dir = root.resolve(".devcontainer");
        return new Detection(Detection.Source.DEVCONTAINER, null, dir, dir.resolve(dockerfile).normalize(), Map.of(),
                dir.resolve(context).normalize(), List.of(), Optional.empty());
    }

    private ImageInputs.Inputs of(Detection d) {
        return ImageInputs.of(root, d, Variant.PLAIN, layer());
    }

    private byte[] tar(ImageInputs.Inputs in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.writeContext(out);
        return out.toByteArray();
    }

    @Test
    void theDefaultTakesNoFragmentAndAFragmentDetectionDoes() throws IOException {
        // R5 final review I5: worker-image default is the way out of a fragment that does not build.
        Detection dflt = new Detection(Detection.Source.DEFAULT, null, null, null, Map.of(), null, List.of(),
                Optional.empty());
        String bare = ImageInputs.of(root, dflt, Variant.DOCKER, layer()).hash();
        write(".orange/worker.Dockerfile", "RUN exit 3\n");
        ImageInputs.Inputs withFragment = ImageInputs.of(root, dflt, Variant.DOCKER, layer());
        assertThat(withFragment.hash()).isEqualTo(bare);
        assertThat(withFragment.shippedPaths()).doesNotContain(ImageInputs.FRAGMENT);
        Detection fragment = ImageDetector.detect(root, null, List.of());
        assertThat(fragment.source()).isEqualTo(Detection.Source.FRAGMENT);
        ImageInputs.Inputs built = ImageInputs.of(root, fragment, Variant.PLAIN, layer());
        assertThat(built.refusal()).isEmpty();
        assertThat(built.shippedPaths()).contains(ImageInputs.FRAGMENT);
    }

    @Test
    void sameFilesSameHash() throws IOException {
        write(".orange/worker.Dockerfile", "RUN true\n");
        write(".orange/a.txt", "a");
        String h = of(base("node:20")).hash();
        assertThat(h).hasSize(64);
        assertThat(of(base("node:20")).hash()).isEqualTo(h);
    }

    @Test
    void aByteChangesTheHash() throws IOException {
        write(".orange/worker.Dockerfile", "RUN true\n");
        write(".orange/a.txt", "a");
        String h = of(base("node:20")).hash();
        write(".orange/a.txt", "b");
        assertThat(of(base("node:20")).hash()).isNotEqualTo(h);
        write(".orange/a.txt", "a");
        write(".orange/worker.Dockerfile", "RUN true \n");
        assertThat(of(base("node:20")).hash()).isNotEqualTo(h);
        assertThat(of(base("node:21")).hash()).isNotEqualTo(h);
    }

    @Test
    void variantChangesTheHash() {
        assertThat(ImageInputs.of(root, base("node:20"), Variant.DOCKER, layer()).hash())
                .isNotEqualTo(of(base("node:20")).hash());
    }

    @Test
    void layerChangesTheHash() {
        String h = of(base("node:20")).hash();
        assertThat(ImageInputs.of(root, base("node:20"), Variant.PLAIN,
                new Layer(LAYER_TEXT, "2.1.323", "29.9.3", "abc", "0.39.1", "def", "1000:1000")).hash()).isNotEqualTo(h);
        assertThat(ImageInputs.of(root, base("node:20"), Variant.PLAIN,
                new Layer(LAYER_TEXT, "2.1.322", "29.9.3", "abc", "0.39.1", "def", "1001:1001")).hash()).isNotEqualTo(h);
        assertThat(ImageInputs.of(root, base("node:20"), Variant.PLAIN,
                new Layer(LAYER_TEXT + "RUN x\n", "2.1.322", "29.9.3", "abc", "0.39.1", "def", "1000:1000")).hash()).isNotEqualTo(h);
        assertThat(ImageInputs.of(root, base("node:20"), Variant.PLAIN,
                new Layer(LAYER_TEXT, "2.1.322", "29.9.3", "abc", "0.40.0", "def", "1000:1000")).hash()).isNotEqualTo(h);
        assertThat(ImageInputs.of(root, base("node:20"), Variant.PLAIN,
                new Layer(LAYER_TEXT, "2.1.322", "29.9.3", "abc", "0.39.1", "fed", "1000:1000")).hash()).isNotEqualTo(h);
    }

    @Test
    void linksAreSkipped() throws IOException {
        write(".orange/worker.Dockerfile", "RUN true\n");
        write(".devcontainer/Dockerfile", "FROM node:20\n");
        write(".devcontainer/plain.txt", "x");
        write("secret", "s");
        Detection d = devcontainer("Dockerfile", ".");
        ImageInputs.Inputs before = of(d);
        Files.createSymbolicLink(root.resolve(".devcontainer/env"), Path.of("/etc/passwd"));
        Files.createSymbolicLink(root.resolve(".orange/x"), Path.of("../secret"));
        ImageInputs.Inputs after = of(d);
        assertThat(after.shippedPaths()).doesNotContain(".devcontainer/env", ".orange/x");
        assertThat(new String(tar(after))).doesNotContain("env").doesNotContain("fragment/x");
        assertThat(after.hash()).isEqualTo(before.hash());
    }

    @Test
    void contextIsItsFolder() throws IOException {
        write(".devcontainer/Dockerfile", "FROM node:20\nCOPY a.txt /a\n");
        write(".devcontainer/a.txt", "a");
        write(".devcontainer/sub/b.txt", "b");
        write("outside.txt", "o");
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", "."));
        assertThat(in.refusal()).isEmpty();
        assertThat(in.shippedPaths()).containsExactlyInAnyOrder(".devcontainer/Dockerfile", ".devcontainer/a.txt",
                ".devcontainer/sub/b.txt");
    }

    @Test
    void outsideContextShipsOnlyCopySources() throws IOException {
        write(".devcontainer/Dockerfile", "FROM node:20\nCOPY package.json scripts/*.sh /x/\n");
        write("package.json", "{}");
        write("scripts/a.sh", "a");
        write("scripts/b.sh", "b");
        write("scripts/c.txt", "c");
        write("src/Main.java", "m");
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", ".."));
        assertThat(in.refusal()).isEmpty();
        assertThat(in.shippedPaths()).containsExactlyInAnyOrder(".devcontainer/Dockerfile", "package.json",
                "scripts/a.sh", "scripts/b.sh");
    }

    private void refused(String dockerfile) throws IOException {
        write(".devcontainer/Dockerfile", dockerfile);
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", ".."));
        assertThat(in.refusal()).as(dockerfile).isPresent();
        assertThat(in.refusal().get()).contains(HINT);
    }

    @Test
    void argInSourceRefused() throws IOException {
        refused("FROM node:20\nARG DIR=x\nCOPY ${DIR}/a /a\n");
    }

    @Test
    void addUrlRefused() throws IOException {
        refused("FROM node:20\nADD https://example.com/a.tgz /a\n");
    }

    @Test
    void copyFromOutsideImageRefused() throws IOException {
        refused("FROM node:20\nCOPY --from=nginx:latest /etc/nginx /n\n");
    }

    @Test
    void copyFromAnEarlierStageIsFine() throws IOException {
        write("package.json", "{}");
        write(".devcontainer/Dockerfile",
                "FROM node:20 AS build\nCOPY package.json /p\nFROM node:20\nCOPY --from=build /p /q\nCOPY --from=0 /p /r\n");
        assertThat(of(devcontainer("Dockerfile", "..")).refusal()).isEmpty();
    }

    @Test
    void escapingTheRepoRefused() throws IOException {
        refused("FROM node:20\nCOPY ../../etc/passwd /p\n");
    }

    @Test
    void heredocBodiesAreNotInstructions() throws IOException {
        write("a.txt", "a");
        write(".devcontainer/Dockerfile", "FROM node:20\nRUN <<EOF\nCOPY ${X} /x\nEOF\nCOPY a.txt /a\n");
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", ".."));
        assertThat(in.refusal()).isEmpty();
        assertThat(in.shippedPaths()).contains("a.txt");
    }

    @Test
    void capRefused() throws IOException {
        write(".devcontainer/Dockerfile", "FROM node:20\n");
        try (RandomAccessFile f = new RandomAccessFile(root.resolve(".devcontainer/big.bin").toFile(), "rw")) {
            f.setLength(201L * 1024 * 1024);
        }
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", "."));
        assertThat(in.refusal()).isPresent();
        assertThat(in.refusal().get()).contains("200 MB");
    }

    @Test
    void fragmentWithFromIsRefused() throws IOException {
        write(".orange/worker.Dockerfile", "FROM alpine\n");
        assertThat(of(base("node:20")).refusal()).isPresent();
    }

    @Test
    void detectionRefusalPasses() {
        Detection d = new Detection(Detection.Source.DEVCONTAINER, null, null, null, Map.of(), null, List.of(),
                Optional.of("nope"));
        assertThat(of(d).refusal()).contains("nope");
    }

    @Test
    void contextHoldsTheRenderedDockerfileAndFragmentFiles() throws IOException {
        write(".orange/worker.Dockerfile", "RUN true\n");
        write(".orange/a.txt", "a");
        String t = new String(tar(of(base("node:20"))));
        assertThat(t).contains("FROM node:20").contains("RUN true").contains("fragment/a.txt");
    }

    private Path outside() throws IOException {
        Path out = Files.createTempDirectory(root.getParent(), "outside");
        Files.createDirectories(out.resolve("orange"));
        Files.writeString(out.resolve("orange/orange.env"), "SECRET=1");
        return out;
    }

    @Test
    void copyThroughALinkedDirectoryShipsNothing() throws IOException {
        Path out = outside();
        write(".devcontainer/Dockerfile", "FROM node:20\nCOPY .devcontainer/etc/orange/orange.env /x\nCOPY .devcontainer/etc/ /y/\n");
        write("a.txt", "a");
        Detection d = devcontainer("Dockerfile", "..");
        String before = of(d).hash();
        Files.createSymbolicLink(root.resolve(".devcontainer/etc"), out);
        ImageInputs.Inputs in = of(d);
        assertThat(in.shippedPaths()).noneMatch(p -> p.contains("orange.env") || p.contains("etc"));
        assertThat(new String(tar(in))).doesNotContain("SECRET");
        Files.delete(root.resolve(".devcontainer/etc"));
        assertThat(in.hash()).isEqualTo(before);
    }

    @Test
    void linkedBuildContextIsRefused() throws IOException {
        Path out = outside();
        write(".devcontainer/Dockerfile", "FROM node:20\n");
        Files.createSymbolicLink(root.resolve(".devcontainer/etc"), out);
        Detection d = devcontainer("Dockerfile", "etc/orange");
        ImageInputs.Inputs in = of(d);
        assertThat(in.refusal()).isPresent();
        assertThat(in.refusal().get()).contains(HINT);
    }

    @Test
    void linkedDockerfileDirectoryIsRefused() throws IOException {
        Path out = outside();
        write(".devcontainer/x", "x");
        Files.createSymbolicLink(root.resolve(".devcontainer/etc"), out);
        Detection d = devcontainer("etc/orange/orange.env", ".");
        ImageInputs.Inputs in = of(d);
        assertThat(in.refusal()).isPresent();
        assertThat(in.shippedPaths()).isEmpty();
    }

    @Test
    void linkedDotOrangeIsRefused() throws IOException {
        Path out = outside();
        Files.writeString(out.resolve("worker.Dockerfile"), "RUN echo SECRET\n");
        Files.createSymbolicLink(root.resolve(".orange"), out);
        ImageInputs.Inputs in = of(base("node:20"));
        assertThat(in.refusal()).isPresent();
        assertThat(in.refusal().get()).contains(HINT);
    }

    @Test
    void rootDevcontainerJsonDoesNotShipTheRepo() throws IOException {
        write("Dockerfile", "FROM node:20\nCOPY package.json /p\n");
        write("package.json", "{}");
        write("src/Main.java", "m");
        Detection d = new Detection(Detection.Source.DEVCONTAINER, null, root, root.resolve("Dockerfile"), Map.of(),
                root, List.of(), Optional.empty());
        ImageInputs.Inputs in = of(d);
        assertThat(in.refusal()).isEmpty();
        assertThat(in.shippedPaths()).containsExactlyInAnyOrder("Dockerfile", "package.json");
        write("Dockerfile", "FROM node:20\nCOPY ${X} /p\n");
        assertThat(of(d).refusal()).isPresent();
    }

    @Test
    void emptyFromRefused() throws IOException {
        refused("FROM node:20\nCOPY --from= /etc/x /n\n");
    }

    @Test
    void shippedBytesAreTheHashedBytes() throws IOException {
        write(".devcontainer/Dockerfile", "FROM node:20\n");
        write(".devcontainer/a.txt", "aaaa");
        ImageInputs.Inputs in = of(devcontainer("Dockerfile", "."));
        write(".devcontainer/a.txt", "bbbb");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tar(in)).isInstanceOf(IOException.class);
    }

    @Test
    void tagShape() {
        UUID id = UUID.fromString("0190a1b2-c3d4-7e5f-8a9b-0123456789ab");
        String tag = of(base("node:20")).tag(id, Variant.PLAIN);
        assertThat(tag).matches("orange-project-456789ab:plain-[0-9a-f]{16}");
    }
}
