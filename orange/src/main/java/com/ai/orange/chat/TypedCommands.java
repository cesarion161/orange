package com.ai.orange.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether the user typed a call themselves (the user's decision on PR #45): six calls on the critical
 * list, {@code orange_set base-branch}, {@code orange_set done}, {@code orange_project_update add_repo},
 * {@code orange_track} (the user's decision of 2026-12-13), {@code orange_set evidence-docker} to true (R5
 * spec §7.1) and {@code orange_set worker-image} (an image, not {@code default}), run from a chat without a Confirm tap when one of the user's own messages that the chat run
 * answers is that very command; otherwise they wait for Confirm like the rest of the list.
 *
 * <p>Only the user's stored messages of the run's turn are read, never anything the model says or read.
 * A message counts only when the whole of it (bar a leading "please" and a closing full stop) is one
 * command in a small fixed grammar, so a negation, a question, a quote or a pasted text around it is no
 * command. The command is parsed, and the call must equal it exactly: the same value (the same set of
 * words for done), the same repo, the project it names (or the chat's own when it names none), the session
 * and the node it names (or none). When in doubt the answer is no, which only costs a tap.
 *
 * <p>The grammar:
 * <pre>
 *   set|change|switch|make  [the] base branch [of|for|in [project] P] [for session S] to VALUE
 *   use VALUE as [the] base branch [of|for|in [project] P] [for session S]
 *   set|change|make  [the] done [convention] [of|for|in [project] P] [for session S] to LIST|[]|nothing|none
 *   add|attach|link|connect|move [the] [repo|repository|checkout] REPO [on node N] [to|into|in [the] [project] P | this project]
 *   track [the] [repo|repository|checkout] REPO
 *   set [the] evidence-docker [convention] [of|for|in [project] P] to true
 *   set|change|make  [the] worker image [convention] [of|for|in [project] P] to IMAGE
 * </pre>
 * Words are case-insensitive, {@code base-branch} and {@code base_branch} are the same key (so are
 * {@code evidence-docker}, {@code evidence_docker} and {@code evidence docker}, and the same for
 * {@code worker-image}), a value may be
 * wrapped in backticks or quotes, a bare {@code owner/name} without the noun is a repo only when orange knows it
 * (the caller passes those keys, lowercased; {@code track} names no project, so its owner/name needs no such
 * check: the verb says it is a repo), and a GitHub URL ({@code https://github.com/o/n[.git]}) is its {@code o/n}.
 */
public final class TypedCommands {

    /** What the run answers: the user's messages of its turn, and the chat's project if it has one. */
    public record Turn(List<String> userMessages, UUID chatProjectId, String chatProjectName) {
        public static final Turn NONE = new Turn(List.of(), null, null);

        public Turn {
            userMessages = userMessages == null ? List.of() : List.copyOf(userMessages);
        }
    }

    /** A parsed command. {@code project}, {@code session}, {@code node} null when the message names none. */
    record Command(String tool, String key, Object value, String project, String session, String node) {}

    private static final String WORD = "(\\S+)";
    private static final String SCOPE = "(?:\\s+(?:of|for|in)\\s+(?:project\\s+)?" + WORD + ")?"
            + "(?:\\s+for\\s+session\\s+" + WORD + ")?";
    private static final String KEY_BASE = "base[\\s_-]?branch";
    private static final Pattern SET_BASE = Pattern.compile(
            "(?:set|change|switch|make)\\s+(?:the\\s+)?" + KEY_BASE + SCOPE + "\\s+to\\s+" + WORD,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern USE_BASE = Pattern.compile(
            "use\\s+" + WORD + "\\s+as\\s+(?:the\\s+)?" + KEY_BASE + SCOPE, Pattern.CASE_INSENSITIVE);
    private static final Pattern SET_DONE = Pattern.compile(
            "(?:set|change|make)\\s+(?:the\\s+)?done(?:\\s+convention)?" + SCOPE + "\\s+to\\s+(.+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_REPO = Pattern.compile(
            "(?:add|attach|link|connect|move)\\s+(?:the\\s+)?(?:(?:repo|repository|checkout)\\s+)?" + WORD
                    + "(?:\\s+on\\s+node\\s+" + WORD + ")?"
                    + "(?:\\s+(?:to|into|in)\\s+(?:(this)\\s+project|(?:the\\s+)?(?:project\\s+)?" + WORD + "))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SET_DOCKER = Pattern.compile(
            "set\\s+(?:the\\s+)?evidence[\\s_-]?docker(?:\\s+convention)?"
                    + "(?:\\s+(?:of|for|in)\\s+(?:project\\s+)?" + WORD + ")?\\s+to\\s+" + WORD,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SET_IMAGE = Pattern.compile(
            "(?:set|change|make)\\s+(?:the\\s+)?worker[\\s_-]?image(?:\\s+convention)?"
                    + "(?:\\s+(?:of|for|in)\\s+(?:project\\s+)?" + WORD + ")?\\s+to\\s+" + WORD,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACK = Pattern.compile(
            "track\\s+(?:the\\s+)?(?:(?:repo|repository|checkout)\\s+)?" + WORD, Pattern.CASE_INSENSITIVE);
    /** The command says it is a repo: {@code add the repo …}, {@code attach checkout …}. */
    private static final Pattern NAMES_REPO = Pattern.compile(
            "(?:add|attach|link|connect|move)\\s+(?:the\\s+)?(?:repo|repository|checkout)\\s", Pattern.CASE_INSENSITIVE);
    /** What a repo looks like without the noun: {@code owner/name}, a GitHub URL, or an absolute path. */
    private static final Pattern REPO_SHAPE = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9._-]+|https?://(?:www\\.)?github\\.com/\\S+|/\\S+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern OWNER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9._-]+");
    private static final Pattern PLEASE = Pattern.compile("^(?:please[,\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern GITHUB_URL =
            Pattern.compile("^https?://(?:www\\.)?github\\.com/([^/\\s]+/[^/\\s]+?)(?:\\.git)?/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOTHING = Pattern.compile("\\[\\s*]|none|nothing|empty", Pattern.CASE_INSENSITIVE);
    /** The arguments a typed add_repo may carry: anything else (a rename, a status) waits for Confirm. */
    private static final Set<String> ADD_REPO_ARGS = Set.of("project", "add_repo", "node");
    private static final Set<String> SET_ARGS = Set.of("project", "key", "value", "session");
    private static final Set<String> TRACK_ARGS = Set.of("repo");

    private TypedCommands() {}

    /** Whether one of the turn's messages is exactly this call; false for any other tool or key. */
    public static boolean typed(String tool, JsonNode args, Turn turn, Set<String> knownRepoKeys) {
        if (tool == null || args == null || !args.isObject() || turn == null) return false;
        for (String message : turn.userMessages()) {
            Optional<Command> command = parse(message, knownRepoKeys);
            if (command.isPresent() && matches(command.get(), tool, args, turn)) return true;
        }
        return false;
    }

    /** The one command a whole message is, if it is one. */
    static Optional<Command> parse(String message, Set<String> knownRepoKeys) {
        if (message == null) return Optional.empty();
        String s = PLEASE.matcher(message.strip()).replaceFirst("");
        if (s.endsWith(".") || s.endsWith("!")) s = s.substring(0, s.length() - 1).stripTrailing();
        if (s.isEmpty() || s.indexOf('\n') >= 0) return Optional.empty();
        Matcher m;
        if ((m = SET_BASE.matcher(s)).matches()) {
            return Optional.of(new Command("orange_set", "base-branch", unwrap(m.group(3)), unwrap(m.group(1)),
                    unwrap(m.group(2)), null));
        }
        if ((m = USE_BASE.matcher(s)).matches()) {
            return Optional.of(new Command("orange_set", "base-branch", unwrap(m.group(1)), unwrap(m.group(2)),
                    unwrap(m.group(3)), null));
        }
        if ((m = SET_DONE.matcher(s)).matches()) {
            Set<String> words = doneWords(m.group(3));
            if (words == null) return Optional.empty();
            return Optional.of(new Command("orange_set", "done", words, unwrap(m.group(1)), unwrap(m.group(2)), null));
        }
        if ((m = SET_DOCKER.matcher(s)).matches()) {
            // Only turning it on is on the list: anything else typed is no command.
            if (!"true".equalsIgnoreCase(unwrap(m.group(2)))) return Optional.empty();
            return Optional.of(new Command("orange_set", "evidence-docker", Boolean.TRUE, unwrap(m.group(1)), null,
                    null));
        }
        if ((m = SET_IMAGE.matcher(s)).matches()) {
            return Optional.of(new Command("orange_set", "worker-image", unwrap(m.group(2)), unwrap(m.group(1)), null,
                    null));
        }
        if ((m = ADD_REPO.matcher(s)).matches()) {
            // "add tests", "move docs to x": without the noun, only a value shaped as a repo is a repo.
            String word = unwrap(m.group(1));
            if (!NAMES_REPO.matcher(s).lookingAt()) {
                if (!REPO_SHAPE.matcher(word).matches()) return Optional.empty();
                // A bare owner/name is only a repo when orange knows it ("add docs/api" may be a path or a phrase).
                if (OWNER_NAME.matcher(word).matches()
                        && (knownRepoKeys == null || !knownRepoKeys.contains(word.toLowerCase(Locale.ROOT)))) {
                    return Optional.empty();
                }
            }
            String project = m.group(3) != null ? null : unwrap(m.group(4));
            return Optional.of(new Command("orange_project_update", null, repo(unwrap(m.group(1))), project, null,
                    unwrap(m.group(2))));
        }
        if ((m = TRACK.matcher(s)).matches()) {
            String word = unwrap(m.group(1));
            if (!REPO_SHAPE.matcher(word).matches()) return Optional.empty();
            // A GitHub URL counts only when it is the repo itself, not a page in it (…/tree/main, …/pull/3).
            if (word.contains("://") && !GITHUB_URL.matcher(word).matches()) return Optional.empty();
            return Optional.of(new Command("orange_track", null, repo(word), null, null, null));
        }
        return Optional.empty();
    }

    private static boolean matches(Command c, String tool, JsonNode args, Turn turn) {
        if (!c.tool().equals(tool)) return false;
        // A track names a repo, never a project: the repo decides the project.
        if ("orange_track".equals(tool)) return track(c, args);
        if (!projectOk(c.project(), args, turn)) return false;
        return switch (tool) {
            case "orange_set" -> set(c, args);
            case "orange_project_update" -> addRepo(c, args);
            default -> false;
        };
    }

    private static boolean set(Command c, JsonNode args) {
        if (!onlyArgs(args, SET_ARGS)) return false;
        if (!c.key().equals(text(args, "key").toLowerCase(Locale.ROOT))) return false;
        if (!sameOptional(c.session(), args, "session", false)) return false;
        JsonNode value = args.get("value");
        if (value == null) return false;
        if ("base-branch".equals(c.key()) || "worker-image".equals(c.key())) {
            return value.isTextual() && value.asText().equals(c.value());
        }
        if ("evidence-docker".equals(c.key())) {
            return value.isBoolean() ? value.asBoolean() : value.isTextual() && "true".equalsIgnoreCase(value.asText().strip());
        }
        if (!value.isArray()) return false;
        Set<String> called = new HashSet<>();
        for (JsonNode v : value) {
            if (!v.isTextual() || !called.add(v.asText().toLowerCase(Locale.ROOT))
                    || !v.asText().equals(v.asText().strip())) {
                return false;
            }
        }
        return called.equals(c.value());
    }

    private static boolean addRepo(Command c, JsonNode args) {
        if (!onlyArgs(args, ADD_REPO_ARGS)) return false;
        String repo = text(args, "add_repo");
        if (repo.isEmpty()) return false;
        String typed = (String) c.value();
        boolean same = repo.startsWith("/") ? repo.equals(typed)
                : repo.toLowerCase(Locale.ROOT).equals(typed.toLowerCase(Locale.ROOT));
        if (!same) return false;
        String node = text(args, "node");
        String typedNode = c.node() == null ? "local" : c.node();
        return (node.isEmpty() ? "local" : node).equals(typedNode);
    }

    private static boolean track(Command c, JsonNode args) {
        if (!onlyArgs(args, TRACK_ARGS)) return false;
        String called = repo(text(args, "repo"));
        if (called.isEmpty()) return false;
        String typed = (String) c.value();
        return called.startsWith("/") ? called.equals(typed) : called.equalsIgnoreCase(typed);
    }

    /**
     * The project of the call is the one the command names, or the chat's own when it names none (a chat
     * without a project then has nothing to match).
     */
    private static boolean projectOk(String named, JsonNode args, Turn turn) {
        String project = text(args, "project");
        if (project.isEmpty()) return false;
        if (named != null) return project.equalsIgnoreCase(named);
        return (turn.chatProjectId() != null && project.equalsIgnoreCase(turn.chatProjectId().toString()))
                || (turn.chatProjectName() != null && project.equalsIgnoreCase(turn.chatProjectName()));
    }

    /** A string argument the command names exactly, or one the call leaves out when the command does. */
    private static boolean sameOptional(String typed, JsonNode args, String key, boolean ignoreCase) {
        JsonNode v = args.get(key);
        boolean absent = v == null || v.isNull() || (v.isTextual() && v.asText().isBlank());
        if (typed == null) return absent;
        return !absent && v.isTextual() && (ignoreCase ? v.asText().strip().equalsIgnoreCase(typed)
                : v.asText().strip().equals(typed));
    }

    private static boolean onlyArgs(JsonNode args, Set<String> allowed) {
        for (var it = args.fieldNames(); it.hasNext(); ) {
            String name = it.next();
            if (!allowed.contains(name) && !args.get(name).isNull()) return false;
        }
        return true;
    }

    /** The words of a typed done list, lowercased; null when it is not a plain list. */
    private static Set<String> doneWords(String raw) {
        String s = raw.strip();
        if (NOTHING.matcher(s).matches()) return Set.of();
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        List<String> words = new ArrayList<>();
        for (String w : s.split("\\s*,\\s*|\\s+and\\s+|\\s+")) {
            String u = unwrap(w);
            if (u == null || u.isEmpty()) continue;
            if (!u.matches("[A-Za-z][A-Za-z0-9_-]*")) return null;
            words.add(u.toLowerCase(Locale.ROOT));
        }
        Set<String> set = new HashSet<>(words);
        return words.isEmpty() || set.size() != words.size() ? null : set;
    }

    /** A GitHub URL as its {@code owner/name}; anything else as typed. */
    private static String repo(String typed) {
        Matcher m = GITHUB_URL.matcher(typed);
        return m.matches() ? m.group(1) : typed;
    }

    /** A word without the backticks or quotes around it. */
    private static String unwrap(String w) {
        if (w == null) return null;
        String s = w.strip();
        while (s.length() >= 2 && "`'\"".indexOf(s.charAt(0)) >= 0 && s.charAt(s.length() - 1) == s.charAt(0)) {
            s = s.substring(1, s.length() - 1).strip();
        }
        return s;
    }

    private static String text(JsonNode args, String key) {
        JsonNode v = args.get(key);
        return v != null && v.isTextual() ? v.asText().strip() : "";
    }
}
