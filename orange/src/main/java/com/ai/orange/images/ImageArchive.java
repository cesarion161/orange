package com.ai.orange.images;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a builder's {@code docker save} archive would name when the host's {@code docker load} reads it (R5 final
 * review I4). The archive comes from a daemon that ran a repo's {@code RUN} lines: one escape from a build could make
 * it carry any name, {@code orange-worker:local} or another project's image among them, and {@code docker load}
 * would overwrite those. So orange reads the names first, and loads only an archive that names exactly the tag it
 * built. Pure: a file in, a refusal or nothing out.
 *
 * <p>The names {@code docker load} takes are in {@code manifest.json} ({@code RepoTags}), in {@code index.json}
 * (the {@code io.containerd.image.name} and {@code org.opencontainers.image.ref.name} annotations) and in the old
 * {@code repositories} file. Each must be a regular file, at most once, and name {@code tag} and nothing else;
 * {@code manifest.json} must be there.
 */
final class ImageArchive {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int BLOCK = 512;
    /** The most bytes one of the files read here may have. */
    private static final int MAX_NAMES_FILE = 1 << 20;
    private static final Set<String> NAMES_FILES = Set.of("manifest.json", "index.json", "repositories");
    static final String CONTAINERD_NAME = "io.containerd.image.name";
    static final String OCI_REF_NAME = "org.opencontainers.image.ref.name";

    private ImageArchive() {}

