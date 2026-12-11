package com.ai.orange.chat;

import com.ai.orange.json.Json;
import com.ai.orange.planner.PlanService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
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
 */
public final class CriticalActions {

    /** Whether a call is critical, and what it would do in a line for the Confirm card. */
    public record Verdict(boolean critical, String summary) {
        static final Verdict NONE = new Verdict(false, null);

        static Verdict of(String summary) {
            return new Verdict(true, summary);
        }
    }

    /** What the list needs to know of the space and the inbox. */
    public interface Lookups {
        /** The space item is a convention with key {@code evidence} (in any status). */
        boolean isEvidenceConvention(UUID spaceItemId);

        /** The space item is the {@code evidence} convention in force (status {@code active}). */
        boolean isActiveEvidence(UUID spaceItemId);

        /** The attention item is a {@code plan_approval} whose plan carries proposed evidence commands. */
        boolean planApprovalWithEvidence(UUID attentionId);
    }

    static final String EVIDENCE = "evidence";

    private CriticalActions() {}

    public static Verdict check(String tool, JsonNode args, Lookups lookups) {
        if (tool == null) return Verdict.NONE;
        return switch (tool) {
            case "orange_project_create" -> projectCreate(args);
            case "orange_project_update" -> projectUpdate(args);
            case "orange_accept" -> evidenceProposal(args, lookups);
            case "orange_drop", "orange_done" -> activeEvidence(tool, args, lookups);
            case "orange_set" -> set(args);
            case "orange_resolve" -> resolve(args, lookups);
            default -> Verdict.NONE;
        };
    }

    private static Verdict projectCreate(JsonNode args) {
        StringBuilder s = new StringBuilder("create project ").append(quote(text(args, "name")));
        String repo = text(args, "repo");
        boolean create = args != null && args.path("create").asBoolean(false) && args.path("create").isBoolean();
        if (create) s.append(", creating the GitHub repo ").append(repo.isEmpty() ? "named after it" : quote(repo));
        else if (!repo.isEmpty()) s.append(" on ").append(quote(repo));
        JsonNode evidence = args == null ? null : args.get(EVIDENCE);
        if (evidence != null && !evidence.isNull()) {
            s.append(", with evidence commands in force: ").append(evidence);
        }
        return Verdict.of(s.toString());
    }

    private static Verdict projectUpdate(JsonNode args) {
        String project = text(args, "project");
        if (project.isEmpty()) return Verdict.of("create project " + quote(text(args, "name")));
        if ("archived".equals(text(args, "status").toLowerCase(Locale.ROOT))) {
            return Verdict.of("archive project " + quote(project) + " (its sessions go quiet)");
        }
        return Verdict.NONE;
    }

    private static Verdict evidenceProposal(JsonNode args, Lookups lookups) {
        UUID id = uuid(args, "id");
        if (id == null || !lookups.isEvidenceConvention(id)) return Verdict.NONE;
        return Verdict.of("put the proposed evidence commands " + id + " in force: they run the project's code");
    }

    private static Verdict activeEvidence(String tool, JsonNode args, Lookups lookups) {
        UUID id = uuid(args, "id");
        if (id == null || !lookups.isActiveEvidence(id)) return Verdict.NONE;
        String verb = "orange_done".equals(tool) ? "mark done" : "drop";
        return Verdict.of(verb + " the evidence commands in force (" + id + "): work would no longer be checked "
                + "before it is integrated");
    }

    private static Verdict set(JsonNode args) {
        String key = text(args, "key").toLowerCase(Locale.ROOT);
        JsonNode value = args == null ? null : args.get("value");
        boolean critical = switch (key) {
            case EVIDENCE, "remote-push", "integration" -> true;
            case "review" -> value != null && "never".equals(value.asText("").strip().toLowerCase(Locale.ROOT));
            default -> false;
        };
        if (!critical) return Verdict.NONE;
        String session = text(args, "session");
        return Verdict.of("set " + key + " of project " + quote(text(args, "project"))
                + (session.isEmpty() ? "" : " for session " + quote(session))
                + " to " + (value == null ? "nothing" : value.toString()));
    }

    private static Verdict resolve(JsonNode args, Lookups lookups) {
        if (!PlanService.approves(text(args, "answer"))) return Verdict.NONE;
        UUID id = uuid(args, "id");
        if (id == null || !lookups.planApprovalWithEvidence(id)) return Verdict.NONE;
        return Verdict.of("approve the plan of item " + id + " and put the evidence commands it proposes in force");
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

    /** A value from the call as a JSON string, so quotes, line breaks and control characters show. */
    private static String quote(String s) {
        return Json.mapper().valueToTree(s).toString();
    }
}
