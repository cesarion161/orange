package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImageDetectorTest {

    @TempDir Path root;

    private void write(String path, String content) throws IOException {
        Path p = root.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    private Detection detect() {
        return ImageDetector.detect(root, null, List.of());
    }

    private Detection detect(String... evidence) {
        return ImageDetector.detect(root, null, List.of(evidence));
    }

    private String noteText(Detection d) {
        return String.join("\n", d.notes());
    }

    @Test
    void conventionWins() throws IOException {
        write("package.json", "{}");
        Detection d = ImageDetector.detect(root, "node:20-bookworm", List.of());
        assertThat(d.source()).isEqualTo(Detection.Source.CONVENTION);
        assertThat(d.baseRef()).isEqualTo("node:20-bookworm");
        assertThat(d.refusal()).isEmpty();
        assertThat(d.notes()).isNotEmpty();
    }

    @Test
    void conventionDefault() throws IOException {
        write("package.json", "{}");
        Detection d = ImageDetector.detect(root, "default", List.of());
        assertThat(d.source()).isEqualTo(Detection.Source.DEFAULT);
        assertThat(d.baseRef()).isNull();
    }

    @Test
    void aFragmentAloneIsBuiltOnTheDefaultBase() throws IOException {
        write(".orange/worker.Dockerfile", "RUN apt-get install -y python3\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.FRAGMENT);
        assertThat(d.baseRef()).isEqualTo(ImageInputs.DEFAULT_BASE);
        assertThat(d.refusal()).isEmpty();
        assertThat(noteText(d)).contains(".orange/worker.Dockerfile");
    }

    @Test
    void conventionDefaultIgnoresAFragment() throws IOException {
        write(".orange/worker.Dockerfile", "RUN exit 3\n");
        assertThat(ImageDetector.detect(root, "default", List.of()).source()).isEqualTo(Detection.Source.DEFAULT);
    }

    @Test
    void otherOrangeFilesAreNoFragment() throws IOException {
        write(".orange/notes.md", "hi");
        assertThat(detect().source()).isEqualTo(Detection.Source.DEFAULT);
    }

    @Test
    void conventionRefused() {
        for (String bad : List.of("-x", "a b", "orange-project-1234:plain-x")) {
            assertThat(ImageDetector.validConvention(bad)).as(bad).isPresent();
            Detection d = ImageDetector.detect(root, bad, List.of());
            assertThat(d.refusal()).as(bad).isPresent();
            assertThat(d.baseRef()).isNull();
        }
        assertThat(ImageDetector.validConvention("node:20-bookworm")).isEmpty();
        assertThat(ImageDetector.validConvention("default")).isEmpty();
    }

    @Test
    void devcontainerImage() throws IOException {
        write(".devcontainer/devcontainer.json", "{\"image\": \"mcr.microsoft.com/devcontainers/java:21\"}");
        write("package.json", "{}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.baseRef()).isEqualTo("mcr.microsoft.com/devcontainers/java:21");
        assertThat(d.devcontainerDir()).isEqualTo(root.resolve(".devcontainer"));
    }

    @Test
    void devcontainerOrder() throws IOException {
        write(".devcontainer/devcontainer.json", "{\"image\": \"first:1\"}");
        write(".devcontainer.json", "{\"image\": \"second:2\"}");
        assertThat(detect().baseRef()).isEqualTo("first:1");
    }

    @Test
    void devcontainerSubfolderFirstSorted() throws IOException {
        write(".devcontainer/b/devcontainer.json", "{\"image\": \"b:1\"}");
        write(".devcontainer/a/devcontainer.json", "{\"image\": \"a:1\"}");
        assertThat(detect().baseRef()).isEqualTo("a:1");
    }

    @Test
    void devcontainerJsonc() throws IOException {
        write(".devcontainer.json", "// a comment\n{\n /* block */ \"image\": \"x:1\",\n}\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.baseRef()).isEqualTo("x:1");
    }

    @Test
    void devcontainerBuild() throws IOException {
        write(".devcontainer/devcontainer.json",
                "{\"build\": {\"dockerfile\": \"Dockerfile\", \"args\": {\"V\": \"1\"}, \"context\": \"..\"}}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.baseRef()).isNull();
        assertThat(d.dockerfile()).isEqualTo(root.resolve(".devcontainer/Dockerfile"));
        assertThat(d.context()).isEqualTo(root);
        assertThat(d.buildArgs()).isEqualTo(Map.of("V", "1"));
        assertThat(d.refusal()).isEmpty();
    }

    @Test
    void localEnvArgRefused() throws IOException {
        write(".devcontainer/devcontainer.json",
                "{\"build\": {\"dockerfile\": \"Dockerfile\", \"args\": {\"H\": \"${localEnv:HOME}\"}}}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.refusal()).contains("build.args uses ${localEnv:…}: use .orange/worker.Dockerfile or set worker-image");
    }

    @Test
    void composeSkippedWithNote() throws IOException {
        write(".devcontainer/devcontainer.json", "{\"dockerComposeFile\": \"compose.yaml\", \"service\": \"app\"}");
        write("go.mod", "module x\n\ngo 1.22.3\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.BUILD_FILES);
        assertThat(d.baseRef()).isEqualTo("golang:1.22-bookworm");
        assertThat(noteText(d)).contains("dockerComposeFile");
    }

    @Test
    void featuresIgnoredWithNote() throws IOException {
        write(".devcontainer.json", "{\"image\": \"x:1\", \"features\": {\"ghcr.io/x/y:1\": {}}, \"postCreateCommand\": \"ls\"}");
        Detection d = detect();
        assertThat(d.baseRef()).isEqualTo("x:1");
        assertThat(noteText(d)).contains("features are ignored").contains("lifecycle commands are ignored");
    }

    @Test
    void gradleToolchain() throws IOException {
        write("build.gradle.kts", "java { toolchain { languageVersion = JavaLanguageVersion.of(27) } }");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.BUILD_FILES);
        assertThat(d.baseRef()).isEqualTo("eclipse-temurin:27-jdk");
    }

    @Test
    void javaVersionFile() throws IOException {
        write("build.gradle", "plugins {}");
        write(".java-version", "17\n");
        assertThat(detect().baseRef()).isEqualTo("eclipse-temurin:17-jdk");
    }

    @Test
    void mavenRelease() throws IOException {
        write("pom.xml", "<project><properties><maven.compiler.release>21</maven.compiler.release></properties></project>");
        assertThat(detect().baseRef()).isEqualTo("eclipse-temurin:21-jdk");
        write("pom.xml", "<project><properties><maven.compiler.release>23</maven.compiler.release></properties></project>");
        assertThat(detect().baseRef()).isEqualTo("eclipse-temurin:23-jdk");
    }

    @Test
    void javaDefault21() throws IOException {
        write("pom.xml", "<project/>");
        assertThat(detect().baseRef()).isEqualTo("eclipse-temurin:21-jdk");
    }

    @Test
    void nodeNvmrc() throws IOException {
        write("package.json", "{}");
        write(".nvmrc", "v22.3.0\n");
        assertThat(detect().baseRef()).isEqualTo("node:22-bookworm");
    }

    @Test
    void nodeVersionFile() throws IOException {
        write("package.json", "{}");
        write(".node-version", "18.2.0\n");
        assertThat(detect().baseRef()).isEqualTo("node:18-bookworm");
    }

    @Test
    void nodeEngines() throws IOException {
        write("package.json", "{\"engines\": {\"node\": \">=20.1\"}}");
        assertThat(detect().baseRef()).isEqualTo("node:20-bookworm");
    }

    @Test
    void nodeDefaultLts() throws IOException {
        write("package.json", "{}");
        assertThat(detect().baseRef()).isEqualTo("node:lts-bookworm");
    }

    @Test
    void pythonVersionFile() throws IOException {
        write("pyproject.toml", "[project]\nname='x'\n");
        write(".python-version", "3.12.4\n");
        assertThat(detect().baseRef()).isEqualTo("python:3.12-bookworm");
    }

    @Test
    void pythonRequires() throws IOException {
        write("pyproject.toml", "[project]\nrequires-python = \">=3.11\"\n");
        assertThat(detect().baseRef()).isEqualTo("python:3.11-bookworm");
    }

    @Test
    void pythonDefault() throws IOException {
        write("requirements.txt", "flask\n");
        assertThat(detect().baseRef()).isEqualTo("python:3-bookworm");
    }

    @Test
    void goMod() throws IOException {
        write("go.mod", "module x\n\ngo 1.22.3\n");
        assertThat(detect().baseRef()).isEqualTo("golang:1.22-bookworm");
    }

    @Test
    void rustToolchain() throws IOException {
        write("Cargo.toml", "[package]\n");
        write("rust-toolchain.toml", "[toolchain]\nchannel = \"1.83\"\n");
        assertThat(detect().baseRef()).isEqualTo("rust:1.83-bookworm");
        write("rust-toolchain.toml", "[toolchain]\nchannel = \"stable\"\n");
        assertThat(detect().baseRef()).isEqualTo("rust:1-bookworm");
        Files.delete(root.resolve("rust-toolchain.toml"));
        assertThat(detect().baseRef()).isEqualTo("rust:1-bookworm");
    }

    @Test
    void oneLevelDownWhenRootHasNone() throws IOException {
        write("app/go.mod", "module x\n\ngo 1.21\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.BUILD_FILES);
        assertThat(d.baseRef()).isEqualTo("golang:1.21-bookworm");
    }

    @Test
    void rootWinsOverOneLevelDown() throws IOException {
        write("go.mod", "module x\n\ngo 1.21\n");
        write("app/package.json", "{}");
        assertThat(detect().baseRef()).isEqualTo("golang:1.21-bookworm");
    }

    @Test
    void evidenceDirectoryPicks() throws IOException {
        write("orange/gradlew", "#!/bin/sh\n");
        write("snake/Cargo.toml", "[package]\n");
        Detection d = detect("cd orange && ./gradlew test");
        assertThat(d.baseRef()).isEqualTo("eclipse-temurin:21-jdk");
        assertThat(noteText(d)).contains("snake/ (rust)");
        // without the evidence command, the first detected command's language... none here: fallback order
        Detection plain = detect();
        assertThat(plain.baseRef()).isEqualTo("eclipse-temurin:21-jdk");
        // evidence naming the other directory picks it
        assertThat(detect("cd snake && cargo test").baseRef()).isEqualTo("rust:1-bookworm");
    }

    @Test
    void withoutEvidenceTheFirstDetectedCommandPicks() throws IOException {
        // EvidenceDetector lists cargo before go and pytest; the fallback order would say Go
        write("Cargo.toml", "[package]\n");
        write("go.mod", "module x\n\ngo 1.22\n");
        Detection d = detect();
        assertThat(d.baseRef()).isEqualTo("rust:1-bookworm");
        assertThat(noteText(d)).contains("(go)");
    }

    @Test
    void fallbackOrder() throws IOException {
        // Node without a test script and Python without pytest have no detected command: the fixed order decides
        write("app/package.json", "{}");
        write("app/requirements.txt", "flask\n");
        assertThat(detect().baseRef()).isEqualTo("node:lts-bookworm");
        // Java has a command of its own and comes first in the order as well
        write("app/build.gradle", "plugins {}");
        assertThat(detect().baseRef()).isEqualTo("eclipse-temurin:21-jdk");
        // with Java and Node gone, Python is what is left
        Files.delete(root.resolve("app/build.gradle"));
        Files.delete(root.resolve("app/package.json"));
        assertThat(detect().baseRef()).isEqualTo("python:3-bookworm");
    }

    @Test
    void devcontainerImageWithVariableRefused() throws IOException {
        write(".devcontainer.json", "{\"image\": \"x:${localEnv:TAG}\"}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.baseRef()).isNull();
        assertThat(d.refusal()).hasValueSatisfying(r -> assertThat(r).contains("set worker-image"));
    }

    @Test
    void buildOutsideRepoRefused() throws IOException {
        write(".devcontainer/devcontainer.json", "{\"build\": {\"dockerfile\": \"../../../etc/Dockerfile\"}}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEVCONTAINER);
        assertThat(d.refusal()).hasValueSatisfying(r -> assertThat(r).contains("outside the repository"));
    }

    @Test
    void unreadableJsonIsANote() throws IOException {
        write(".devcontainer.json", "{ not json");
        write("go.mod", "module x\n\ngo 1.22\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.BUILD_FILES);
        assertThat(noteText(d)).contains("could not be read as JSON");
    }

    @Test
    void oversizeDevcontainerIsAbsentWithNote() throws IOException {
        write(".devcontainer.json", "{\"image\": \"x:1\", \"pad\": \"" + "a".repeat(1_100_000) + "\"}");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEFAULT);
        assertThat(noteText(d)).contains("too large");
    }

    @Test
    void rootDockerfileIsNotAnInput() throws IOException {
        write("Dockerfile", "FROM gcr.io/distroless/java21\n");
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEFAULT);
        assertThat(d.baseRef()).isNull();
    }

    @Test
    void nothingIsDefault() {
        Detection d = detect();
        assertThat(d.source()).isEqualTo(Detection.Source.DEFAULT);
        assertThat(d.refusal()).isEmpty();
    }

    @Test
    void aLinkCountsAsAbsent() throws IOException {
        Path outside = Files.createTempFile("pkg", ".json");
        try {
            Files.writeString(outside, "{}");
            Files.createSymbolicLink(root.resolve("package.json"), outside);
            assertThat(detect().source()).isEqualTo(Detection.Source.DEFAULT);
        } finally {
            Files.deleteIfExists(outside);
        }
    }
}
