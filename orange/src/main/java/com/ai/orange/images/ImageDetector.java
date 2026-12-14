package com.ai.orange.images;

import com.ai.orange.evidence.EvidenceDetector;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Says which base image a project's repo asks for (spec §6.2): the user's convention, then a
 * devcontainer, then its build files, then a committed {@code .orange/worker.Dockerfile} on the default base,
 * else the default. Pure: files in, a {@link Detection} out.
 * Only regular files are read and never through a link, so a repo cannot point it elsewhere.
 */
public final class ImageDetector {

    private enum Lang { JAVA, NODE, PYTHON, GO, RUST }

    private record Candidate(Path dir, String label, Lang lang) {}

    /** The prefix of the tags orange gives its own images. */
    private static final String OWN_TAG_PREFIX = "orange-project-";
    private static final long MAX_READ = 1_000_000;
    private static final Pattern CD = Pattern.compile("^cd\\s+(\\S+)\\s*&&");
    private static final Pattern JAVA_LANG = Pattern.compile("JavaLanguageVersion\\.of\\(\\s*(\\d+)\\s*\\)");
    private static final Pattern MAVEN_RELEASE = Pattern.compile(
            "<(?:maven\\.compiler\\.release|java\\.version)>\\s*(\\d+(?:\\.\\d+)?)\\s*<");
    private static final Pattern REQUIRES_PYTHON = Pattern.compile("requires-python\\s*=\\s*[\"'][^\"']*?(\\d+\\.\\d+)");
    private static final Pattern GO_VERSION = Pattern.compile("(?m)^go\\s+(\\d+\\.\\d+)");
    private static final Pattern CHANNEL = Pattern.compile("(?m)^\\s*channel\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern RUST_VERSION = Pattern.compile("^(\\d+\\.\\d+)(?:\\.\\d+)?$");
    private static final ObjectMapper JSONC = new ObjectMapper(JsonFactory.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .disable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
            .build());

    private ImageDetector() {}

    /** Why a {@code worker-image} convention value is refused; empty when it is valid. */
    public static Optional<String> validConvention(String value) {
        if (value == null || value.isBlank()) return Optional.of("the image is empty");
        if (value.startsWith("-")) return Optional.of("an image cannot start with '-'");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return Optional.of("an image cannot hold spaces or control characters");
            }
        }
        if (value.startsWith(OWN_TAG_PREFIX)) return Optional.of("an image cannot be one of orange's own (" + OWN_TAG_PREFIX + "...)");
        return Optional.empty();
    }

    /** {@code convention} is the user's {@code worker-image} value, null when unset. */
    public static Detection detect(Path root, String convention, List<String> evidenceCommands) {
        List<String> notes = new ArrayList<>();
        if (convention != null) {
            Optional<String> bad = validConvention(convention);
            if (bad.isPresent()) {
                return new Detection(Detection.Source.CONVENTION, null, null, null, Map.of(), null, notes, bad);
            }
            if (convention.equals("default")) {
                notes.add("the worker-image convention says default");
                return new Detection(Detection.Source.DEFAULT, null, null, null, Map.of(), null, notes, Optional.empty());
            }
            notes.add("the worker-image convention names the image");
            return new Detection(Detection.Source.CONVENTION, convention, null, null, Map.of(), null, notes, Optional.empty());
        }
        Detection dev = devcontainer(root, notes);
        if (dev != null) return dev;
        Detection files = buildFiles(root, evidenceCommands == null ? List.of() : evidenceCommands, notes);
        if (files != null) return files;
        // A committed fragment asks for an image of its own, on the default base (R5 final review I5): ensure,
        // a task's candidate and the build all read it here, so their inputs agree. (A .orange that is a link is
        // passed on too, so that the inputs refuse it rather than leave it unsaid.) Only the worker-image
        // convention's explicit default ignores a fragment: it is the user's way out of one that does not build.
        if (regular(root, root.resolve(ImageInputs.FRAGMENT)) || Files.isSymbolicLink(root.resolve(".orange"))) {
            notes.add("no devcontainer and no build files, but " + ImageInputs.FRAGMENT + ": the default base with it");
            return new Detection(Detection.Source.FRAGMENT, ImageInputs.DEFAULT_BASE, null, null, Map.of(), null,
                    notes, Optional.empty());
        }
        notes.add("no devcontainer and no build files: the default image");
        return new Detection(Detection.Source.DEFAULT, null, null, null, Map.of(), null, notes, Optional.empty());
    }

    // ---- devcontainer ----

    private static Detection devcontainer(Path root, List<String> notes) {
        List<Path> files = new ArrayList<>();
        files.add(root.resolve(".devcontainer/devcontainer.json"));
        files.add(root.resolve(".devcontainer.json"));
        Path folder = root.resolve(".devcontainer");
        if (isDir(root, folder)) {
            for (Path d : sortedDirs(folder)) files.add(d.resolve("devcontainer.json"));
        }
        for (Path file : files) {
            if (!regular(root, file)) continue;
            JsonNode json;
            try {
                if (Files.size(file) > MAX_READ) {
                    notes.add(root.relativize(file) + " is too large to read");
                    continue;
                }
                json = JSONC.readTree(Files.readString(file));
            } catch (IOException | RuntimeException e) {
                notes.add(root.relativize(file) + " could not be read as JSON");
                continue;
            }
            if (json == null || !json.isObject()) {
                notes.add(root.relativize(file) + " is not a JSON object");
                continue;
            }
            return fromDevcontainer(root, file, json, notes);
        }
        return null;
    }

    private static Detection fromDevcontainer(Path root, Path file, JsonNode json, List<String> notes) {
        Path dir = file.getParent();
        String where = root.relativize(file).toString();
        if (json.hasNonNull("dockerComposeFile")) {
            notes.add(where + " uses dockerComposeFile, which orange does not support: build files decide");
            return null;
        }
        Detection result = null;
        JsonNode image = json.get("image");
        JsonNode build = json.get("build");
        if (image != null && image.isTextual() && !image.asText().isBlank()) {
            String ref = image.asText();
            Optional<String> bad = validConvention(ref);
            if (ref.contains("${")) {
                result = refused(dir, notes, where + " image uses a variable (${…}): set worker-image or use .orange/worker.Dockerfile");
            } else if (bad.isPresent()) {
                result = refused(dir, notes, where + " image: " + bad.get());
            } else {
                result = new Detection(Detection.Source.DEVCONTAINER, ref, dir, null, Map.of(), null, notes, Optional.empty());
            }
        } else if (build != null && build.isObject() && build.path("dockerfile").isTextual()) {
            result = fromBuild(root, dir, build, notes, where);
        }
        if (result == null) {
            notes.add(where + " names no image and no build: build files decide");
            return null;
        }
        if (json.has("features")) notes.add("devcontainer features are ignored");
        for (String hook : List.of("onCreateCommand", "updateContentCommand", "postCreateCommand",
                "postStartCommand", "postAttachCommand", "initializeCommand")) {
            if (json.has(hook)) {
                notes.add("devcontainer lifecycle commands are ignored");
                break;
            }
        }
        return result;
    }

    private static Detection fromBuild(Path root, Path dir, JsonNode build, List<String> notes, String where) {
        Map<String, String> args = new LinkedHashMap<>();
        JsonNode a = build.get("args");
        if (a != null && a.isObject()) {
            a.fields().forEachRemaining(e -> args.put(e.getKey(), e.getValue().asText()));
        }
        for (Map.Entry<String, String> e : args.entrySet()) {
            if (e.getValue().contains("${localEnv:") || e.getKey().contains("${localEnv:")) {
                return refused(dir, notes, "build.args uses ${localEnv:…}: use .orange/worker.Dockerfile or set worker-image");
            }
        }
        Path dockerfile = dir.resolve(build.get("dockerfile").asText()).normalize();
        Path context = dir.resolve(build.path("context").asText(".")).normalize();
        Path r = root.normalize();
        if (!dockerfile.startsWith(r) || !context.startsWith(r)) {
            return refused(dir, notes, where + " build points outside the repository");
        }
        return new Detection(Detection.Source.DEVCONTAINER, null, dir, dockerfile,
                Collections.unmodifiableMap(args), context, notes, Optional.empty());
    }

    private static Detection refused(Path dir, List<String> notes, String reason) {
        return new Detection(Detection.Source.DEVCONTAINER, null, dir, null, Map.of(), null, notes, Optional.of(reason));
    }

    // ---- build files ----

    private static Detection buildFiles(Path root, List<String> evidence, List<String> notes) {
        List<Candidate> found = candidates(root, root);
        if (found.isEmpty()) {
            for (Path d : sortedDirs(root)) {
                String name = d.getFileName().toString();
                if (name.startsWith(".")) continue;
                found.addAll(candidates(root, d));
            }
        }
        if (found.isEmpty()) return null;

        Candidate pick = null;
        List<Candidate> pool = found;
        String cd = evidenceDir(evidence);
        if (cd != null) {
            List<Candidate> there = found.stream().filter(c -> c.label().equals(cd + "/")).toList();
            if (!there.isEmpty()) {
                pool = there;
                notes.add("the evidence command enters " + cd + "/");
            }
        }
        if (pool.size() > 1) pick = byFirstCommand(pool);
        if (pick == null) pick = pool.stream().min((x, y) -> x.lang().compareTo(y.lang())).orElseThrow();
        final Candidate chosen = pick;
        for (Candidate c : found) {
            if (c != chosen) notes.add(c.label() + " (" + c.lang().name().toLowerCase() + ") is left out: use .orange/worker.Dockerfile or set worker-image");
        }
        String ref = switch (chosen.lang()) {
            case JAVA -> "eclipse-temurin:" + javaVersion(chosen.dir()) + "-jdk";
            case NODE -> nodeRef(chosen.dir());
            case PYTHON -> pythonRef(chosen.dir());
            case GO -> "golang:" + goVersion(chosen.dir()) + "-bookworm";
            case RUST -> "rust:" + rustChannel(chosen.dir()) + "-bookworm";
        };
        notes.add("detected " + chosen.lang().name().toLowerCase() + " in " + chosen.label());
        return new Detection(Detection.Source.BUILD_FILES, ref, null, null, Map.of(), null, notes, Optional.empty());
    }

    private static String evidenceDir(List<String> evidence) {
        if (evidence.isEmpty()) return null;
        Matcher m = CD.matcher(evidence.get(0).strip());
        if (!m.find()) return null;
        String d = m.group(1);
        while (d.startsWith("./")) d = d.substring(2);
        while (d.endsWith("/")) d = d.substring(0, d.length() - 1);
        if (d.isEmpty() || d.equals(".") || d.contains("/") || d.contains("..")) return null;
        return d;
    }

    /** The language of the first command EvidenceDetector finds, scanning directories in order. */
    private static Candidate byFirstCommand(List<Candidate> pool) {
        for (Candidate c : pool) {
            List<String> commands = EvidenceDetector.detect(c.dir());
            if (commands.isEmpty()) continue;
            Lang lang = langOf(commands.get(0));
            if (lang == null) continue;
            for (Candidate d : pool) {
                if (d.dir().equals(c.dir()) && d.lang() == lang) return d;
            }
        }
        return null;
    }

    private static Lang langOf(String command) {
        if (command.contains("gradle") || command.contains("mvn")) return Lang.JAVA;
        if (command.startsWith("npm")) return Lang.NODE;
        if (command.startsWith("cargo")) return Lang.RUST;
        if (command.startsWith("go ")) return Lang.GO;
        if (command.startsWith("pytest")) return Lang.PYTHON;
        return null;
    }

    private static List<Candidate> candidates(Path root, Path dir) {
        String label = dir.equals(root) ? "./" : dir.getFileName() + "/";
        List<Candidate> out = new ArrayList<>();
        if (has(root, dir, "gradlew", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
                "mvnw", "pom.xml")) out.add(new Candidate(dir, label, Lang.JAVA));
        if (has(root, dir, "package.json")) out.add(new Candidate(dir, label, Lang.NODE));
        if (has(root, dir, "pyproject.toml", "requirements.txt", "setup.py", "setup.cfg", "Pipfile", ".python-version",
                "pytest.ini", "tox.ini")) out.add(new Candidate(dir, label, Lang.PYTHON));
        if (has(root, dir, "go.mod")) out.add(new Candidate(dir, label, Lang.GO));
        if (has(root, dir, "Cargo.toml")) out.add(new Candidate(dir, label, Lang.RUST));
        return out;
    }

    private static int javaVersion(Path dir) {
        for (String f : List.of("build.gradle.kts", "build.gradle")) {
            Matcher m = JAVA_LANG.matcher(read(dir.resolve(f)));
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        Integer v = major(read(dir.resolve(".java-version")).strip());
        if (v != null) return v;
        Matcher m = MAVEN_RELEASE.matcher(read(dir.resolve("pom.xml")));
        if (m.find()) {
            v = major(m.group(1));
            if (v != null) return v;
        }
        return 21;
    }

    private static String nodeRef(Path dir) {
        for (String f : List.of(".nvmrc", ".node-version")) {
            String s = read(dir.resolve(f)).strip();
            if (s.startsWith("v")) s = s.substring(1);
            Integer v = leadingInt(s);
            if (v != null) return "node:" + v + "-bookworm";
        }
        try {
            String engines = JSONC.readTree(read(dir.resolve("package.json"))).path("engines").path("node").asText("");
            Matcher m = Pattern.compile("(\\d+)").matcher(engines);
            if (m.find()) return "node:" + m.group(1) + "-bookworm";
        } catch (IOException | RuntimeException e) {
            // unreadable package.json: the default below
        }
        return "node:lts-bookworm";
    }

    private static String pythonRef(Path dir) {
        Matcher m = Pattern.compile("^(\\d+\\.\\d+)").matcher(read(dir.resolve(".python-version")).strip());
        if (m.find()) return "python:" + m.group(1) + "-bookworm";
        m = REQUIRES_PYTHON.matcher(read(dir.resolve("pyproject.toml")));
        if (m.find()) return "python:" + m.group(1) + "-bookworm";
        return "python:3-bookworm";
    }

    private static String goVersion(Path dir) {
        Matcher m = GO_VERSION.matcher(read(dir.resolve("go.mod")));
        return m.find() ? m.group(1) : "1";
    }

    private static String rustChannel(Path dir) {
        String s = read(dir.resolve("rust-toolchain.toml"));
        Matcher c = CHANNEL.matcher(s);
        String channel = c.find() ? c.group(1) : read(dir.resolve("rust-toolchain")).strip();
        Matcher m = RUST_VERSION.matcher(channel);
        return m.find() ? m.group(1) : "1";
    }

    // ---- reading ----

    /** "17", "17.0.2" give 17; "1.8" gives 8. */
    private static Integer major(String s) {
        Matcher m = Pattern.compile("^(\\d+)(?:\\.(\\d+))?").matcher(s);
        if (!m.find()) return null;
        int first = Integer.parseInt(m.group(1));
        if (first == 1 && m.group(2) != null) return Integer.parseInt(m.group(2));
        return first;
    }

    private static Integer leadingInt(String s) {
        Matcher m = Pattern.compile("^(\\d+)").matcher(s);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private static boolean has(Path root, Path dir, String... names) {
        for (String n : names) {
            if (regular(root, dir.resolve(n))) return true;
        }
        return false;
    }

    /** A regular file under root with no link on its way (a link counts as absent). */
    private static boolean regular(Path root, Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        for (Path p = file.getParent(); p != null && !p.equals(root) && p.startsWith(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) return false;
        }
        return true;
    }

    private static boolean isDir(Path root, Path dir) {
        return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    private static List<Path> sortedDirs(Path parent) {
        try (Stream<Path> s = Files.list(parent)) {
            return s.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String read(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_READ) return "";
            return Files.readString(file);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
