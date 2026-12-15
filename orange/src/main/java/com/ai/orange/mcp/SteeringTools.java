package com.ai.orange.mcp;

import com.ai.orange.api.SpaceViews;
import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.brief.BriefLinks;
import com.ai.orange.brief.BriefService;
import com.ai.orange.brief.BriefText;
import com.ai.orange.brief.MilestoneTracks;
import com.ai.orange.chat.ChatAction;
import com.ai.orange.chat.ChatActions;
import com.ai.orange.chat.ChatMessage;
import com.ai.orange.chat.ChatRepository;
import com.ai.orange.chat.CriticalActions;
import com.ai.orange.chat.SteeringAudit;
import com.ai.orange.chat.TypedCommands;
import com.ai.orange.deploy.Deploy;
import com.ai.orange.deploy.DeployService;
import com.ai.orange.evidence.Evidence;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.json.Json;
import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.Conventions;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectCreation;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunEventRepository;
import com.ai.orange.run.RunEventRow;
import com.ai.orange.run.RunGate;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.TaskCancellation;
import com.ai.orange.session.Session;
import com.ai.orange.session.SessionRepository;
import com.ai.orange.status.StatusReport;
import com.ai.orange.status.StatusService;
import com.ai.orange.status.StatusText;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskEvent;
import com.ai.orange.task.TaskEventRepository;
import com.ai.orange.task.TaskRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The steering MCP tools ({@code /mcp/steering}; project-space spec §10): how the user, from any
 * Claude Code session, reads and writes the project space and the attention inbox, and reads
 * the focus brief; and, from the steering tab (remote-first spec §7.5), creates projects, hands
 * work to the planner, follows tasks and pauses or resumes the scheduler. Everything
 * written here is the user's own word: author {@code user}, or {@code user:chat:<id>} when a chat
 * run calls with its own token ({@link SteeringCaller}). From a chat, the calls on the critical list
 * ({@link CriticalActions}) do not act: they wait as a pending action until the user confirms it
 * ({@link ChatActions}). Handlers never throw: a bad call comes back as an error result that says
 * what to correct.
 */
public class SteeringTools {

    private static final Logger log = LoggerFactory.getLogger(SteeringTools.class);

    /**
     * Every tool {@link #specifications()} registers, and so every tool a chat run may call;
     * {@code chat_title} answers only a chat's own run.
     */
    public static final List<String> NAMES = List.of("orange_projects", "orange_project", "orange_project_update",
            "orange_add", "orange_set", "orange_accept", "orange_drop", "orange_done", "orange_attention",
            "orange_resolve", "orange_sessions", "orange_focus", "orange_plan", "orange_status", "orange_task",
            "orange_tail", "orange_cancel", "orange_pause", "orange_resume", "orange_deploys", "orange_deploy_now",
            "orange_project_create", "orange_track", "chat_title");

    /** How many deploys {@code orange_deploys} lists by default, and at most. */
    static final int DEPLOYS_DEFAULT = 5;
    static final int DEPLOYS_MAX = 20;

    /** The longest title {@code chat_title} sets. */
    public static final int TITLE_MAX = 60;
    /** Control and format characters (bidi marks, zero-width ones): never in a title. */
    private static final java.util.regex.Pattern UNSEEN = java.util.regex.Pattern.compile("[\\p{Cc}\\p{Cf}]");

    private static final String PROJECT_ARG = "\"project\":{\"type\":\"string\",\"description\":\"Project name or id.\"}";

    private final ProjectService projectService;
    private final ProjectRepository projects;
    private final SpaceService space;
    private final Conventions conventions;
    private final AttentionService attention;
    private final SessionRepository sessions;
    private final BriefService briefs;
    private final BriefLinks links;
    private final Tasks tasks;
    private final McpJsonMapper jsonMapper;
    private final ChatActions chatActions;
    private final ChatRepository chats;
    private final SteeringAudit audit;
    private final CriticalActions.Lookups lookups;
    private final Map<String, Handler> handlers = new LinkedHashMap<>();
    private final List<SyncToolSpecification> specifications;

    /** A tool's handler: who calls, and the call. */
    @FunctionalInterface
    private interface Handler {
        CallToolResult apply(SteeringCaller caller, CallToolRequest req);
    }

    /** What a confirmed call did: whether it acted, and the text it answered with. */
    public record Outcome(boolean ok, String text) {}

    /** What the task tools read and act on (remote-first spec §7.5). */
    public record Tasks(PlanService planService, PlanRepository plans, StatusService status, TaskRepository tasks,
                        TaskEventRepository taskEvents, RunRepository runs, RunEventRepository runEvents,
                        EvidenceRepository evidence, AttentionRepository attentionItems, TaskCancellation cancellation,
                        SchedulerPause pause, DeployHold hold, ProjectCreation creation, MilestoneTracks milestones,
                        SpaceRepository spaceItems, DeployService deploys) {}

    public SteeringTools(ProjectService projectService, ProjectRepository projects, SpaceService space,
                         Conventions conventions, AttentionService attention, SessionRepository sessions,
                         BriefService briefs, BriefLinks links, Tasks tasks, McpJsonMapper jsonMapper,
                         ChatActions chatActions, ChatRepository chats, SteeringAudit audit) {
        this.projectService = projectService;
        this.projects = projects;
        this.space = space;
        this.conventions = conventions;
        this.attention = attention;
        this.sessions = sessions;
        this.briefs = briefs;
        this.links = links;
        this.tasks = tasks;
        this.jsonMapper = jsonMapper;
        this.chatActions = chatActions;
        this.chats = chats;
        this.audit = audit;
        this.lookups = new SpaceLookups();
        this.specifications = build();
    }

    public List<SyncToolSpecification> specifications() {
        return specifications;
    }

