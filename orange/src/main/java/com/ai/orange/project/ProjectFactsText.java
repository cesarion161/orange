package com.ai.orange.project;

import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.ai.orange.text.Ages;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The project block of a prompt that decides on the user's behalf: shared by the session judge and
 * the inbox's {@code decide} run, so both read a project the same way. Everything here is what
 * orange knows, never what an agent wrote; prompts put it before their fenced agent text.
 */
@Component
public class ProjectFactsText {

    /** At most this many space items of one kind are shown, the newest. */
    public static final int MAX_SPACE_ITEMS = 40;
    private static final int MAX_ITEM = 500;

    private final SpaceService space;
    private final Conventions conventions;

    public ProjectFactsText(SpaceService space, Conventions conventions) {
        this.space = space;
        this.conventions = conventions;
    }

    /**
     * Reads the facts of {@code project}.
     *
     * @param project   null for something of no project: no items, only global conventions
     * @param sessionId a session whose own overrides and items count as well; null for none
     * @param keys      the convention keys to show, in this order
     */
    public ProjectFacts load(Project project, UUID sessionId, List<String> keys) {
        UUID projectId = project == null ? null : project.id();
        List<SpaceItem> items = project == null ? List.of() : space.current(projectId).stream()
                .filter(i -> SpaceItem.ACTIVE.equals(i.status()))
                .filter(i -> i.sessionId() == null || i.sessionId().equals(sessionId))
                .toList();
        Map<String, String> inForce = new LinkedHashMap<>();
        Map<String, OffsetDateTime> setAt = new LinkedHashMap<>();
        for (String key : keys) {
            conventions.resolve(key, projectId, sessionId).ifPresent(v -> inForce.put(key, v.toString()));
            if (inForce.containsKey(key)) conventions.setAt(key, projectId, sessionId).ifPresent(t -> setAt.put(key, t));
        }
        return new ProjectFacts(project, items, inForce, setAt);
    }

    /**
     * {@code ## Project} (its line, goals, milestones, decisions, notes) and {@code ## Conventions in
     * force}.
     *
     * @param whenNoProject the line written when the facts belong to no project
     */
    public static void append(StringBuilder b, ProjectFacts facts, String whenNoProject) {
        append(b, facts, whenNoProject, null);
    }

    /** As above, each fact with when it was set ("set 2 d ago") when {@code now} is given. */
    public static void append(StringBuilder b, ProjectFacts facts, String whenNoProject, OffsetDateTime now) {
        b.append("\n## Project\n\n");
        Project project = facts.project();
        if (project == null) {
            b.append(whenNoProject).append('\n');
        } else {
            b.append(project.name()).append(" (").append(project.status()).append(")");
            if (project.summary() != null) b.append(": ").append(project.summary());
            b.append('\n');
            section(b, "Goals", facts.items(), SpaceItem.GOAL, now);
            section(b, "Milestones", facts.items(), SpaceItem.MILESTONE, now);
            section(b, "Decisions", facts.items(), SpaceItem.DECISION, now);
            section(b, "Notes", facts.items(), SpaceItem.NOTE, now);
        }
        b.append("\n## Conventions in force\n\n");
        facts.conventions().forEach((key, value) -> {
            b.append("- ").append(key).append(": ").append(value);
            OffsetDateTime at = facts.conventionsSetAt().get(key);
            if (now != null && at != null) b.append(" (set ").append(Ages.of(at, now)).append(')');
            b.append('\n');
        });
    }

    private static void section(StringBuilder b, String title, List<SpaceItem> items, String kind,
                                OffsetDateTime now) {
        List<SpaceItem> of = items.stream().filter(i -> kind.equals(i.kind())).toList();
        if (of.isEmpty()) return;
        b.append("\n### ").append(title).append("\n\n");
        // The newest matter most when there are too many to show.
        of.stream().skip(Math.max(0, of.size() - MAX_SPACE_ITEMS)).forEach(i -> {
            b.append("- ").append(cut(text(i), MAX_ITEM));
            if (i.dueAt() != null) b.append(" (due ").append(i.dueAt().toLocalDate()).append(')');
            if (!SpaceItem.USER.equals(i.authorKind())) b.append(" [by ").append(i.authorKind()).append(']');
            if (now != null && i.createdAt() != null) b.append(" (set ").append(Ages.of(i.createdAt(), now)).append(')');
            b.append('\n');
        });
    }

    private static String text(SpaceItem i) {
        if (i.body() == null) return "";
        try {
            JsonNode node = Json.mapper().readTree(i.body().data());
            return node.path("text").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static String cut(String s, int max) {
        String one = s.strip();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }
}
