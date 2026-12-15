package com.ai.orange.status;

import com.ai.orange.brief.BriefSnapshot.Milestone;
import com.ai.orange.deploy.DeployFacts;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything in flight, by project (remote-first spec §7.5): what {@code orange_status} shows and the
 * steering tab's start context is cut from. Read by {@link StatusService}, rendered by {@link StatusText}.
 *
 * @param at              when it was read, ISO with the user's offset
 * @param pause           the scheduler's pause; null when it runs
 * @param projects        the active projects, those that want the user first
 * @param openAttention   attention items not resolved yet, of any project or none
 * @param urgentAttention of those, the urgent and critical ones
 * @param runningRuns     runs running now, of every kind
 * @param unplaced        unfinished tasks of no project (the legacy base repo), stuck first, at most
 *                        {@link StatusService#MAX_TASKS}
 * @param unplacedByState all of them counted by status, before the lines are cut
 * @param decided         what orange decided itself in the last day (inbox spec §7)
 * @param hold            the deploy hold (R7 spec §5.5), apart from the pause; null when none holds
 * @param deploys         orange's own deploys (R7 spec §5.7); null when there is nothing to tell
 */
public record StatusReport(String at, Pause pause, List<ProjectStatus> projects, int openAttention,
                           int urgentAttention, int runningRuns, List<TaskLine> unplaced,
                           Map<String, Integer> unplacedByState, Decided decided, Hold hold,
                           DeployFacts deploys) {

    private static final ObjectMapper SNAKE = Json.mapper().copy()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    public StatusReport {
        if (decided == null) decided = new Decided(0, null);
        projects = projects == null ? List.of() : List.copyOf(projects);
        unplaced = unplaced == null ? List.of() : List.copyOf(unplaced);
        unplacedByState = unplacedByState == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(unplacedByState));
    }

    public StatusReport(String at, Pause pause, List<ProjectStatus> projects, int openAttention, int urgentAttention,
                        int runningRuns, List<TaskLine> unplaced, Map<String, Integer> unplacedByState,
                        Decided decided, Hold hold) {
        this(at, pause, projects, openAttention, urgentAttention, runningRuns, unplaced, unplacedByState, decided, hold,
                null);
    }

    /** A report whose tasks of no project are all in {@code unplaced}: counted from its lines. */
    public StatusReport(String at, Pause pause, List<ProjectStatus> projects, int openAttention, int urgentAttention,
                        int runningRuns, List<TaskLine> unplaced) {
        this(at, pause, projects, openAttention, urgentAttention, runningRuns, unplaced, countLines(unplaced), null);
    }

    public StatusReport(String at, Pause pause, List<ProjectStatus> projects, int openAttention, int urgentAttention,
                        int runningRuns, List<TaskLine> unplaced, Map<String, Integer> unplacedByState,
                        Decided decided) {
        this(at, pause, projects, openAttention, urgentAttention, runningRuns, unplaced, unplacedByState, decided, null);
    }

    public StatusReport(String at, Pause pause, List<ProjectStatus> projects, int openAttention, int urgentAttention,
                        int runningRuns, List<TaskLine> unplaced, Map<String, Integer> unplacedByState) {
        this(at, pause, projects, openAttention, urgentAttention, runningRuns, unplaced, unplacedByState, null);
    }

    /** @param count how many items orange resolved itself since {@code since}; @param since a time in words */
    public record Decided(int count, String since) {}

    private static Map<String, Integer> countLines(List<TaskLine> lines) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (lines != null) lines.forEach(t -> counts.merge(t.status(), 1, Integer::sum));
        return counts;
    }

    /** @param until null: until someone resumes */
    public record Pause(String reason, String until, String since) {}

    /**
     * @param deployId       the deploy that holds new work
     * @param since          when it set the hold
     * @param rollbackFailed its rollback failed: the hold stays until the user runs orange_resume
     */
    public record Hold(String deployId, String since, boolean rollbackFailed) {

        public Hold(String deployId, String since) {
            this(deployId, since, false);
        }
    }

    /**
     * @param plans        its plans in flight: {@code planning} and {@code asking}, oldest first
     * @param tasksByState its unfinished tasks counted by status, stuck first
     * @param tasks        its unfinished tasks, stuck first, at most {@link StatusService#MAX_TASKS}
     * @param integratedToday tasks integrated since the start of the user's day
     * @param milestones   from {@link com.ai.orange.brief.MilestoneTracks}
     * @param openAttention its attention items not resolved yet
     */
    public record ProjectStatus(String id, String name, List<PlanLine> plans, Map<String, Integer> tasksByState,
                                List<TaskLine> tasks, int integratedToday, List<Milestone> milestones,
                                int openAttention, ImageLine image) {

        public ProjectStatus {
            plans = plans == null ? List.of() : List.copyOf(plans);
            tasksByState = tasksByState == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(tasksByState));
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            milestones = milestones == null ? List.of() : List.copyOf(milestones);
        }

        /** A project whose image is not told. */
        public ProjectStatus(String id, String name, List<PlanLine> plans, Map<String, Integer> tasksByState,
                             List<TaskLine> tasks, int integratedToday, List<Milestone> milestones, int openAttention) {
            this(id, name, plans, tasksByState, tasks, integratedToday, milestones, openAttention, null);
        }
    }

    /**
     * The worker image a project's runs start from (R5 spec §6.1), its plain variant.
     *
     * @param state          {@link #READY}, {@link #BUILDING}, {@link #FAILED} or {@link #DEFAULT}
     * @param tag            the ready image's tag; null otherwise
     * @param source         what it was picked from (convention, devcontainer, build_files); null unless ready
     * @param baseRef        the image it was built on; null unless ready
     * @param evidenceDocker the project's {@code evidence-docker} is on
     * @param leftOut        what detection left out, each in a few words
     */
    public record ImageLine(String state, String tag, String source, String baseRef, boolean evidenceDocker,
                            List<String> leftOut) {
        public static final String READY = "ready";
        public static final String BUILDING = "building";
        public static final String FAILED = "failed";
        public static final String DEFAULT = "default";

        public ImageLine {
            leftOut = leftOut == null ? List.of() : List.copyOf(leftOut);
        }
    }

    /** @param reason why it asks; null while planning */
    public record PlanLine(String id, String status, String request, String reason, String since) {}

    /**
     * @param id8       the task's short id (its last 8 hex digits), which {@code orange_task} takes back
     * @param milestone the text of the milestone it serves, when it serves a current one
     */
    public record TaskLine(String id8, String title, String status, String milestone) {}

    /** As JSON with snake_case names, like the other steering results. */
    public com.fasterxml.jackson.databind.JsonNode toJson() {
        return SNAKE.valueToTree(this);
    }
}
