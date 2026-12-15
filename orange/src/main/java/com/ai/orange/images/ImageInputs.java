package com.ai.orange.images;

import com.ai.orange.images.WorkerImage.Variant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a project image is built from (spec §6.3): the files that go into the build context, the Dockerfile
 * orange renders and the hash of all of it. Only regular files are read, each opened without following a
 * link, and only from inside the repository, so a repo cannot make orange ship or hash anything else.
 *
 * <p>The context tar holds {@code Dockerfile.base} and {@code base/} (a devcontainer {@code build}: its
 * Dockerfile and the files it copies, at context-relative paths), {@code fragment/} (the files under
 * {@code .orange/} other than {@code worker.Dockerfile}) and {@code Dockerfile} (orange's: {@code FROM}, the
 * fragment, orange's layer). The builder builds {@code Dockerfile.base} against {@code base/}, then
 * {@code Dockerfile} against {@code fragment/}.
 */
public final class ImageInputs {

    /** The files of a context, at most this many bytes. */
    public static final long MAX_CONTEXT_BYTES = 200L * 1024 * 1024;
    /** The base image of a project whose repo says nothing. */
    public static final String DEFAULT_BASE = "debian:bookworm-slim";
    /** What the builder tags the devcontainer's own build, and what orange's Dockerfile builds on. */
    public static final String BASE_STAGE_TAG = "orange-base:stage";
    public static final String FRAGMENT = ".orange/worker.Dockerfile";

    private static final String HINT = "use .orange/worker.Dockerfile or set worker-image";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern URL = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://.*|^git@.*");

    private ImageInputs() {}

    /**
     * @param hash         sha256 (hex) of the inputs; empty when refused
     * @param baseRef      the base image reference, null for a devcontainer build
     * @param shippedPaths the repo-relative files that go into the context
     * @param refusal      why no image can be built from these inputs
     */
    public static final class Inputs {
        private final String hash;
        private final String baseRef;
        private final List<String> shippedPaths;
        private final Optional<String> refusal;
        private final SortedMap<String, Tar.Entry> files;
        private final Path repo;

        private Inputs(String hash, String baseRef, List<String> shippedPaths, Optional<String> refusal,
                       SortedMap<String, Tar.Entry> files, Path repo) {
            this.repo = repo;
            this.hash = hash;
            this.baseRef = baseRef;
            this.shippedPaths = shippedPaths;
            this.refusal = refusal;
            this.files = files;
        }

        public String hash() { return hash; }
        public String baseRef() { return baseRef; }
        public List<String> shippedPaths() { return shippedPaths; }
        public Optional<String> refusal() { return refusal; }

        /** {@code orange-project-<last 8 hex of the project id>:<variant>-<first 16 of the hash>}. */
        public String tag(UUID projectId, Variant v) {
            if (refusal.isPresent()) throw new IllegalStateException("refused inputs have no tag");
            String id = projectId.toString().replace("-", "");
            return "orange-project-" + id.substring(id.length() - 8) + ":" + v.dbValue() + "-" + hash.substring(0, 16);
        }

        /** The build context as a tar. */
        public void writeContext(OutputStream out) throws IOException {
            if (refusal.isPresent()) throw new IllegalStateException("refused inputs have no context");
            for (Tar.Entry e : files.values()) {
                if (e.file() != null && !linkFree(repo, e.file())) {
                    throw new IOException(e.file().getFileName() + " is now behind a link");
                }
            }
            Tar.write(out, files);
        }
    }

    public static Inputs of(Path root, Detection d, Variant v, Layer layer) {
        Path repo = root.toAbsolutePath().normalize();
        if (d.refusal().isPresent()) return refused(d.baseRef(), d.refusal().get(), repo);
        try {
            return build(repo, d, v, layer);
        } catch (Refused r) {
            return refused(d.baseRef(), r.getMessage(), repo);
        } catch (IOException e) {
            return refused(d.baseRef(), "a file of the image's inputs could not be read: " + e.getMessage(), repo);
        }
    }

    private static Inputs refused(String baseRef, String why, Path repo) {
        return new Inputs("", baseRef, List.of(), Optional.of(why), new TreeMap<>(), repo);
    }

    private static final class Refused extends Exception {
        Refused(String message) { super(message); }
    }

    private static Inputs build(Path repo, Detection d, Variant v, Layer layer) throws Refused, IOException {
        Collected c = new Collected(repo);
        String fromRef;
        Map<String, String> args = new TreeMap<>(d.buildArgs());
        if (d.dockerfile() != null) {
            fromRef = BASE_STAGE_TAG;
            Path df = inside(repo, d.dockerfile(), "the devcontainer's Dockerfile");
            Path context = inside(repo, d.context() == null ? df.getParent() : d.context(), "the devcontainer's context");
            if (!linkFree(repo, df) || !linkFree(repo, context)) {
                throw new Refused("the devcontainer's Dockerfile or build context is behind a symbolic link: " + HINT);
            }
            c.add("Dockerfile.base", df);
            Path dcDir = d.devcontainerDir() == null ? null : d.devcontainerDir().toAbsolutePath().normalize();
            // A devcontainer.json at the repo root has the repo for its folder: that is not a context to ship whole.
            if (dcDir != null && !dcDir.equals(repo) && context.startsWith(dcDir)) {
                try (Stream<Path> walk = Files.walk(context)) {
                    for (Path p : (Iterable<Path>) walk.sorted()::iterator) {
                        if (isRegular(p) && !inGit(repo, p)) c.add("base/" + rel(context, p), p);
                    }
                }
            } else {
                shipCopySources(c, repo, context, df);
            }
        } else {
            fromRef = d.baseRef() != null ? d.baseRef() : DEFAULT_BASE;
        }

        String fragment = null;
        Path fragmentFile = repo.resolve(FRAGMENT);
        // The default image takes nothing of the repo's: worker-image default is the way out of a fragment
        // that does not build (detection says DEFAULT only when there is no fragment at all).
        boolean withFragment = d.source() != Detection.Source.DEFAULT;
        if (withFragment && Files.isSymbolicLink(repo.resolve(".orange"))) {
            throw new Refused(".orange is a symbolic link: " + HINT);
        }
        if (withFragment && isRegular(fragmentFile) && linkFree(repo, fragmentFile)) {
            fragment = readString(fragmentFile, c);
            c.count(fragment.length());
            Optional<String> bad = WorkerDockerfile.refusal(fragment);
            if (bad.isPresent()) throw new Refused(bad.get());
            c.shippedOnly(FRAGMENT);
            Path orange = repo.resolve(".orange");
            try (Stream<Path> walk = Files.walk(orange)) {
                for (Path p : (Iterable<Path>) walk.sorted()::iterator) {
                    if (!isRegular(p) || p.equals(fragmentFile)) continue;
                    c.add("fragment/" + rel(orange, p), p);
                }
            }
        }

        String dockerfile = WorkerDockerfile.render(d, fragment, v, layer, fromRef);
        byte[] dockerfileBytes = dockerfile.getBytes(StandardCharsets.UTF_8);
        c.count(dockerfileBytes.length);
        c.files.put("Dockerfile", Tar.Entry.of(dockerfileBytes));

        MessageDigest md = sha256();
        field(md, layer.text());
        field(md, layer.claudeVersion());
        field(md, layer.dockerStaticVersion());
        field(md, layer.dockerStaticSha256());
        field(md, layer.buildxVersion());
        field(md, layer.buildxSha256());
        field(md, layer.uidGid());
        field(md, d.baseRef() == null ? "" : d.baseRef());
        for (var a : args.entrySet()) {
            field(md, a.getKey());
            field(md, a.getValue());
        }
        for (var e : new ArrayList<>(c.files.entrySet())) {
            field(md, e.getKey());
            field(md, e.getValue().executable() ? "x" : "-");
            Tar.Entry sealed = digestEntry(md, e.getValue());
            c.files.put(e.getKey(), sealed);
        }
        field(md, fragment == null ? "" : fragment);
        field(md, v.dbValue());
        String hash = HexFormat.of().formatHex(md.digest());
        List<String> shipped = new ArrayList<>(c.shipped);
        Collections.sort(shipped);
        return new Inputs(hash, d.baseRef(), Collections.unmodifiableList(shipped), Optional.empty(), c.files, repo);
    }

    /** The files collected so far, with the size cap kept as they are added. */
    private static final class Collected {
        final Path repo;
        final SortedMap<String, Tar.Entry> files = new TreeMap<>();
        final java.util.Set<String> shipped = new java.util.TreeSet<>();
        long total;

        Collected(Path repo) { this.repo = repo; }

        void shippedOnly(String repoRelative) { shipped.add(repoRelative); }

        void count(long n) throws Refused {
            total += n;
            if (total > MAX_CONTEXT_BYTES) {
                throw new Refused("the files the image is built from come to more than 200 MB: " + HINT);
            }
        }

        void add(String name, Path p) throws Refused, IOException {
            if (files.containsKey(name)) return;
            if (!isRegular(p) || !linkFree(repo, p)) return;
            long size = Files.size(p);
            count(size);
            files.put(name, Tar.Entry.ofFile(p, size, executable(p)));
            shipped.add(rel(repo, p));
        }
    }

    private static void shipCopySources(Collected c, Path repo, Path context, Path dockerfile) throws Refused, IOException {
        List<String> stages = new ArrayList<>();
        String text = readString(dockerfile, c);
        for (var i : DockerfileText.parse(text)) {
            switch (i.name()) {
                case "FROM" -> {
                    String[] t = i.args().split("\\s+");
                    boolean named = t.length >= 3 && t[t.length - 2].equalsIgnoreCase("AS");
                    stages.add(named ? t[t.length - 1].toLowerCase(Locale.ROOT) : "");
                }
                case "COPY", "ADD" -> copy(c, repo, context, i, stages);
                default -> { }
            }
        }
    }

    private static void copy(Collected c, Path repo, Path context, DockerfileText.Instruction i, List<String> stages)
            throws Refused, IOException {
        List<String> tokens = tokens(i.args());
        List<String> sources = new ArrayList<>();
        boolean fromStage = false;
        for (String t : tokens) {
            if (t.startsWith("--")) {
                if (t.toLowerCase(Locale.ROOT).startsWith("--from=")) {
                    String f = t.substring("--from=".length()).toLowerCase(Locale.ROOT);
                    boolean index = f.matches("\\d{1,4}") && Integer.parseInt(f) < stages.size() - 1;
                    if (f.isEmpty() || f.contains("$") || !(stages.contains(f) || index)) {
                        throw new Refused("a COPY --from of an image outside the Dockerfile: " + HINT);
                    }
                    fromStage = true;
                }
                continue;
            }
            sources.add(t);
        }
        if (fromStage || sources.size() < 2) return;
        sources = sources.subList(0, sources.size() - 1);
        for (String src : sources) {
            if (src.startsWith("<<")) continue;
            if (src.contains("$")) throw new Refused("a " + i.name() + " source that uses an ARG (" + src + "): " + HINT);
            if (URL.matcher(src).matches()) throw new Refused("an ADD of a URL (" + src + "): " + HINT);
            String rel = src.startsWith("/") ? src.replaceFirst("^/+", "") : src;
            Path first = context.resolve(rel).normalize();
            if (!first.startsWith(context) || !first.startsWith(repo)) {
                throw new Refused(i.name() + " source " + src + " is outside the build context: " + HINT);
            }
            if (!linkFree(repo, context.resolve(rel))) continue;
            for (Path p : expand(context, rel)) {
                if (!p.startsWith(context) || !p.startsWith(repo)) {
                    throw new Refused(i.name() + " source " + src + " is outside the build context: " + HINT);
                }
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    try (Stream<Path> walk = Files.walk(p)) {
                        for (Path f : (Iterable<Path>) walk.sorted()::iterator) {
                            if (isRegular(f) && !inGit(repo, f)) c.add("base/" + rel(context, f), f);
                        }
                    }
                } else if (isRegular(p) && !inGit(repo, p)) {
                    c.add("base/" + rel(context, p), p);
                }
            }
        }
    }

    private static List<Path> expand(Path context, String pattern) throws IOException {
        if (pattern.isEmpty() || pattern.equals(".")) return List.of(context);
        if (!Pattern.compile("[*?\\[]").matcher(pattern).find()) {
            Path p = context.resolve(pattern).normalize();
            return Files.exists(p, LinkOption.NOFOLLOW_LINKS) ? List.of(p) : List.of();
        }
        PathMatcher m = context.getFileSystem().getPathMatcher("glob:" + pattern.replaceFirst("^\\./", ""));
        List<Path> found = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(context)) {
            for (Path p : (Iterable<Path>) walk.sorted()::iterator) {
                if (!p.equals(context) && m.matches(context.relativize(p))) found.add(p);
            }
        }
        return found;
    }

    /** Splits a COPY's arguments: a JSON array, or words (quotes stripped). */
    private static List<String> tokens(String args) {
        String a = args.strip();
        if (a.startsWith("[")) {
            try {
                JsonNode n = JSON.readTree(a);
                List<String> out = new ArrayList<>();
                if (n != null && n.isArray()) n.forEach(x -> out.add(x.asText()));
                return out;
            } catch (IOException e) {
                // not JSON: read it as words
            }
        }
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean any = false;
        for (int k = 0; k < a.length(); k++) {
            char ch = a.charAt(k);
            if (quote != 0) {
                if (ch == quote) quote = 0; else cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                any = true;
            } else if (Character.isWhitespace(ch)) {
                if (cur.length() > 0 || any) out.add(cur.toString());
                cur.setLength(0);
                any = false;
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0 || any) out.add(cur.toString());
        return out;
    }

    private static Path inside(Path repo, Path p, String what) throws Refused {
        Path n = p.toAbsolutePath().normalize();
        if (!n.startsWith(repo)) throw new Refused(what + " is outside the repository: " + HINT);
        return n;
    }

    /**
     * Whether no part of {@code p} below the repository root is a symbolic link. NOFOLLOW_LINKS covers only the last
     * part of a path, so every directory above it is looked at too; a path that does not lie under the root fails.
     */
    static boolean linkFree(Path repo, Path p) {
        Path abs = p.toAbsolutePath();
        if (!abs.normalize().startsWith(repo)) return false;
        Path rel;
        try {
            rel = repo.relativize(abs);
        } catch (IllegalArgumentException e) {
            return false;
        }
        Path cur = repo;
        for (Path part : rel) {
            cur = cur.resolve(part);
            if (Files.isSymbolicLink(cur)) return false;
        }
        return true;
    }

    /** Whether a path is inside a {@code .git} directory, which is never shipped. */
    private static boolean inGit(Path repo, Path p) {
        for (Path part : repo.relativize(p)) if (part.toString().equals(".git")) return true;
        return false;
    }

    private static boolean isRegular(Path p) {
        return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean executable(Path p) {
        try {
            return Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS).contains(PosixFilePermission.OWNER_EXECUTE);
        } catch (UnsupportedOperationException | IOException e) {
            return false;
        }
    }

    private static String rel(Path base, Path p) {
        return base.relativize(p).toString().replace('\\', '/');
    }

    private static String readString(Path p, Collected c) throws Refused, IOException {
        if (!isRegular(p) || !linkFree(c.repo, p)) throw new Refused(c.repo.relativize(p) + " is not a regular file: " + HINT);
        long size = Files.size(p);
        if (size > MAX_CONTEXT_BYTES) throw new Refused("the files the image is built from come to more than 200 MB: " + HINT);
        try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A length-prefixed field, so that two inputs never run into each other. */
    private static void field(MessageDigest md, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        md.update((b.length + ":").getBytes(StandardCharsets.US_ASCII));
        md.update(b);
    }

    /** Adds the entry to the hash and returns it with the digest of the bytes just read, checked again at write time. */
    private static Tar.Entry digestEntry(MessageDigest md, Tar.Entry e) throws IOException {
        md.update((e.size() + ":").getBytes(StandardCharsets.US_ASCII));
        if (e.bytes() != null) {
            md.update(e.bytes());
            return e;
        }
        MessageDigest own = sha256();
        long n = 0;
        try (InputStream in = Files.newInputStream(e.file(), LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)) {
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) {
                md.update(buf, 0, r);
                own.update(buf, 0, r);
                n += r;
            }
        }
        if (n != e.size()) throw new IOException(e.file().getFileName() + " changed while it was read");
        return Tar.Entry.ofFile(e.file(), e.size(), e.executable(), own.digest());
    }
}
