package com.ai.orange.chat;

import com.ai.orange.inbox.InboxDecisions;
import com.ai.orange.json.Json;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.WorkConventions;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * The critical list (steering-chats spec §7.4): the steering calls that, from a chat run, never act on
 * the run's call alone but wait for the user's Confirm tap. It is the guard that holds when the chat's
 * prompt does not: text a chat reads can come from agents and sessions. The same calls with the API
 * token act at once.
 *
 * <p>Arguments are read the way the steering handlers read them (a string argument stripped; anything
 * that is not a string counts as absent; ids parsed as UUIDs), so the call that is checked is the call
 * that would act. Later pieces add their own entries here.
 *
 * <p>A summary is plain text, shown literally on the Confirm card: every value from the call or from the
 * space is quoted as a JSON string, and every character that would not show as itself (control and format
 * characters such as bidi overrides and zero-width ones, line and paragraph separators) is written as its
 * escape, commands one per line. The card shows all of what a tap would do, never a part: a call whose
 * summary would need a value over {@link #MAX_VALUE} characters or a list over {@link #MAX_COMMANDS}
 * commands is refused from a chat ({@link Verdict#refusal()}), as plans refuse such evidence.
 *
 * <p>Putting evidence commands in force is on this list, with one exception that never passes through
 * it: the commands orange detected itself ({@code EvidenceDetector}'s fixed table), which orange puts in
 * force once they passed on the project's base in a container ({@code EvidenceTrials}, inbox spec
 * §5.2). A chat's {@code orange_accept} of the same proposal still waits for the tap: the chat run
 * cannot prove the trial.
 */
public final class CriticalActions {

    /**
     * Why the steering tab (Claude Code) may not approve a {@code deploy_approval} item: only a web chat's
     * Confirm card does.
     */
    public static final String DEPLOY_IN_WEB_APP = "approve it in the orange web app; it asks you to confirm";

    /**
     * Whether a call is critical, and what it would do in a line for the Confirm card. {@code typable}: the
     * user typing the same command in the chat stands for the tap ({@link TypedCommands}); such a call is
     * also written to the audit log ({@link SteeringAudit}).
     */
    public record Verdict(boolean critical, String summary, boolean typable, String refusal) {
        static final Verdict NONE = new Verdict(false, null, false, null);

        static Verdict of(String summary) {
            return new Verdict(true, summary, false, null);
        }

        static Verdict typable(String summary) {
            return new Verdict(true, summary, true, null);
        }

        /** Critical, and too long to show in full on a card: from a chat it is refused, with this reason. */
        static Verdict refused(String reason) {
            return new Verdict(true, null, false, reason);
        }
    }

    /** What the list needs to know of the space and the inbox. */
    public interface Lookups {
        /**
         * When the space item is a convention with key {@code evidence} (in any status): its value (the
         * commands; a missing node when it cannot be read). Empty for any other item.
         */
        Optional<JsonNode> evidenceConvention(UUID spaceItemId);

        /** When the space item is a convention in force (status {@code active}): its key and value. */
        Optional<Convention> activeConvention(UUID spaceItemId);

        /**
         * The value in force of a project's own convention {@code key} (no session's), the project found by name
         * or id as {@code orange_set} finds it; a missing node when it cannot be read. Empty when it has none.
         */
        default Optional<JsonNode> activeConvention(String project, String key) {
            return Optional.empty();
        }

        /**
         * When the space item is a proposed convention: its key, its value, and the value in force of that key in
         * its scope (null when none; a missing node when either cannot be read). Empty for any other item.
         */
        default Optional<Proposed> proposedConvention(UUID spaceItemId) {
            return Optional.empty();
        }

        /** The attention item is a {@code project_proposed} item that is still open. */
        boolean isProjectProposal(UUID attentionId);

        /**
         * When the attention item is a {@code plan_approval} whose plan carries proposed evidence commands:
         * those commands (an empty list when the plan cannot be read, which counts as carrying some).
         * Empty for any other item.
         */
        Optional<List<String>> planApprovalEvidence(UUID attentionId);

        /** A project by name or id, as {@code orange_project_update} finds it: its name and status. */
        default Optional<ProjectState> project(String ref) {
            return Optional.empty();
        }

        /** When the attention item is an open {@code project_proposed} item: its project's name and status. */
        default Optional<ProjectState> proposalProject(UUID attentionId) {
            return Optional.empty();
        }

        /** The project a track of {@code repo} would act on, if orange has one for it. */
        default Optional<ProjectState> trackedProject(String repo) {
            return Optional.empty();
        }

        /** When the attention item is an open {@code deploy_approval} item: its title (it names the head). */
        default Optional<String> deployApproval(UUID attentionId) {
            return Optional.empty();
        }
    }

    /** A project as a card names it. */
    public record ProjectState(String name, String status) {}

    /** A convention in force: its key and its value (a missing node when it cannot be read). */
    public record Convention(String key, JsonNode value) {}

    /** A proposed convention: its key, its value, and the value in force it would replace (null when none). */
    public record Proposed(String key, JsonNode value, JsonNode active) {}

    static final String EVIDENCE = "evidence";
    static final String EVIDENCE_DOCKER = "evidence-docker";
    static final String RISK_PATHS = "risk-paths";
    static final String WORKER_IMAGE = "worker-image";
    /**
     * The conventions that guard what reaches the user's repos: dropping one waits for a tap. Not
     * {@code evidence-docker}: dropping it takes Docker away from evidence again, which tightens.
     */
    static final java.util.Set<String> GUARDS =
            java.util.Set.of(EVIDENCE, "remote-push", "integration", "base-branch", "done", "review", RISK_PATHS);
    /** The most characters of one value a summary shows. */
    static final int MAX_VALUE = 300;
    /** The most commands of one list a summary shows. */
    static final int MAX_COMMANDS = 20;
    /** The answers that archive a proposed project ({@code AttentionService.resolve}). */
    private static final java.util.Set<String> ARCHIVING = java.util.Set.of("ignore", "no", "archive");
    /** The answers that activate a proposed project ({@code AttentionService.resolve}). */
    private static final java.util.Set<String> ACTIVATING = java.util.Set.of("confirm", "yes", "active");

    private CriticalActions() {}

    /**
     * Whether an answer orange's own {@code decide} run gave is critical, so orange files the item instead
     * of acting on it (inbox spec §12.4). A decide run reaches only a closed list (a plan's approve or
     * revision note, a stuck task's reopen note: {@link InboxDecisions#judge}), and its one critical case
     * is an approve that would put the plan's proposed evidence commands in force: only the user does that.
     *
     * @param evidenceInForce     the project has evidence commands in force
     * @param planCarriesEvidence the plan carries the planner's proposed commands (or cannot be read)
     */
    public static boolean forOrange(InboxDecisions.Subject subject, String answer, boolean evidenceInForce,
                                    boolean planCarriesEvidence) {
        return subject == InboxDecisions.Subject.PLAN && PlanService.approves(answer) && !evidenceInForce
                && planCarriesEvidence;
    }

    public static Verdict check(String tool, JsonNode args, Lookups lookups) {
        if (tool == null) return Verdict.NONE;
        try {
            return switch (tool) {
                case "orange_project_create" -> projectCreate(args);
                case "orange_project_update" -> projectUpdate(args, lookups);
                case "orange_accept" -> evidenceProposal(args, lookups);
                case "orange_drop", "orange_done" -> activeGuard(tool, args, lookups);
                case "orange_set" -> set(args, lookups);
                case "orange_resolve" -> resolve(args, lookups);
                case "orange_track" -> track(args, lookups);
                default -> Verdict.NONE;
            };
        } catch (TooLong e) {
            return Verdict.refused(tool + " from a chat needs a Confirm card, and this call's " + e.getMessage()
                    + " to show on one in full; make it shorter, or make it outside the chat with the API token");
        }
    }

    /** A value or a list a card cannot show in full. */
    private static final class TooLong extends RuntimeException {
        TooLong(String what) {
            super(what, null, false, false);
        }
    }

    private static Verdict projectCreate(JsonNode args) {
        StringBuilder s = new StringBuilder("create project ").append(quote(text(args, "name")));
        String repo = text(args, "repo");
        boolean create = args != null && args.path("create").asBoolean(false) && args.path("create").isBoolean();
        if (create) s.append(", creating the GitHub repo ").append(repo.isEmpty() ? "named after it" : quote(repo));
        else if (!repo.isEmpty()) s.append(" on ").append(quote(repo));
        JsonNode evidence = args == null ? null : args.get(EVIDENCE);
        if (evidence != null && !evidence.isNull()) {
            s.append(", with evidence commands in force:").append(commands(evidence));
        }
        return Verdict.of(s.toString());
    }

    /**
     * Tracking a repo: its project becomes active (orange works there and tries its tests). Typable: the user
     * typing {@code track owner/name} stands for the tap. The card says the project's status now.
     */
    private static Verdict track(JsonNode args, Lookups lookups) {
        String repo = text(args, "repo");
        Optional<ProjectState> p = repo.isEmpty() ? Optional.empty() : lookups.trackedProject(repo);
        String what;
        if (p.isEmpty()) {
            what = "orange creates an active project for it (once it can read the repo) and tries its tests";
        } else if ("active".equals(p.get().status())) {
            what = "its project " + quote(p.get().name()) + " is tracked already: nothing changes";
        } else {
            what = "its project " + quote(p.get().name()) + " (now " + quote(p.get().status())
                    + ") becomes active, and orange works there and tries its tests";
        }
        return Verdict.typable("track the repo " + quote(repo) + ": " + what);
    }

    private static Verdict projectUpdate(JsonNode args, Lookups lookups) {
        String project = text(args, "project");
        if (project.isEmpty()) return Verdict.of("create project " + quote(text(args, "name")));
        String status = text(args, "status").toLowerCase(Locale.ROOT);
        if ("archived".equals(status)) {
            return Verdict.of("archive project " + quote(project) + " (its sessions go quiet)");
        }
        if ("active".equals(status)) {
            Optional<ProjectState> p = lookups.project(project);
            if (p.isPresent() && !"active".equals(p.get().status())) {
                return Verdict.of("activate project " + quote(p.get().name()) + " (now " + quote(p.get().status())
                        + "): orange tracks it, works there and tries its tests"
                        + (text(args, "add_repo").isEmpty() ? "" : ", and attach the repo " + quote(text(args, "add_repo")))
                        + (text(args, "name").isEmpty() ? "" : ", renaming it to " + quote(text(args, "name"))));
            }
        }
        String repo = text(args, "add_repo");
        if (!repo.isEmpty()) {
            String node = text(args, "node");
            boolean other = !text(args, "name").isEmpty() || !text(args, "status").isEmpty()
                    || (args.get("summary") != null && args.get("summary").isTextual());
            return Verdict.typable("attach the repo " + quote(repo)
                    + (repo.startsWith("/") && !node.isEmpty() ? " on node " + quote(node) : "")
                    + " to project " + quote(project) + " (it moves there from any project that had it, with its sessions)"
                    + (other ? ", and change the project as the call says" : ""));
        }
        return Verdict.NONE;
    }

    private static Verdict evidenceProposal(JsonNode args, Lookups lookups) {
        UUID id = uuid(args, "id");
        if (id == null) return Verdict.NONE;
        Optional<JsonNode> value = lookups.evidenceConvention(id);
        if (value.isEmpty()) return proposal(id, lookups);
        return Verdict.of("put the proposed evidence commands (" + id + ") in force: they run the project's code."
                + commands(value.get()));
    }

    /**
     * Accepting a proposed {@code evidence-docker} or {@code risk-paths} is the same change as setting it: on
     * true, or a list that lacks an entry in force, it waits for a tap; so does a {@code worker-image} other than
     * {@code default} (a value no image can be is refused by the space itself, on an accept as on a set).
     */
    private static Verdict proposal(UUID id, Lookups lookups) {
        Optional<Proposed> p = lookups.proposedConvention(id);
        if (p.isEmpty() || p.get().key() == null) return Verdict.NONE;
        String key = p.get().key().strip().toLowerCase(Locale.ROOT);
        if (EVIDENCE_DOCKER.equals(key) && dockerOn(p.get().value())) {
            return Verdict.of("accept the proposal (" + id + ") to set evidence-docker to true: its evidence commands "
                    + "run with Docker, in a sysbox container");
        }
        if ("self-deploy".equals(key) && !isOff(p.get().value())) {
            return Verdict.of("accept the proposal (" + id + ") to set self-deploy to "
                    + (p.get().value() == null ? "nothing" : bounded(p.get().value()))
                    + ": orange may replace itself with its own new heads");
        }
        if (WORKER_IMAGE.equals(key) && !isDefaultImage(p.get().value())) {
            return Verdict.of("accept the proposal (" + id + ") to set worker-image to "
                    + (p.get().value() == null ? "nothing" : bounded(p.get().value()))
                    + ": every run of the project, and its evidence, starts from that image");
        }
        if (RISK_PATHS.equals(key) && p.get().active() != null) {
            List<String> removed = removed(p.get().active(), p.get().value());
            if (removed != null && removed.isEmpty()) return Verdict.NONE;
            return Verdict.of("accept the proposal (" + id + ") to set risk-paths to "
                    + (p.get().value() == null ? "nothing" : bounded(p.get().value()))
                    + ": it removes guard paths in force, " + removedWords(removed)
                    + "; diffs there are no longer reviewed for that");
        }
        return Verdict.NONE;
    }

    /** The entries of {@code active} that {@code next} lacks; null when {@code active} cannot be read. */
    private static List<String> removed(JsonNode active, JsonNode next) {
        if (active.isMissingNode()) return null;
        List<String> kept = WorkConventions.riskPathList(next);
        return WorkConventions.riskPathList(active).stream().filter(x -> !kept.contains(x)).toList();
    }

    private static String removedWords(List<String> removed) {
        return removed == null ? "(the value in force could not be read)" : bounded(Json.mapper().valueToTree(removed));
    }

    /**
     * Dropping (or marking done) a guard convention in force: its scope falls back to the default, which
     * for {@code remote-push} and {@code integration} pushes and merges again, so it is the same change as
     * setting it.
     */
    private static Verdict activeGuard(String tool, JsonNode args, Lookups lookups) {
        UUID id = uuid(args, "id");
        if (id == null) return Verdict.NONE;
        Optional<Convention> c = lookups.activeConvention(id);
        if (c.isEmpty()) return Verdict.NONE;
        String key = c.get().key() == null ? "" : c.get().key().strip().toLowerCase(Locale.ROOT);
        if (!GUARDS.contains(key)) return Verdict.NONE;
        String verb = "orange_done".equals(tool) ? "mark done" : "drop";
        if (EVIDENCE.equals(key)) {
            String shown;
            try {
                shown = " They are:" + commands(c.get().value());
            } catch (TooLong e) {
                // A drop puts nothing in force, so a list too long to show is named by its size instead.
                shown = c.get().value().isArray()
                        ? " There are " + c.get().value().size() + " of them, too long to show here."
                        : " Their value is too long to show here.";
            }
            return Verdict.of(verb + " the evidence commands in force (" + id + "): work would no longer be checked "
                    + "before it is integrated." + shown);
        }
        JsonNode value = c.get().value();
        return Verdict.of(verb + " the " + key + " setting in force (" + id + "), now "
                + (value == null || value.isMissingNode() ? "(it could not be read)" : bounded(value))
                + ": it falls back to the default");
    }

    private static Verdict set(JsonNode args, Lookups lookups) {
        String key = text(args, "key").toLowerCase(Locale.ROOT);
        JsonNode value = args == null ? null : args.get("value");
        if (RISK_PATHS.equals(key)) return riskPaths(args, value, lookups);
        boolean typable = "base-branch".equals(key) || "done".equals(key) || EVIDENCE_DOCKER.equals(key)
                || WORKER_IMAGE.equals(key);
        boolean critical = switch (key) {
            case EVIDENCE, "remote-push", "integration", "base-branch", "done" -> true;
            // Raising it lets orange replace itself: only the user does that; off tightens.
            case "self-deploy" -> !isOff(value);
            case "review" -> value != null && "never".equals(value.asText("").strip().toLowerCase(Locale.ROOT));
            // Docker for evidence loosens a sandbox (R5 spec §7.1): only the user turns it on; off tightens.
            case EVIDENCE_DOCKER -> dockerOn(value);
            // The base under every run of the project and under its evidence, like a fragment (R5 spec §6.5):
            // only the user names one; default (orange's own image) tightens.
            case WORKER_IMAGE -> !isDefaultImage(value);
            default -> false;
        };
        if (!critical) return Verdict.NONE;
        String session = text(args, "session");
        String to = EVIDENCE.equals(key) ? ":" + commands(value)
                : EVIDENCE_DOCKER.equals(key) ? " to true: its evidence commands run with Docker, in a sysbox container"
                : WORKER_IMAGE.equals(key) ? " to " + (value == null ? "nothing" : bounded(value))
                        + ": every run of the project, and its evidence, starts from that image"
                : " to " + (value == null ? "nothing" : bounded(value));
        String summary = "set " + key + " of project " + quote(text(args, "project"))
                + (session.isEmpty() ? "" : " for session " + quote(session)) + to;
        return typable ? Verdict.typable(summary) : Verdict.of(summary);
    }

    /** Whether a {@code self-deploy} value is {@code off}. */
    private static boolean isOff(JsonNode value) {
        return value != null && "off".equals(value.asText("").strip().toLowerCase(Locale.ROOT));
    }

    /** Whether a {@code worker-image} value is {@code default}, orange's own image, as the space stores it. */
    private static boolean isDefaultImage(JsonNode value) {
        return value != null && value.isTextual() && "default".equals(value.asText().strip());
    }

    /** Whether an {@code evidence-docker} value turns it on, read as {@code WorkConventions.evidenceDocker} reads it. */
    private static boolean dockerOn(JsonNode value) {
        if (value == null) return false;
        return value.isBoolean() ? value.asBoolean() : "true".equalsIgnoreCase(value.asText("").strip());
    }

    /**
     * {@code risk-paths} adds to the global guard paths (R5 spec §7.4): a value that keeps every entry in force
     * acts at once; one that lacks any of them loosens a guard and waits for a tap. A value in force that cannot
     * be read counts as having entries.
     */
    private static Verdict riskPaths(JsonNode args, JsonNode value, Lookups lookups) {
        String project = text(args, "project");
        Optional<JsonNode> active = project.isEmpty() ? Optional.empty()
                : lookups.activeConvention(project, RISK_PATHS);
        if (active.isEmpty()) return Verdict.NONE;
        List<String> removed = removed(active.get(), value);
        if (removed != null && removed.isEmpty()) return Verdict.NONE;
        String session = text(args, "session");
        return Verdict.of("set risk-paths of project " + quote(project)
                + (session.isEmpty() ? "" : " for session " + quote(session)) + " to "
                + (value == null ? "nothing" : bounded(value)) + ": it removes guard paths in force, "
                + removedWords(removed) + "; diffs there are no longer reviewed for that");
    }

    private static Verdict resolve(JsonNode args, Lookups lookups) {
        UUID id = uuid(args, "id");
        if (id == null) return Verdict.NONE;
        String answer = text(args, "answer").toLowerCase(Locale.ROOT);
        if (ARCHIVING.contains(answer) && lookups.isProjectProposal(id)) {
            return Verdict.of("ignore the proposed project of item " + id + ": it is archived and its sessions go quiet");
        }
        if (ACTIVATING.contains(answer)) {
            Optional<ProjectState> p = lookups.proposalProject(id);
            if (p.isPresent() && "proposed".equals(p.get().status())) {
                return Verdict.of("confirm the proposed project " + quote(p.get().name()) + " of item " + id
                        + " (now \"proposed\"): it becomes active, and orange tracks it, works there and tries its tests");
            }
        }
        if (!PlanService.approves(text(args, "answer"))) return Verdict.NONE;
        // orange replacing itself with a new head (R7 spec §5.2): always the Confirm card's tap, never typed
        // (Verdict.of is not typable), so the chat run cannot approve it on a line the user wrote.
        Optional<String> deploy = lookups.deployApproval(id);
        if (deploy.isPresent()) {
            return Verdict.of("approve the deploy of item " + id + ", " + quote(deploy.get())
                    + ": orange replaces itself with that head");
        }
        Optional<List<String>> proposed = lookups.planApprovalEvidence(id);
        if (proposed.isEmpty()) return Verdict.NONE;
        String what = proposed.get().isEmpty() ? " (its plan could not be read)"
                : ":" + commands(Json.mapper().valueToTree(proposed.get()));
        return Verdict.of("approve the plan of item " + id + " and put the evidence commands it proposes in force"
                + " when the project has none" + what);
    }

    /**
     * Commands as the card shows them, one per line, each quoted: a list of strings line by line, anything
     * else as its JSON on one line. At most {@link #MAX_COMMANDS}, each at most {@link #MAX_VALUE} characters.
     */
    static String commands(JsonNode value) {
        if (value == null || value.isMissingNode()) return "\n  (they could not be read)";
        if (value.isNull()) return "\n  (none)";
        if (!value.isArray()) return "\n  " + bounded(value);
        if (value.isEmpty()) return "\n  (none)";
        if (value.size() > MAX_COMMANDS) throw new TooLong("list has more than " + MAX_COMMANDS + " commands");
        StringBuilder s = new StringBuilder();
        for (JsonNode c : value) s.append("\n  ").append(c.isTextual() ? quote(c.asText()) : bounded(c));
        return s.toString();
    }

    /** A JSON value on one line, every character showing ({@link #visible}); too long refuses the call. */
    private static String bounded(JsonNode value) {
        return fits(visible(value.toString()));
    }

    private static String fits(String s) {
        if (s.length() > MAX_VALUE) throw new TooLong("value is over " + MAX_VALUE + " characters");
        return s;
    }

    /**
     * JSON as the card shows it: each character that would not show as itself (any control or format
     * character, including the C1 controls JSON leaves raw, bidi overrides and isolates, zero-width ones;
     * line and paragraph separators; a lone surrogate) is written as its {@code \\u} escape instead.
     */
    static String visible(String json) {
        StringBuilder out = new StringBuilder(json.length());
        json.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE;
            if (!hidden) out.appendCodePoint(cp);
            else if (cp <= 0xFFFF) out.append(String.format("\\u%04x", cp));
            else out.append(String.format("\\u{%x}", cp));
        });
        return out.toString();
    }

    /** A string argument as the handlers read it: stripped, and "" when absent or not a string. */
    private static String text(JsonNode args, String key) {
        JsonNode v = args == null ? null : args.get(key);
        return v != null && v.isTextual() ? v.asText().strip() : "";
    }

    private static UUID uuid(JsonNode args, String key) {
        try {
            return UUID.fromString(text(args, key));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A value as a JSON string, so quotes, line breaks and hidden characters show; too long refuses the call. */
    private static String quote(String s) {
        return fits(visible(Json.mapper().valueToTree(s).toString()));
    }
}
