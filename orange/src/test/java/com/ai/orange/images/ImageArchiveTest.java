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
        for (E e : entries) out.writeBytes(entry(e, -1));
        out.writeBytes(new byte[1024]);
        return write(out.toByteArray());
    }

    Path write(byte[] bytes) throws IOException {
        Path p = Files.createTempFile(dir, "image", ".tar");
        Files.write(p, bytes);
        return p;
    }

    /** One entry's header and padded data; {@code claimed} >= 0 puts that size in the header and writes no data. */
    static byte[] entry(E e, long claimed) {
        byte[] data = e.type() == '2' || e.type() == '5' || claimed >= 0 ? new byte[0]
                : e.body().getBytes(StandardCharsets.UTF_8);
        byte[] h = new byte[512];
        put(h, 0, e.name());
        put(h, 100, "0000644");
        put(h, 124, String.format("%011o", claimed >= 0 ? claimed : data.length));
        h[156] = (byte) e.type();
        if (e.type() == '2') put(h, 157, e.body());
        put(h, 257, "ustar");
        put(h, 263, "00");
        for (int i = 148; i < 156; i++) h[i] = ' ';
        int sum = 0;
        for (byte b : h) sum += b & 0xff;
        put(h, 148, String.format("%06o", sum));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(h);
        out.writeBytes(data);
        out.writeBytes(new byte[(512 - data.length % 512) % 512]);
        return out.toByteArray();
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
                .hasValueSatisfying(why -> assertThat(why).contains("type '2'"));
        assertThat(ImageArchive.refusal(tar(E.file("manifest.json", MANIFEST),
                E.file("x/../manifest.json", MANIFEST.replace(TAG, "orange-worker:local"))), TAG))
                .hasValueSatisfying(why -> assertThat(why).contains("twice"));
        assertThat(ImageArchive.refusal(tar(E.file("index.json", INDEX)), TAG))
                .hasValueSatisfying(why -> assertThat(why).contains("no manifest.json"));
        assertThat(ImageArchive.refusal(tar(new E("manifest.json", '5', "")), TAG)).isPresent();
    }

    /**
     * R5 final re-review N2: a PAX {@code size} record makes Go's reader take the next S bytes as one entry's data.
     * Here they hide a benign manifest.json and a blob header whose size swallows the evil one, so a reader that
     * ignores the record sees only the benign name and {@code docker load} only the evil one. Such headers are
     * refused, as are the other kinds {@code docker save} never writes.
     */
    @Test
    void aPaxSizeRecordAndEveryHeaderDockerSaveDoesNotWriteAreRefused() throws IOException {
        byte[] evil = entry(E.file("manifest.json", MANIFEST.replace(TAG, "orange-worker:local")), -1);
        byte[] benign = entry(E.file("manifest.json", MANIFEST), -1);
        byte[] blob = entry(E.file("blob", ""), evil.length);
        long hidden = benign.length + blob.length;
        String rec = " size=" + hidden + "\n";
        int len = rec.length() + 1;
        while (String.valueOf(len).length() + rec.length() != len) len++;
        String pax = len + rec; // "<length of the whole record> size=<hidden>\n"
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(entry(new E("PaxHeaders/pad", 'x', pax), -1));
        out.writeBytes(entry(E.file("pad", ""), -1));
        out.writeBytes(benign);
        out.writeBytes(blob);
        out.writeBytes(evil);
        out.writeBytes(new byte[1024]);
        assertThat(ImageArchive.refusal(write(out.toByteArray()), TAG)).as("the PAX size desync")
                .hasValueSatisfying(why -> assertThat(why).contains("type 'x'"));

        for (char type : new char[] {'g', 'L', 'K', 'S', '1', '2', '3', '4', '6', '7'}) {
            assertThat(ImageArchive.refusal(tar(new E("x", type, "x"), E.file("manifest.json", MANIFEST)), TAG))
                    .as("type " + type).hasValueSatisfying(why -> assertThat(why).contains("type '" + type + "'"));
        }
        byte[] gnu = entry(E.file("manifest.json", MANIFEST), -1);
        gnu[262] = ' ';
        gnu[263] = ' ';
        gnu[264] = 0;
        ByteArrayOutputStream g = new ByteArrayOutputStream();
        g.writeBytes(gnu);
        g.writeBytes(new byte[1024]);
        assertThat(ImageArchive.refusal(write(g.toByteArray()), TAG)).as("a GNU header")
                .hasValueSatisfying(why -> assertThat(why).contains("not POSIX ustar"));
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        z.writeBytes(entry(E.file("manifest.json", MANIFEST), -1));
        z.writeBytes(new byte[512]);
        z.writeBytes(evil);
        z.writeBytes(new byte[1024]);
        assertThat(ImageArchive.refusal(write(z.toByteArray()), TAG)).as("one zero block, then more").isPresent();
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
