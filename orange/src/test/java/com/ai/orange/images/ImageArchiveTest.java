package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** R5 final review I4: the host loads only an archive that names exactly the tag the builder built. */
class ImageArchiveTest {

    static final String TAG = "orange-project-1234abcd:plain-0123456789abcdef";
    static final String MANIFEST = "[{\"Config\":\"blobs/sha256/c\",\"RepoTags\":[\"" + TAG + "\"],\"Layers\":[]}]";
    static final String INDEX = "{\"schemaVersion\":2,\"manifests\":[{\"mediaType\":\"x\",\"digest\":\"sha256:1\","
            + "\"size\":1,\"annotations\":{\"io.containerd.image.name\":\"docker.io/library/" + TAG + "\","
            + "\"org.opencontainers.image.ref.name\":\"plain-0123456789abcdef\"}}]}";

    @TempDir Path dir;

    /** One tar entry: {@code type} '0' (a file), '2' (a link to {@code body}) or '5' (a directory). */
    record E(String name, char type, String body) {
        static E file(String name, String body) {
            return new E(name, '0', body);
        }
    }

    Path tar(E... entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (E e : entries) {
            byte[] data = e.type() == '0' ? e.body().getBytes(StandardCharsets.UTF_8) : new byte[0];
            byte[] h = new byte[512];
            put(h, 0, e.name());
            put(h, 100, "0000644");
            put(h, 124, String.format("%011o", data.length));
            h[156] = (byte) e.type();
            if (e.type() == '2') put(h, 157, e.body());
            put(h, 257, "ustar");
            for (int i = 148; i < 156; i++) h[i] = ' ';
            int sum = 0;
            for (byte b : h) sum += b & 0xff;
            put(h, 148, String.format("%06o", sum));
            out.writeBytes(h);
            out.writeBytes(data);
            int pad = (512 - data.length % 512) % 512;
            out.writeBytes(new byte[pad]);
        }
        out.writeBytes(new byte[1024]);
        Path p = Files.createTempFile(dir, "image", ".tar");
        Files.write(p, out.toByteArray());
        return p;
    }

    static void put(byte[] h, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(b, 0, h, off, b.length);
    }

    @Test
    void anArchiveOfExactlyTheTagLoads() throws IOException {
        assertThat(ImageArchive.refusal(tar(E.file("blobs/sha256/c", "{}"), E.file("manifest.json", MANIFEST),
                E.file("index.json", INDEX), E.file("oci-layout", "{}")), TAG)).isEmpty();
        assertThat(ImageArchive.refusal(tar(E.file("./manifest.json", MANIFEST.replace(TAG, "docker.io/library/" + TAG)),
                E.file("repositories", "{\"orange-project-1234abcd\":{\"plain-0123456789abcdef\":\"c\"}}")), TAG))
                .isEmpty();
    }

    @Test
    void anotherNameIsRefused() throws IOException {
        for (String other : List.of("orange-worker:local", "orange-builder:local",
                "orange-project-99999999:plain-0123456789abcdef")) {
            assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST.replace(TAG, other))), TAG))
                    .as(other).hasValueSatisfying(why -> assertThat(why).contains("manifest.json"));
        }
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json",
                MANIFEST.replace("\"" + TAG + "\"", "\"" + TAG + "\",\"orange-worker:local\""))), TAG))
                .as("a second name").isPresent();
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", "[" + MANIFEST.substring(1, MANIFEST.length() - 1)
                + "," + MANIFEST.substring(1))), TAG)).as("a second image").isPresent();
    }

    @Test
    void anIndexOrRepositoriesNamingAnotherImageIsRefused() throws IOException {
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST),
                E.file("index.json", INDEX.replace("docker.io/library/" + TAG, "docker.io/library/orange-worker:local"))),
                TAG)).isPresent();
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST),
                E.file("index.json", INDEX.replace("\"plain-0123456789abcdef\"", "\"orange-worker:local\""))), TAG))
                .isPresent();
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST),
                E.file("repositories", "{\"orange-worker\":{\"local\":\"c\"}}")), TAG)).isPresent();
    }

    @Test
    void aNamesFileThatIsALinkTwiceOrMissingIsRefused() throws IOException {
        assertThat(ImageArchive.refusal(tar(E.file("blobs/m", MANIFEST), new E("manifest.json", '2', "blobs/m")), TAG))
                .hasValueSatisfying(why -> assertThat(why).contains("not a regular file"));
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST),
                E.file("x/../manifest.json", MANIFEST.replace(TAG, "orange-worker:local"))), TAG))
                .hasValueSatisfying(why -> assertThat(why).contains("twice"));
        assertThat(ImageArchive.refusal(tar(E.file("index.json", INDEX)), TAG))
                .hasValueSatisfying(why -> assertThat(why).contains("no manifest.json"));
        assertThat(ImageArchive.refusal(tar(new E("manifest.json", '5', "")), TAG)).isPresent();
    }

    @Test
    void aBrokenArchiveIsRefused() throws IOException {
        Path p = dir.resolve("broken.tar");
        Files.write(p, new byte[100]);
        assertThat(ImageArchive.refusal(p, TAG)).isPresent();
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", "not json")), TAG)).isPresent();
    }

    @Test
    void dockerLoadMayReportOnlyTheTag() {
        assertThat(BuildBackend.SysboxBackend.loadedOther(new java.util.ArrayList<>(List.of("Loaded image: " + TAG)),
                TAG)).isEmpty();
        assertThat(BuildBackend.SysboxBackend.loadedOther(new java.util.ArrayList<>(List.of("Loaded image: " + TAG,
                "Loaded image: orange-worker:local")), TAG)).isPresent();
        assertThat(BuildBackend.SysboxBackend.loadedOther(new java.util.ArrayList<>(List.of(
                "Loaded image ID: sha256:abc")), TAG)).isPresent();
    }
}