    private List<SyncToolSpecification> build() {
        return List.of(
                spec("orange_projects", "List every project orange knows, with its status and how many sessions "
                        + "and open attention items it has. A proposed project is a repo the user worked in that "
                        + "orange does not track (orange_track tracks it).", "{\"type\":\"object\",\"properties\":{}}", this::projects),
                spec("orange_project", "Show one project's space: its repos, goals, milestones, conventions, "
                        + "decisions, notes, open questions and proposals, its recent sessions, and the worker image "
                        + "its runs start from.",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + "},\"required\":[\"project\"]}",
                        this::project),
                spec("orange_project_update", "Create a project (give only name) or change one: rename it, set its "
                        + "status (active, paused, archived; archived mutes its sessions), set its summary, or attach "
                        + "a repo: its GitHub owner/name (orange works on it and keeps a mirror of it), or the absolute "
                        + "path of a checkout (the repo and its sessions move to it).",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + ","
                                + "\"name\":{\"type\":\"string\"},\"status\":{\"type\":\"string\",\"enum\":[\"active\",\"paused\",\"archived\"]},"
                                + "\"summary\":{\"type\":\"string\"},"
                                + "\"add_repo\":{\"type\":\"string\",\"description\":\"GitHub owner/name, or the absolute path of the repo's main checkout.\"},"
                                + "\"node\":{\"type\":\"string\",\"description\":\"The machine the repo is on; default local.\"}}}",
                        this::projectUpdate),
                spec("orange_add", "Add a goal, milestone, decision, note or question to a project's space. "
                        + "To change an existing item, pass its id as supersedes: items are never edited in place.",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + ","
                                + "\"kind\":{\"type\":\"string\",\"enum\":[\"goal\",\"milestone\",\"decision\",\"note\",\"question\"]},"
                                + "\"text\":{\"type\":\"string\"},"
                                + "\"due\":{\"type\":\"string\",\"description\":\"Milestones only, optional: a date (2026-12-01) or ISO date-time.\"},"
                                + "\"supersedes\":{\"type\":\"string\",\"description\":\"Id of the item this replaces.\"}},"
                                + "\"required\":[\"project\",\"kind\",\"text\"]}", this::add),
                spec("orange_set", "Set a convention for a project (or for one session of it, as an override). "
                        + "Keys include done, integration, evidence, base-branch, remote-push, review (never, risky, always), "
                        + "plan-approval (auto, always, never: whether a plan asks before it dispatches), "
                        + "self-deploy (auto, ask, off: whether orange deploys its own new head), "
                        + "auto-answer, always-ask, auto-answer-confidence, cadence, "
                        + "worker-image (an image reference, or default: the image the project's runs start from), "
                        + "evidence-docker (true: its evidence commands run with Docker, under sysbox), "
                        + "risk-paths (globs whose diffs get a review, added to orange's own); value is any JSON.",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + ","
                                + "\"key\":{\"type\":\"string\"},\"value\":{},"
                                + "\"session\":{\"type\":\"string\",\"description\":\"orange's session id, for a per-session override.\"}},"
                                + "\"required\":[\"project\",\"key\",\"value\"]}", this::set),
                spec("orange_accept", "Accept a proposal in a project's space: it becomes active.",
                        idSchema("The proposal's id."), req -> ok(SpaceViews.of(space.accept(uuid(req, "id"))))),
                spec("orange_drop", "Drop a space item (a proposal you decline, or an active item that no longer holds).",
                        idSchema("The item's id."), req -> ok(SpaceViews.of(space.drop(uuid(req, "id"))))),
                spec("orange_done", "Mark an active goal, milestone or question as done.",
                        idSchema("The item's id."), req -> ok(SpaceViews.of(space.done(uuid(req, "id"))))),
                spec("orange_attention", "List what wants the user, most urgent first: open items by default.",
                        "{\"type\":\"object\",\"properties\":{\"status\":{\"type\":\"string\",\"enum\":[\"open\",\"acked\",\"resolved\",\"all\"]}}}",
                        this::attention),
                spec("orange_resolve", "Resolve an attention item with the user's answer. For an old proposed-project "
                        + "item the answer must be confirm or ignore. For a plan that asks first: approve (dispatch it), "
                        + "drop, or a note that orange plans it again with. For a stuck task: the answer reopens the "
                        + "task with the answer as its note.",
                        "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"},\"answer\":{\"type\":\"string\"}},"
                                + "\"required\":[\"id\"]}", this::resolve),
                spec("orange_sessions", "List the user's sessions orange follows, most recently active first: what "
                        + "each is doing, whether it is working, stopped or waiting, and since when.",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + ","
                                + "\"all\":{\"type\":\"boolean\",\"description\":\"Include ended sessions.\"}}}",
                        this::sessions),
                spec("orange_focus", "The focus brief: where each active project stands, what is waiting on the "
                        + "user and what to focus on next. Returns the latest brief; fresh: true writes a new one, "
                        + "which can take a minute.",
                        "{\"type\":\"object\",\"properties\":{\"fresh\":{\"type\":\"boolean\","
                                + "\"description\":\"Write a new brief now instead of returning the latest one.\"}}}",
                        this::focus),
                spec("orange_plan", "Hand work to orange when the user asks to build, add, fix or change something in "
                        + "one of their projects (\"build X in Y\"). orange plans it in the background on the "
                        + "project's repo, then dispatches the tasks on its own or asks the user first with one "
                        + "attention item. Returns at once with the plan's id; orange_status shows where it is.",
                        "{\"type\":\"object\",\"properties\":{" + PROJECT_ARG + ","
                                + "\"request\":{\"type\":\"string\",\"description\":\"What to build, in the user's "
                                + "words, complete: the planner sees nothing else of this conversation.\"},"
                                + "\"milestone\":{\"type\":\"string\",\"description\":\"Optional: the milestone the "
                                + "work serves, by its id or its text.\"}},"
                                + "\"required\":[\"project\",\"request\"]}", this::plan),
                spec("orange_status", "Everything in flight, by project: plans being made or waiting for approval, "
                        + "unfinished tasks (stuck first, with the short ids orange_task takes), what was integrated "
                        + "today, milestones on track or behind, what waits for the user, and whether the scheduler "
                        + "is paused. Use it for \"what's the status\", \"what's running\" or \"are we on track\"; "
                        + "for what to focus on, orange_focus.",
                        "{\"type\":\"object\",\"properties\":{}}", this::status),
                spec("orange_task", "One task in detail, when the user asks about a task or why one is stuck: its "
                        + "status, project, milestone and plan, its runs (kind, status, why it failed, cost), its "
                        + "last events, its evidence and what of it waits for the user.",
                        taskIdSchema(""), this::task),
                spec("orange_tail", "What a task's agent is doing right now: the latest events of its running run (or "
                        + "of its last run) as short lines: its messages, tool calls and their results. Use it to "
                        + "follow a task live; call it again for newer events.",
                        taskIdSchema(",\"limit\":{\"type\":\"integer\",\"description\":\"How many events, "
                                + "default 20, at most 100.\"}"), this::tail),
                spec("orange_cancel", "Cancel a task the user no longer wants: its queued runs are dropped, a running "
                        + "agent is stopped and its open questions are resolved. A cancelled task is not resumed.",
                        taskIdSchema(""), this::cancel),
                spec("orange_pause", "Pause orange's scheduler when the user says stop, hold or pause: no new run "
                        + "starts until orange_resume, and runs that are running finish. Plans are refused meanwhile.",
                        "{\"type\":\"object\",\"properties\":{\"reason\":{\"type\":\"string\","
                                + "\"description\":\"Why, in a few words; shown in the status.\"}}}", this::pause),
                spec("orange_resume", "Resume orange's scheduler after a pause, whoever paused it: the user, or orange "
                        + "itself (a plan limit, a rejected token, Docker missing).",
                        "{\"type\":\"object\",\"properties\":{}}", this::resume),
                spec("orange_deploys", "orange's own deploys, newest first: each new head of orange's own project "
                        + "that went (or tried to go) live, with its state (asking, building, healthy, rolled_back, ...) "
                        + "and note. Use it for \"did it deploy\", \"what runs\" or \"why did the deploy fail\".",
                        "{\"type\":\"object\",\"properties\":{\"limit\":{\"type\":\"integer\",\"description\":"
                                + "\"How many deploys, default " + DEPLOYS_DEFAULT + ", at most " + DEPLOYS_MAX + ".\"}}}",
                        this::deploys),
                spec("orange_deploy_now", "Deploy orange's own base head now instead of at the next poll, when the "
                        + "user asks for it. The same rule decides as for every head: it deploys, or it asks the user "
                        + "first with one attention item that only the Confirm card of a chat in the orange web app "
                        + "approves. It never approves anything itself; self-deploy must be on for orange's own project.",
                        "{\"type\":\"object\",\"properties\":{}}", this::deployNow),
                spec("orange_project_create", "Start a new project when the user asks for one (\"start a project X "
                        + "on owner/repo\", \"new project X with a new repo\"). With repo owner/name orange checks it "
                        + "can read the repo and clones it; with create: true it first creates a private GitHub repo "
                        + "with a first commit (repo may then be only a name, or left out for one named after the "
                        + "project). The project is active at once. evidence lists the commands that prove work is "
                        + "done (the tests); without them orange can implement there but not integrate. To change an "
                        + "existing project use orange_project_update.",
                        "{\"type\":\"object\",\"properties\":{"
                                + "\"name\":{\"type\":\"string\",\"description\":\"The project's name.\"},"
                                + "\"repo\":{\"type\":\"string\",\"description\":\"GitHub owner/name; with create "
                                + "also a bare name.\"},"
                                + "\"create\":{\"type\":\"boolean\",\"description\":\"Create the repo on GitHub "
                                + "(private) first.\"},"
                                + "\"evidence\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},"
                                + "\"description\":\"Shell commands that must pass before work is integrated, "
                                + "such as ./gradlew test.\"},"
                                + "\"summary\":{\"type\":\"string\",\"description\":\"One line on what the "
                                + "project is.\"}},"
                                + "\"required\":[\"name\"]}", this::projectCreate),
                spec("orange_track", "Track a repo when the user asks (\"track this repo\", \"track owner/name\", "
                        + "/orange:track): orange works only on repos the user tracks, and never tracks one by "
                        + "itself. The repo's project becomes active (orange creates one, named after the repo, "
                        + "when it has none); then orange looks for the project's tests and tries them. Tracking an "
                        + "active project changes nothing. To stop, archive the project with orange_project_update.",
                        "{\"type\":\"object\",\"properties\":{\"repo\":{\"type\":\"string\",\"description\":"
                                + "\"GitHub owner/name, the repo's GitHub URL (such as git remote get-url origin "
                                + "prints), or the absolute path of a checkout orange knows.\"}},"
                                + "\"required\":[\"repo\"]}", this::track),
                spec("chat_title", "Give this chat a short title (a few words, at most " + TITLE_MAX + " characters) "
                        + "for what it is about. Once per chat; only a chat's reply can call it.",
                        "{\"type\":\"object\",\"properties\":{\"title\":{\"type\":\"string\"}},"
                                + "\"required\":[\"title\"]}", this::chatTitle));
    }

    private CallToolResult projects(CallToolRequest req) {
        List<AttentionItem> open = attention.list(AttentionItem.OPEN, 200);
        List<Session> live = sessions.findRecent(false, null, 200);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Project p : projects.findAll()) {
            Map<String, Object> row = SpaceViews.of(p);
            row.put("sessions", live.stream().filter(s -> p.id().equals(s.projectId())).count());
            row.put("open_attention", open.stream().filter(a -> p.id().equals(a.projectId())).count());
            rows.add(row);
        }
        return ok(rows);
    }

    private CallToolResult project(CallToolRequest req) {
        return ok(projectView(projectOf(req)));
    }

    /** A project as {@code orange_project} shows it. */
    private Map<String, Object> projectView(Project p) {
        Map<String, Object> out = SpaceViews.of(p);
        out.put("github_repos", projectService.githubRepos(p.id()).stream().map(SpaceViews::of).toList());
        out.put("repos", projects.repos(p.id()).stream().map(SpaceViews::of).toList());
        Map<String, List<Map<String, Object>>> byKind = new LinkedHashMap<>();
        List<Map<String, Object>> proposals = new ArrayList<>();
        for (SpaceItem item : space.current(p.id())) {
            if (SpaceItem.PROPOSED.equals(item.status())) proposals.add(SpaceViews.of(item));
            else byKind.computeIfAbsent(item.kind() + "s", k -> new ArrayList<>()).add(SpaceViews.of(item));
        }
        out.putAll(byKind);
        out.put("proposals", proposals);
        out.put("global_conventions", Json.mapper().convertValue(conventions.globals(), Map.class));
        out.put("image", tasks.status().imageLine(p.id()));
        out.put("sessions", sessions.findRecent(false, p.id(), 20).stream().map(SpaceViews::of).toList());
        return out;
    }

    private CallToolResult projectUpdate(SteeringCaller caller, CallToolRequest req) {
        String ref = string(req, "project");
        String name = string(req, "name");
        Project p;
        if (ref.isEmpty()) {
            if (name.isEmpty()) return error("give project (to change one) or name (to create one)");
            p = projectService.create(name, string(req, "summary"));
        } else {
            p = projectService.update(projectOf(req).id(), name.isEmpty() ? null : name,
                    string(req, "status").isEmpty() ? null : string(req, "status"),
                    arg(req, "summary") instanceof String s ? s : null, caller.by());
        }
        String repo = string(req, "add_repo");
        if (!repo.isEmpty() && caller.isChat()) {
            String summary = summary("orange_project_update", req);
            if (repo.startsWith("/")) {
                audit.addCheckout(caller, "orange_project_update", args(req), summary, p.id(), string(req, "node"), repo);
            } else {
                audit.addGithubRepo(caller, "orange_project_update", args(req), summary, p.id(), repo);
            }
        } else if (!repo.isEmpty()) {
            if (repo.startsWith("/")) projectService.addRepo(p.id(), string(req, "node"), repo);
            else projectService.addGithubRepo(p.id(), RepoKey.of(repo));
        }
        Map<String, Object> out = SpaceViews.of(p);
        out.put("github_repos", projectService.githubRepos(p.id()).stream().map(SpaceViews::of).toList());
        out.put("repos", projects.repos(p.id()).stream().map(SpaceViews::of).toList());
        return ok(out);
    }

    private CallToolResult add(SteeringCaller caller, CallToolRequest req) {
        Project p = projectOf(req);
        String supersedes = string(req, "supersedes");
        return ok(SpaceViews.of(space.add(p.id(), string(req, "kind"), string(req, "text"), author(caller),
                due(string(req, "due")), null, supersedes.isEmpty() ? null : uuid(req, "supersedes"))));
    }

    private CallToolResult set(SteeringCaller caller, CallToolRequest req) {
        Project p = projectOf(req);
        Object raw = arg(req, "value");
        if (raw == null) return error("value is required");
        JsonNode value = Json.mapper().valueToTree(raw);
        UUID session = string(req, "session").isEmpty() ? null : uuid(req, "session");
        if (session != null && sessions.findById(session).filter(s -> p.id().equals(s.projectId())).isEmpty()) {
            return error("no such session in project " + p.name());
        }
        if (caller.isChat() && audited(req)) {
            return ok(SpaceViews.of(audit.setConvention(caller, "orange_set", args(req), summary("orange_set", req),
                    p.id(), session, string(req, "key"), value, author(caller))));
        }
        Map<String, Object> out = SpaceViews.of(space.setConvention(p.id(), session, string(req, "key"), value,
                author(caller)));
        if (session == null && WorkConventions.SELF_DEPLOY.equals(string(req, "key"))) selfDeployOff(p, out);
        return ok(out);
    }

    /**
     * After {@code orange_set self-deploy}: when it is off now, the project's deploys not yet in the supervisor's
     * hands are dropped at once, and the answer says so, and that one already deploying goes on (root owns it).
     */
    private void selfDeployOff(Project p, Map<String, Object> out) {
        DeployService.Stopped stopped = tasks.deploys().stopOffNow(p.id());
        if (stopped != null && stopped.words() != null) out.put("deploys", stopped.words());
    }

    private CallToolResult attention(CallToolRequest req) {
        String status = string(req, "status");
        if (status.isEmpty()) status = AttentionItem.OPEN;
        if (!List.of("open", "acked", "resolved", "all").contains(status)) {
            return error("status must be open, acked, resolved or all");
        }
        return ok(attention.list("all".equals(status) ? null : status, 100).stream().map(SpaceViews::of).toList());
    }

    private CallToolResult resolve(SteeringCaller caller, CallToolRequest req) {
        String answer = string(req, "answer");
        // A deploy is approved only by the Confirm card of a web chat (a confirmed action carries its id): never
        // from the steering tab, nor typed in a chat (CriticalActions sends that to the card). Drop is fine anywhere.
        if (caller.actionId() == null && PlanService.approves(answer)
                && lookups.deployApproval(uuid(req, "id")).isPresent()) {
            return error(CriticalActions.DEPLOY_IN_WEB_APP);
        }
        return attention.resolve(uuid(req, "id"), answer.isEmpty() ? null : answer, caller.by())
                .map(item -> ok(SpaceViews.of(item)))
                .orElseGet(() -> error("no such attention item"));
    }

    private CallToolResult sessions(CallToolRequest req) {
        UUID projectId = string(req, "project").isEmpty() ? null : projectOf(req).id();
        boolean all = Boolean.TRUE.equals(arg(req, "all"));
        return ok(sessions.findRecent(all, projectId, 100).stream().map(SpaceViews::of).toList());
    }

    /** The latest brief, or with {@code fresh} a new one; reading never starts a run. */
    private CallToolResult focus(CallToolRequest req) {
        BriefService.Focus f = briefs.focus(Boolean.TRUE.equals(arg(req, "fresh")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", f.state());
        if (f.hint() != null) out.put("hint", f.hint());
        if (f.brief() != null) {
            out.put("brief", SpaceViews.of(f.brief(), BriefText.text(f.brief()), links.page(f.brief())));
        }
        return ok(out);
    }

    // ───────────────────────────── the task tools ─────────────────────────────

    private CallToolResult plan(CallToolRequest req) {
        String project = string(req, "project");
        if (project.isEmpty()) return error("project is required");
        String milestone = string(req, "milestone");
        Plan plan = tasks.planService().start(project, string(req, "request"), milestone.isEmpty() ? null : milestone);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plan_id", plan.id().toString());
        out.put("status", Plan.PLANNING);
        out.put("hint", "orange plans this in the background; it dispatches on its own or asks you first. "
                + "orange_status shows where it is.");
        return ok(out);
    }

    private CallToolResult status(CallToolRequest req) {
        StatusReport report = tasks.status().report();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("text", StatusText.text(report));
        out.put("report", report.toJson());
        return ok(out);
    }

    private CallToolResult task(CallToolRequest req) {
        Task t = taskOf(req);
        Map<String, Object> view = taskView(t);
        if (t.description() != null) view.put("description", t.description());
        view.put("failures", t.failures());
        view.put("branch", t.branch());
        view.put("head_sha", t.headSha());
        if (t.projectId() != null) {
            projectService.find(t.projectId().toString()).ifPresent(p -> view.put("project", p.name()));
            view.put("project_id", t.projectId().toString());
            projectService.githubRepos(t.projectId()).stream().filter(r -> r.id().equals(t.repoId())).findFirst()
                    .map(Repo::key).ifPresent(k -> view.put("repo", k.toString()));
        }
        if (t.milestoneId() != null) {
            tasks.milestones().current(t.milestoneId()).flatMap(tasks.spaceItems()::findById).ifPresent(m -> {
                view.put("milestone", milestoneText(m));
                view.put("milestone_id", m.id().toString());
            });
        }
        if (t.planId() != null) {
            tasks.plans().findById(t.planId()).ifPresent(p -> {
                Map<String, Object> plan = new LinkedHashMap<>();
                plan.put("id", p.id().toString());
                plan.put("status", p.status());
                plan.put("request", p.request());
                view.put("plan", plan);
            });
        }
        view.put("created_at", text(t.createdAt()));
        view.put("updated_at", text(t.updatedAt()));

        List<Map<String, Object>> runs = new ArrayList<>();
        for (Run r : tasks.runs().findByTask(t.id())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id().toString());
            m.put("kind", r.kind().dbValue());
            m.put("status", r.status().dbValue());
            m.put("reason", reason(r));
            m.put("cost_usd", r.costUsd());
            m.put("model", r.model());
            m.put("attempt", r.attempt());
            m.put("queued_at", text(r.queuedAt()));
            m.put("finished_at", text(r.finishedAt()));
            runs.add(m);
        }
        List<Map<String, Object>> events = new ArrayList<>();
        List<TaskEvent> latest = new ArrayList<>(tasks.taskEvents().findLatestByTask(t.id(), 15));
        Collections.reverse(latest);
        for (TaskEvent e : latest) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", e.eventType());
            m.put("actor", e.actor());
            m.put("at", text(e.createdAt()));
            m.put("payload", e.payload() == null ? null : parse(e.payload().data()));
            events.add(m);
        }
        List<Map<String, Object>> checks = new ArrayList<>();
        for (Evidence e : tasks.evidence().findByTask(t.id())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("check", e.command() != null ? e.command() : e.kind());
            m.put("kind", e.kind());
            m.put("passed", e.passed());
            m.put("exit_code", e.exitCode());
            m.put("head_sha", e.headSha());
            m.put("at", text(e.createdAt()));
            checks.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task", view);
        out.put("runs", runs);
        out.put("events", events);
        out.put("evidence", checks);
        out.put("attention", tasks.attentionItems().findUnresolvedByTask(t.id()).stream().map(SpaceViews::of).toList());
        return ok(out);
    }

    private CallToolResult tail(CallToolRequest req) {
        Task t = taskOf(req);
        int limit = arg(req, "limit") instanceof Number n ? Math.clamp(n.intValue(), 1, 100) : 20;
        List<Run> all = tasks.runs().findByTask(t.id());
        Run run = all.stream().filter(r -> r.status() == RunStatus.RUNNING).reduce((a, b) -> b)
                .orElse(all.isEmpty() ? null : all.getLast());
        if (run == null) return error("task " + t.shortId() + " has no run yet (it is " + t.status().dbValue() + ")");
        List<RunEventRow> latest = new ArrayList<>(tasks.runEvents().findLatestByRun(run.id(), limit));
        Collections.reverse(latest);
        List<Map<String, Object>> events = new ArrayList<>();
        for (RunEventRow e : latest) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", e.seq());
            m.put("type", e.type());
            m.put("text", EventLines.text(e.type(), e.payload() == null ? null : e.payload().data()));
            m.put("at", text(e.createdAt()));
            events.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", run.id().toString());
        r.put("kind", run.kind().dbValue());
        r.put("status", run.status().dbValue());
        r.put("started_at", text(run.startedAt()));
        if (run.finishedAt() != null) r.put("finished_at", text(run.finishedAt()));
        if (reason(run) != null) r.put("reason", reason(run));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task", taskView(t));
        out.put("run", r);
        out.put("events", events);
        return ok(out);
    }

    private CallToolResult cancel(SteeringCaller caller, CallToolRequest req) {
        Task t = taskOf(req);
        Task before = tasks.cancellation().cancel(t.id(), caller.by()).orElse(t);
        Task now = tasks.tasks().findById(t.id()).orElse(before);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task", taskView(now));
        out.put("was", before.status().dbValue());
        if (before.status().isTerminal()) out.put("hint", "it was already " + before.status().dbValue() + "; nothing changed");
        return ok(out);
    }

    private CallToolResult pause(SteeringCaller caller, CallToolRequest req) {
        String reason = string(req, "reason");
        tasks.pause().pause(reason.isEmpty() ? caller.by() : caller.by() + ": " + reason, null);
        return ok(schedulerView());
    }

    private CallToolResult resume(CallToolRequest req) {
        tasks.pause().resume();
        Optional<UUID> lifted = tasks.hold().liftFailed();
        DeployService.Resumed resumed = tasks.deploys().resume();
        Map<String, Object> out = schedulerView();
        lifted.ifPresent(id -> out.put("deploy_hold_lifted", RunGate.liftedWords(id)));
        if (resumed.words() != null) out.put("deploys", resumed.words());
        return ok(out);
    }

    /** {@code orange_deploys}: the latest deploys, newest first. */
    private CallToolResult deploys(CallToolRequest req) {
        int limit = arg(req, "limit") instanceof Number n ? Math.clamp(n.intValue(), 1, DEPLOYS_MAX) : DEPLOYS_DEFAULT;
        Map<UUID, String> names = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Deploy d : tasks.deploys().latest(limit)) out.add(deployView(d, names));
        return ok(out);
    }

    /**
     * {@code orange_deploy_now}: a deploy of the self-deploy project's base head through the rule
     * ({@link DeployService#deployNow}); it never approves one.
     */
    private CallToolResult deployNow(CallToolRequest req) {
        DeployService.Now now = tasks.deploys().deployNow();
        if (now.deploy() == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "deployed");
            out.put("project", now.project());
            out.put("head", now.head());
            out.put("hint", now.project() + "'s " + now.branch() + " at " + now.head().substring(0, 8)
                    + " is deployed already: nothing newer to deploy.");
            return ok(out);
        }
        Deploy d = now.deploy();
        Map<String, Object> out = deployView(d, new HashMap<>());
        out.put("hint", switch (d.status()) {
            case Deploy.ASKING -> "It asks first: the deploy_approval item waits for the user's own approval "
                    + "(orange_attention lists it). Approve it in the orange web app: its chat asks the user to confirm; "
                    + "the steering tab can only drop it.";
            case Deploy.REQUESTED -> "It waits for a decision; orange_deploys shows where it is.";
            default -> Deploy.FAILED.contains(d.status()) || Deploy.DROPPED.equals(d.status())
                    || Deploy.SUPERSEDED.equals(d.status())
                    ? "It did not go on: " + d.status() + (d.note() == null ? "" : " (" + d.note() + ")") + "."
                    : "orange deploys it now; orange_deploys and orange_status show where it is.";
        });
        return ok(out);
    }

    private Map<String, Object> deployView(Deploy d, Map<UUID, String> names) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.id().toString());
        m.put("project", d.projectId() == null ? null : names.computeIfAbsent(d.projectId(),
                id -> projects.findById(id).map(Project::name).orElse(null)));
        m.put("head", d.headSha());
        m.put("from", d.fromSha());
        m.put("status", d.status());
        m.put("reason", d.reason());
        m.put("note", d.note());
        m.put("approved_by", d.approvedBy());
        if (d.attentionId() != null) m.put("attention_id", d.attentionId().toString());
        m.put("has_migration", d.hasMigration());
        m.put("created_at", text(d.createdAt()));
        m.put("updated_at", text(d.updatedAt()));
        m.put("deployed_at", text(d.deployedAt()));
        return m;
    }

    private CallToolResult projectCreate(SteeringCaller caller, CallToolRequest req) {
        Object evidence = arg(req, "evidence");
        JsonNode commands = evidence == null ? null : Json.mapper().valueToTree(evidence);
        Project p = tasks.creation().create(string(req, "name"), string(req, "summary"), string(req, "repo"),
                Boolean.TRUE.equals(arg(req, "create")), commands, author(caller));
        Map<String, Object> out = projectView(p);
        List<String> hints = new ArrayList<>();
        if (projectService.githubRepos(p.id()).isEmpty()) {
            hints.add("It has no repo: attach one with orange_project_update add_repo owner/name before planning.");
        }
        if (commands == null) {
            hints.add("No evidence commands are in force: orange can implement here but not integrate. Set them with "
                    + "orange_set key=evidence, or approve a plan that proposes them.");
        }
        if (!hints.isEmpty()) out.put("hint", String.join(" ", hints));
        return ok(out);
    }

    /**
     * Tracks a repo ({@link ProjectCreation#track}); from a chat, through the audit log, so it can be undone.
     * Says what changed and what orange does next.
     */
    private CallToolResult track(SteeringCaller caller, CallToolRequest req) {
        String repo = string(req, "repo");
        ProjectCreation.Tracked t = caller.isChat()
                ? audit.track(caller, "orange_track", args(req), summary("orange_track", req), repo)
                : tasks.creation().track(repo, caller.by());
        Project p = t.project();
        Map<String, Object> out = SpaceViews.of(p);
        out.put("outcome", t.outcome());
        List<com.ai.orange.repo.Repo> githubRepos = projectService.githubRepos(p.id());
        out.put("github_repos", githubRepos.stream().map(SpaceViews::of).toList());
        List<String> next = new ArrayList<>();
        next.add(switch (t.outcome()) {
            case ProjectCreation.Tracked.CREATED -> "orange now tracks " + p.name() + ", a new active project.";
            case ProjectCreation.Tracked.ACTIVATED -> "orange now tracks " + p.name() + " (it was " + t.previousStatus()
                    + ").";
            default -> "orange already tracks " + p.name() + "; nothing changed.";
        });
        if (githubRepos.isEmpty()) {
            next.add("It has no GitHub repo, so orange cannot work on it yet: attach one with orange_project_update "
                    + "add_repo owner/name.");
        } else if (tasks.planService().evidenceInForce(p.id())) {
            next.add("Its evidence commands are in force: hand it work with orange_plan.");
        } else {
            next.add("No evidence commands are in force yet: orange looks for the project's tests and tries them on "
                    + "its base branch (with containers on), and puts them in force when they pass. Until then it can "
                    + "implement there but not integrate. Hand it work with orange_plan.");
        }
        out.put("next", String.join(" ", next));
        return ok(out);
    }

    /**
     * A chat's title: from a chat's own run only, once per chat, at most {@link #TITLE_MAX} characters
     * of plain text (no control, bidi or zero-width character, as {@code BriefContent} refuses them).
     */
    private CallToolResult chatTitle(SteeringCaller caller, CallToolRequest req) {
        if (!caller.isChat()) return error("chat_title is only for a chat's reply");
        String title = string(req, "title").replaceAll("\\s+", " ");
        if (title.isEmpty()) return error("title is required");
        if (UNSEEN.matcher(title).find()) {
            return error("title must be plain text, with no control or invisible character");
        }
        if (title.length() > TITLE_MAX) return error("title must be at most " + TITLE_MAX + " characters");
        if (!chats.setTitleOnce(caller.chatId(), title)) return error("this chat has its title already: it is set once");
        return ok(Map.of("title", title));
    }

    /** A task by its id, its short id (the last 8 characters) or a longer prefix. */
    private Task taskOf(CallToolRequest req) {
        String ref = string(req, "id");
        if (ref.isEmpty()) throw new IllegalArgumentException("id is required: the task's short id from orange_status");
        TaskRepository.RefMatch match = tasks.tasks().findByRef(ref, 1);
        if (match.count() == 0) throw new IllegalArgumentException("no task " + ref);
        if (match.count() > 1) {
            throw new IllegalArgumentException("ambiguous id: " + match.count() + " tasks start or end with " + ref
                    + "; give more characters");
        }
        return match.tasks().getFirst();
    }

    private static Map<String, Object> taskView(Task t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id().toString());
        m.put("short_id", t.shortId());
        m.put("title", t.title());
        m.put("status", t.status().dbValue());
        return m;
    }

    /** Why a run ended: its failure reason, else the status its agent reported. */
    private static String reason(Run r) {
        if (r.error() != null) return r.error();
        if (r.outcome() == null) return null;
        JsonNode outcome = parse(r.outcome().data());
        return outcome != null && outcome.hasNonNull("status") ? outcome.path("status").asText() : null;
    }

    private static String milestoneText(SpaceItem m) {
        JsonNode body = m.body() == null ? null : parse(m.body().data());
        return body == null ? "" : body.path("text").asText("");
    }

    private Map<String, Object> schedulerView() {
        Map<String, Object> out = new HashMap<>();
        out.put("paused", tasks.pause().current().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reason", p.reason());
            m.put("until", text(p.until()));
            m.put("since", text(p.since()));
            return m;
        }).orElse(null));
        return out;
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static JsonNode parse(String json) {
        if (json == null) return null;
        try {
            return Json.mapper().readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    // ───────────────────────────── plumbing ─────────────────────────────

    private SyncToolSpecification spec(String name, String description, String schema,
                                       Function<CallToolRequest, CallToolResult> handler) {
        return spec(name, description, schema, (caller, req) -> handler.apply(req));
    }

    private SyncToolSpecification spec(String name, String description, String schema, Handler handler) {
        handlers.put(name, handler);
        Tool tool = Tool.builder(name, jsonMapper, schema).description(description).build();
        return SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            SteeringCaller caller = SteeringCaller.of(ctx);
            try {
                if (caller.isChat()) {
                    JsonNode args = Json.mapper().valueToTree(req.arguments());
                    CriticalActions.Verdict verdict = CriticalActions.check(name, args, lookups);
                    // Critical, and more than a card can show in full: no card, so nothing to tap.
                    if (verdict.refusal() != null) return error(verdict.refusal());
                    // The user typed this very command in the turn the run answers: it acts (and is audited).
                    boolean typed = verdict.typable() && TypedCommands.typed(name, args, turn(caller), knownRepos(args));
                    if (verdict.critical() && !typed) return waitForConfirmation(caller, name, req, verdict.summary());
                }
            } catch (RuntimeException e) {
                // The list could not be checked: nothing acts.
                log.warn("steering tool {}: the critical list could not be checked", name, e);
                return error(name + " failed: " + e.getClass().getSimpleName());
            }
            return invoke(name, handler, caller, req);
        }).build();
    }

    /** A critical call from a chat: stored as a pending action, and nothing else happens. */
    private CallToolResult waitForConfirmation(SteeringCaller caller, String name, CallToolRequest req,
                                               String summary) {
        ChatAction action = chatActions.propose(caller, name, Json.mapper().valueToTree(req.arguments()), summary);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "needs_confirmation");
        out.put("summary", summary);
        out.put("action_id", action.id().toString());
        return ok(out);
    }

    private static CallToolResult invoke(String name, Handler handler, SteeringCaller caller, CallToolRequest req) {
        try {
            return handler.apply(caller, req);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("steering tool {} failed", name, e);
            return error(name + " failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Runs a stored call the user confirmed ({@link ChatActions#confirm}), past the critical list, as
     * {@code caller}. Only Java reaches this: no tool and no argument does.
     */
    public Outcome runConfirmed(String tool, JsonNode args, SteeringCaller caller) {
        Handler handler = handlers.get(tool);
        if (handler == null) return new Outcome(false, "no such tool: " + tool);
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = args == null || args.isNull() ? Map.of()
                : Json.mapper().convertValue(args, Map.class);
        CallToolResult result = invoke(tool, handler, caller, new CallToolRequest(tool, arguments));
        StringBuilder text = new StringBuilder();
        result.content().forEach(c -> {
            if (c instanceof TextContent t) text.append(t.text());
        });
        return new Outcome(!Boolean.TRUE.equals(result.isError()), text.toString());
    }

    /**
     * An {@code orange_set} the audit log records: base-branch, done, evidence-docker and worker-image, the keys the
     * user may type.
     */
    private static boolean audited(CallToolRequest req) {
        String key = string(req, "key").toLowerCase(java.util.Locale.ROOT);
        return "base-branch".equals(key) || "done".equals(key) || WorkConventions.EVIDENCE_DOCKER.equals(key)
                || WorkConventions.WORKER_IMAGE.equals(key);
    }

    private static JsonNode args(CallToolRequest req) {
        return Json.mapper().valueToTree(req.arguments() == null ? Map.of() : req.arguments());
    }

    /** The line the critical list words a call in: the audit log's summary of it. */
    private String summary(String tool, CallToolRequest req) {
        CriticalActions.Verdict verdict = CriticalActions.check(tool, args(req), lookups);
        return verdict.summary() != null ? verdict.summary() : tool;
    }

    /**
     * The user's own messages that a chat run answers, read from the chat at call time (the user's stored
     * messages after the last finished reply, also those stored after the run started), and the chat's
     * project: what {@link TypedCommands} reads. Nothing the model wrote or read is in it.
     */
    private TypedCommands.Turn turn(SteeringCaller caller) {
        if (caller.runId() == null || caller.actionId() != null) return TypedCommands.Turn.NONE;
        // Read now, not from what the run started with: a message the user stored after it started counts.
        // It is the user's own stored messages after the last finished reply, never anything a model wrote.
        List<ChatMessage> all = chats.messages(caller.chatId());
        int from = 0;
        for (int i = 0; i < all.size(); i++) {
            ChatMessage m = all.get(i);
            if (ChatMessage.ASSISTANT.equals(m.author()) && !ChatMessage.STREAMING.equals(m.status())) from = i + 1;
        }
        List<String> texts = all.subList(from, all.size()).stream()
                .filter(m -> ChatMessage.USER.equals(m.author())).map(ChatMessage::body).toList();
        if (texts.isEmpty()) return TypedCommands.Turn.NONE;
        UUID projectId = chats.find(caller.chatId()).map(c -> c.projectId()).orElse(null);
        String projectName = projectId == null ? null : projects.findById(projectId).map(Project::name).orElse(null);
        return new TypedCommands.Turn(texts, projectId, projectName);
    }

    /** The repo a call names, lowercased, when orange already has it: what lets a bare owner/name be typed. */
    private Set<String> knownRepos(JsonNode args) {
        JsonNode repo = args.get("add_repo");
        if (repo == null || !repo.isTextual() || !projectService.knowsRepo(repo.asText().strip())) return Set.of();
        return Set.of(repo.asText().strip().toLowerCase(java.util.Locale.ROOT));
    }

    /** The author a caller's space items are recorded as: the user, or the user through a chat. */
    private static SpaceService.Author author(SteeringCaller caller) {
        return caller.isChat() ? new SpaceService.Author(SpaceItem.USER, "chat:" + caller.chatId())
                : SpaceService.Author.USER;
    }

    /** What the critical list reads: the space's evidence conventions and the plans that ask. */
    private final class SpaceLookups implements CriticalActions.Lookups {
        @Override
        public Optional<JsonNode> evidenceConvention(UUID id) {
            return space.find(id).filter(i -> SpaceItem.CONVENTION.equals(i.kind())
                    && WorkConventions.EVIDENCE.equals(i.key())).map(SteeringTools::conventionValue);
        }

        @Override
        public Optional<CriticalActions.Convention> activeConvention(UUID id) {
            return space.find(id).filter(i -> SpaceItem.CONVENTION.equals(i.kind())
                            && SpaceItem.ACTIVE.equals(i.status()))
                    .map(i -> new CriticalActions.Convention(i.key(), conventionValue(i)));
        }

        @Override
        public Optional<CriticalActions.Proposed> proposedConvention(UUID id) {
            return space.find(id).filter(i -> SpaceItem.CONVENTION.equals(i.kind())
                            && SpaceItem.PROPOSED.equals(i.status()) && i.key() != null)
                    .map(i -> new CriticalActions.Proposed(i.key(), conventionValue(i),
                            tasks.spaceItems().activeConvention(i.projectId(), i.sessionId(), i.key())
                                    .map(SteeringTools::conventionValue).orElse(null)));
        }

        @Override
        public Optional<JsonNode> activeConvention(String project, String key) {
            return projectService.find(project)
                    .flatMap(p -> tasks.spaceItems().activeConvention(p.id(), null, key))
                    .map(SteeringTools::conventionValue);
        }

        @Override
        public boolean isProjectProposal(UUID attentionId) {
            return attention.find(attentionId).filter(i -> AttentionItem.PROJECT_PROPOSED.equals(i.kind())
                    && !AttentionItem.RESOLVED.equals(i.status())).isPresent();
        }

        @Override
        public Optional<List<String>> planApprovalEvidence(UUID attentionId) {
            return tasks.planService().approvalEvidence(attentionId);
        }

        @Override
        public Optional<CriticalActions.ProjectState> project(String ref) {
            return projectService.find(ref).map(SteeringTools::state);
        }

        @Override
        public Optional<CriticalActions.ProjectState> proposalProject(UUID attentionId) {
            return attention.find(attentionId).filter(i -> AttentionItem.PROJECT_PROPOSED.equals(i.kind())
                            && !AttentionItem.RESOLVED.equals(i.status()) && i.projectId() != null)
                    .flatMap(i -> projects.findById(i.projectId())).map(SteeringTools::state);
        }

        @Override
        public Optional<CriticalActions.ProjectState> trackedProject(String repo) {
            return tasks.creation().projectOf(repo).map(SteeringTools::state);
        }

        @Override
        public Optional<String> deployApproval(UUID attentionId) {
            return attention.find(attentionId).filter(i -> AttentionItem.DEPLOY_APPROVAL.equals(i.kind())
                    && !AttentionItem.RESOLVED.equals(i.status())).map(AttentionItem::title);
        }
    }

    private static CriticalActions.ProjectState state(Project p) {
        return new CriticalActions.ProjectState(p.name(), p.status());
    }

    /** A convention's value, or a missing node when its body cannot be read (the card says so). */
    private static JsonNode conventionValue(SpaceItem item) {
        try {
            return item.body() == null ? MissingNode.getInstance()
                    : Json.mapper().readTree(item.body().data()).path("value");
        } catch (JsonProcessingException e) {
            return MissingNode.getInstance();
        }
    }

    private static String taskIdSchema(String more) {
        return "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"description\":\"The task's "
                + "short id as orange_status shows it (its last 8 characters), a longer prefix, or its full id.\"}"
                + more + "},\"required\":[\"id\"]}";
    }

    private static String idSchema(String description) {
        return "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"description\":\"" + description
                + "\"}},\"required\":[\"id\"]}";
    }

    private Project projectOf(CallToolRequest req) {
        String ref = string(req, "project");
        if (ref.isEmpty()) throw new IllegalArgumentException("project is required");
        return projectService.find(ref).orElseThrow(() -> new IllegalArgumentException("no such project: " + ref));
    }

    private static Object arg(CallToolRequest req, String key) {
        return req.arguments() == null ? null : req.arguments().get(key);
    }

    private static String string(CallToolRequest req, String key) {
        return arg(req, key) instanceof String s ? s.strip() : "";
    }

    private static UUID uuid(CallToolRequest req, String key) {
        String raw = string(req, key);
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(key + " must be a full id (a UUID)" + (raw.isEmpty() ? "" : ": " + raw));
        }
    }

    /** A date (end of that day, the coordinator's zone) or an ISO date-time with an offset. */
    static OffsetDateTime due(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return raw.length() <= 10
                    ? LocalDate.parse(raw).atTime(23, 59).atZone(ZoneId.systemDefault()).toOffsetDateTime()
                    : OffsetDateTime.parse(raw);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("due must be a date like 2026-12-01 or an ISO date-time with an offset");
        }
    }

    private static CallToolResult ok(Object value) {
        try {
            return CallToolResult.builder().addTextContent(Json.mapper().writeValueAsString(value)).isError(false).build();
        } catch (JsonProcessingException e) {
            return error("could not render the result");
        }
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder().addTextContent(message == null ? "invalid call" : message).isError(true).build();
    }
}
