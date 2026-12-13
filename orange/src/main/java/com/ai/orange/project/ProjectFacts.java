package com.ai.orange.project;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What orange knows of a project, for a short run that decides on the user's behalf (the session
 * judge, the inbox's {@code decide} run): the project, its active goals, milestones, decisions and
 * notes, and the conventions in force. {@link ProjectFactsText} reads and words it.
 *
 * @param project     null when what is decided belongs to no project
 * @param items       the active space items that apply
 * @param conventions each convention key in force, with its value as JSON, in the order asked for
 */
public record ProjectFacts(Project project, List<SpaceItem> items, Map<String, String> conventions) {

    public ProjectFacts {
        items = items == null ? List.of() : List.copyOf(items);
        conventions = conventions == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(conventions));
    }
}
