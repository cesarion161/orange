package com.ai.orange.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a jar that crossed back from the build container must be before orange keeps it (R7 spec §5.4). */
class JarCheckTest {

    @TempDir Path dir;

    Path zip(String name, String... entries) throws Exception {
        Path p = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(p); ZipOutputStream z = new ZipOutputStream(out)) {
            for (String e : entries) {
                z.putNextEntry(new ZipEntry(e));
                if (!e.endsWith("/")) z.write("x".getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return p;
    }

    @Test
    void aBootJarPasses() throws Exception {
        Path jar = zip("ok.jar", "META-INF/MANIFEST.MF", "BOOT-INF/", "BOOT-INF/classes/a.class");

        assertThat(JarCheck.check(jar)).isEmpty();
    }

    @Test
    void entriesBelowBootInfWithoutItsDirectoryEntryPass() throws Exception {
        Path jar = zip("ok.jar", "META-INF/MANIFEST.MF", "BOOT-INF/lib/x.jar");

        assertThat(JarCheck.check(jar)).isEmpty();
    }

    @Test
    void withoutBootInfItIsNotABootJar() throws Exception {
        Path jar = zip("plain.jar", "META-INF/MANIFEST.MF", "com/ai/orange/A.class");

        assertThat(JarCheck.check(jar)).hasValueSatisfying(r -> assertThat(r).startsWith("not a boot jar"));
    }

    @Test
    void withoutAManifestItIsNotABootJar() throws Exception {
        Path jar = zip("nomanifest.jar", "BOOT-INF/", "BOOT-INF/classes/a.class");

        assertThat(JarCheck.check(jar)).hasValueSatisfying(r -> assertThat(r).startsWith("not a boot jar")
                .contains("MANIFEST.MF"));
    }

    @Test
    void over300MbIsTooLarge() throws Exception {
        Path big = dir.resolve("big.jar");
        try (RandomAccessFile f = new RandomAccessFile(big.toFile(), "rw")) {
            f.setLength(301L * 1024 * 1024);
        }

        assertThat(JarCheck.check(big)).hasValueSatisfying(r -> assertThat(r).startsWith("too large"));
    }

    @Test
    void textIsNotAZip() throws Exception {
        Path text = dir.resolve("text.jar");
        Files.writeString(text, "#!/bin/sh\necho not a jar\n");

        assertThat(JarCheck.check(text)).hasValueSatisfying(r -> assertThat(r).startsWith("not a zip"));
    }

    @Test
    void aLinkOrNothingIsNotAFile() throws Exception {
        Path jar = zip("ok.jar", "META-INF/MANIFEST.MF", "BOOT-INF/");
        Path link = Files.createSymbolicLink(dir.resolve("link.jar"), jar);

        assertThat(JarCheck.check(link)).hasValueSatisfying(r -> assertThat(r).startsWith("not a file"));
        assertThat(JarCheck.check(dir.resolve("missing.jar"))).hasValueSatisfying(r -> assertThat(r).startsWith("not a file"));
    }

    @Test
    void sha256IsTheFilesHash() throws Exception {
        Path f = dir.resolve("abc");
        Files.writeString(f, "abc");

        assertThat(JarCheck.sha256(f)).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