    /** Why the archive at {@code tar} must not be loaded as {@code tag}; empty when it names exactly that. */
    static Optional<String> refusal(Path tar, String tag) {
        Map<String, byte[]> files;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(tar))) {
            files = namesFiles(in);
        } catch (Bad e) {
            return Optional.of(e.getMessage());
        } catch (IOException e) {
            return Optional.of("the image archive could not be read: " + e.getMessage());
        }
        try {
            if (!files.containsKey("manifest.json")) return Optional.of("the image archive has no manifest.json");
            Optional<String> bad = manifest(JSON.readTree(files.get("manifest.json")), tag);
            if (bad.isEmpty() && files.containsKey("index.json")) bad = index(JSON.readTree(files.get("index.json")), tag);
            if (bad.isEmpty() && files.containsKey("repositories")) {
                bad = repositories(JSON.readTree(files.get("repositories")), tag);
            }
            return bad;
        } catch (IOException | RuntimeException e) {
            return Optional.of("the image archive's names could not be read: " + e.getMessage());
        }
    }

    /** Whether a name {@code docker load} reports ({@code Loaded image: <name>}) is {@code tag}. */
    static boolean isTag(String name, String tag) {
        return name != null && (name.equals(tag) || name.equals("docker.io/library/" + tag));
    }

    private static Optional<String> manifest(JsonNode m, String tag) {
        if (m == null || !m.isArray() || m.size() != 1) {
            return Optional.of("the image archive's manifest.json must hold exactly one image");
        }
        JsonNode tags = m.get(0).get("RepoTags");
        if (tags == null || !tags.isArray() || tags.size() != 1 || !isTag(tags.get(0).asText(null), tag)) {
            return Optional.of("the image archive's manifest.json names " + tags + ", not only " + tag);
        }
        return Optional.empty();
    }

    private static Optional<String> index(JsonNode index, String tag) {
        JsonNode manifests = index == null ? null : index.get("manifests");
        if (manifests == null || !manifests.isArray()) return Optional.of("the image archive's index.json is not an index");
        String ref = tag.substring(tag.lastIndexOf(':') + 1);
        for (JsonNode m : manifests) {
            JsonNode annotations = m.get("annotations");
            if (annotations == null || annotations.isNull()) continue;
            if (!annotations.isObject()) return Optional.of("the image archive's index.json has broken annotations");
            JsonNode name = annotations.get(CONTAINERD_NAME);
            if (name != null && !isTag(name.asText(null), tag)) {
                return Optional.of("the image archive's index.json names " + name + ", not " + tag);
            }
            JsonNode refName = annotations.get(OCI_REF_NAME);
            if (refName != null && !ref.equals(refName.asText(null)) && !isTag(refName.asText(null), tag)) {
                return Optional.of("the image archive's index.json names " + refName + ", not " + tag);
            }
        }
        return Optional.empty();
    }

    private static Optional<String> repositories(JsonNode repos, String tag) {
        String repo = tag.substring(0, tag.lastIndexOf(':'));
        String ref = tag.substring(tag.lastIndexOf(':') + 1);
        if (repos == null || !repos.isObject() || repos.size() != 1) {
            return Optional.of("the image archive's repositories file must name exactly " + tag);
        }
        Iterator<Map.Entry<String, JsonNode>> it = repos.fields();
        Map.Entry<String, JsonNode> only = it.next();
        boolean sameRepo = only.getKey().equals(repo) || only.getKey().equals("docker.io/library/" + repo);
        JsonNode refs = only.getValue();
        if (!sameRepo || refs == null || !refs.isObject() || refs.size() != 1 || !refs.has(ref)) {
            return Optional.of("the image archive's repositories file names " + repos + ", not only " + tag);
        }
        return Optional.empty();
    }

    // ─────────────────────────── the tar ───────────────────────────

    private static final class Bad extends IOException {
        Bad(String message) {
            super(message);
        }
    }

    /** The files of the archive whose names {@code docker load} reads, by name; a refusal as {@link Bad}. */
    private static Map<String, byte[]> namesFiles(InputStream in) throws IOException {
        Map<String, byte[]> found = new HashMap<>();
        byte[] header = new byte[BLOCK];
        String longName = null;
        while (true) {
            if (!readFully(in, header)) throw new Bad("the image archive ended before its end");
            if (isZero(header)) return found;
            char type = (char) header[156];
            long size = octal(header, 124, 12);
            if (type == 'x' || type == 'L') {
                byte[] data = read(in, size, "a long name");
                longName = type == 'x' ? paxPath(data) : cString(data, 0, data.length);
                continue;
            }
            if (type == 'g') {
                skip(in, size);
                continue;
            }
            String name = longName != null ? longName : prefixed(header);
            longName = null;
            String key = normalized(name);
            if (key != null && NAMES_FILES.contains(key)) {
                if (type != '0' && type != 0) throw new Bad("the image archive's " + key + " is not a regular file");
                if (found.containsKey(key)) throw new Bad("the image archive holds " + key + " twice");
                if (size > MAX_NAMES_FILE) throw new Bad("the image archive's " + key + " is too large");
                found.put(key, read(in, size, key));
            } else {
                // Links, directories and blobs: their data (none for a link or a directory) is skipped.
                skip(in, size);
            }
        }
    }

    /** {@code name} as the path it lands on when the archive is unpacked, or null when it leaves the archive. */
    static String normalized(String name) {
        if (name == null) return null;
        String n = name.replace('\\', '/');
        while (n.startsWith("/")) n = n.substring(1);
        if (n.isEmpty()) return null;
        Path p = Path.of(n).normalize();
        String s = p.toString();
        if (s.startsWith("..")) return null;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String prefixed(byte[] header) {
        String name = cString(header, 0, 100);
        String magic = cString(header, 257, 6);
        if (magic.startsWith("ustar")) {
            String prefix = cString(header, 345, 155);
            if (!prefix.isEmpty()) return prefix + "/" + name;
        }
        return name;
    }

    private static byte[] read(InputStream in, long size, String what) throws IOException {
        if (size > MAX_NAMES_FILE) throw new Bad("the image archive's " + what + " is too large");
        byte[] data = new byte[(int) size];
        if (!readFully(in, data)) throw new Bad("the image archive ended inside " + what);
        skipRaw(in, padding(size));
        return data;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    /** Skips an entry's data of {@code n} bytes and its padding. */
    private static void skip(InputStream in, long n) throws IOException {
        skipRaw(in, n + padding(n));
    }

    private static void skipRaw(InputStream in, long total) throws IOException {
        while (total > 0) {
            long s = in.skip(total);
            if (s <= 0) {
                if (in.read() < 0) throw new Bad("the image archive ended inside an entry");
                s = 1;
            }
            total -= s;
        }
    }

    private static long padding(long size) {
        int rest = (int) (size % BLOCK);
        return rest == 0 ? 0 : BLOCK - rest;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static long octal(byte[] h, int off, int len) throws Bad {
        if ((h[off] & 0x80) != 0) throw new Bad("the image archive has a size orange does not read");
        String s = cString(h, off, len).strip();
        if (s.isEmpty()) return 0;
        try {
            long v = Long.parseLong(s, 8);
            if (v < 0) throw new Bad("a broken tar header in the image archive");
            return v;
        } catch (NumberFormatException e) {
            throw new Bad("a broken tar header in the image archive");
        }
    }

    private static String cString(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    /** The {@code path} of PAX records ({@code <len> key=value\n}…); null when they hold none. */
    private static String paxPath(byte[] records) throws Bad {
        String path = null;
        int i = 0;
        while (i < records.length) {
            int space = i;
            while (space < records.length && records[space] != ' ') space++;
            int len;
            try {
                len = Integer.parseInt(new String(records, i, space - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                throw new Bad("a broken PAX record in the image archive");
            }
            if (len <= space - i + 1 || i + len > records.length) throw new Bad("a broken PAX record in the image archive");
            String record = new String(records, space + 1, i + len - space - 2, StandardCharsets.UTF_8);
            if (record.startsWith("path=")) path = record.substring("path=".length());
            i += len;
        }
        return path;
    }
}
