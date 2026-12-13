package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TarTest {

    @TempDir Path dir;

    @Test
    void readsBackWithTar() throws IOException, InterruptedException {
        String longName = "d/" + "x".repeat(150) + ".txt";
        Path script = dir.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\n");
        script.toFile().setExecutable(true);
        var files = new TreeMap<String, Tar.Entry>();
        files.put("Dockerfile", Tar.Entry.of("FROM x\n".getBytes(StandardCharsets.UTF_8)));
        files.put(longName, Tar.Entry.of(new byte[600]));
        files.put("run.sh", Tar.Entry.ofFile(script, 10, true));
        Path tar = dir.resolve("ctx.tar");
        try (var out = Files.newOutputStream(tar)) {
            Tar.write(out, files);
        }
        Process p = new ProcessBuilder("tar", "-tvf", tar.toString()).redirectErrorStream(true).start();
        String listing = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).isZero();
        assertThat(listing).contains(longName);
        assertThat(listing).containsPattern("-rw-r--r--.*\\b7 .*Dockerfile");
        assertThat(listing).containsPattern("-rw-r--r--.*\\b600 .*x\\.txt");
        assertThat(listing).containsPattern("-rwxr-xr-x.*\\b10 .*run\\.sh");
        Path out = dir.resolve("out");
        Files.createDirectory(out);
        Process x = new ProcessBuilder("tar", "-xf", tar.toString(), "-C", out.toString()).inheritIO().start();
        assertThat(x.waitFor()).isZero();
        assertThat(Files.size(out.resolve(longName))).isEqualTo(600);
    }
    @Test
    void extractsWhatItWrote() throws IOException {
        String longName = "base/" + "y".repeat(150) + ".txt";
        Path script = dir.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\necho hi\n");
        var files = new TreeMap<String, Tar.Entry>();
        files.put("Dockerfile", Tar.Entry.of("FROM x\n".getBytes(StandardCharsets.UTF_8)));
        files.put(longName, Tar.Entry.of(new byte[600]));
        files.put("fragment/run.sh", Tar.Entry.ofFile(script, Files.size(script), true));
        var bytes = new java.io.ByteArrayOutputStream();
        Tar.write(bytes, files);

        Path out = dir.resolve("out");
        Tar.extract(new java.io.ByteArrayInputStream(bytes.toByteArray()), out);

        assertThat(out.resolve("Dockerfile")).hasContent("FROM x");
        assertThat(Files.size(out.resolve(longName))).isEqualTo(600);
        assertThat(out.resolve("fragment/run.sh")).hasContent("#!/bin/sh\necho hi");
        assertThat(Files.isExecutable(out.resolve("fragment/run.sh"))).isTrue();
        assertThat(Files.isExecutable(out.resolve("Dockerfile"))).isFalse();
    }

    @Test
    void anArchiveThatBreaksOffIsAnError() throws IOException {
        var files = new TreeMap<String, Tar.Entry>();
        files.put("Dockerfile", Tar.Entry.of(new byte[2000]));
        var bytes = new java.io.ByteArrayOutputStream();
        Tar.write(bytes, files);
        byte[] cut = java.util.Arrays.copyOf(bytes.toByteArray(), 1024);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> Tar.extract(new java.io.ByteArrayInputStream(cut), dir.resolve("cut")))
                .isInstanceOf(IOException.class);
    }
}
