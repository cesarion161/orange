package com.ai.orange.run;

import com.ai.orange.evidence.EvidenceAsk;
import com.ai.orange.evidence.EvidenceDetector;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.evidence.TaskEvidence;
import com.ai.orange.images.HeadImage;
import com.ai.orange.images.ProjectImages;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.json.Json;
import com.ai.orange.listener.PgNotificationEvent;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.routing.RiskPaths;
import com.ai.orange.routing.RoutingProperties;
import com.ai.orange.run.ReactorDecision.Action;
import com.ai.orange.run.ReactorDecision.LastRun;
import com.ai.orange.run.ReactorDecision.TaskSnapshot;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskAttention;
import com.ai.orange.task.TaskEventRepository;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskStatus;
import com.ai.orange.worktree.WorktreeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves each task along the evidence-gated lifecycle by queueing its next run. It reacts to
 * {@code task_changed} and {@code run_changed}, and sweeps every active task as a backstop.
 * Each reaction locks the task's row, so concurrent reactions decide one at a time and the
 * one-active-run index catches anything else. {@code image_changed} wakes the verifying tasks of its
 * project: a candidate image they wait for may be built (R5 spec §6.5).
 */
@Component
public class TaskReactor {

    private static final Logger log = LoggerFactory.getLogger(TaskReactor.class);
    static final String ACTOR = "orange";

    private final TaskRepository tasks;
    private final RunRepository runs;
    private final EvidenceRepository evidence;
    private final TaskEventRepository taskEvents;
    private final SchedulerPause pause;
    private final WorktreeService worktrees;
    private final RoutingProperties routing;
    private final WorkConventions conventions;
    private final RiskPaths riskPaths;
    private final RunsProperties props;
    private final TaskEvidence taskEvidence;
    private final EvidenceAsk evidenceAsk;
    private final ProjectRepository projects;
    private final IntegrationProperties integration;
    private final TaskAttention taskAttention;
    private final ProjectImages projectImages;
    private final TransactionTemplate tx;

    public TaskReactor(TaskRepository tasks, RunRepository runs, EvidenceRepository evidence,
                       TaskEventRepository taskEvents, SchedulerPause pause, WorktreeService worktrees,
                       RoutingProperties routing, WorkConventions conventions, RiskPaths riskPaths,
                       RunsProperties props, TaskEvidence taskEvidence, EvidenceAsk evidenceAsk,
                       ProjectRepository projects, IntegrationProperties integration,
                       TaskAttention taskAttention, ProjectImages projectImages,
                       PlatformTransactionManager txManager) {
        this.projectImages = projectImages;
        this.integration = integration;
        this.taskAttention = taskAttention;
        this.taskEvidence = taskEvidence;
        this.evidenceAsk = evidenceAsk;
        this.projects = projects;
        this.tasks = tasks;
        this.runs = runs;
        this.evidence = evidence;
        this.taskEvents = taskEvents;
        this.pause = pause;
        this.worktrees = worktrees;
        this.routing = routing;
        this.conventions = conventions;
        this.riskPaths = riskPaths;
        this.props = props;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Decides and does the task's next step, in one transaction holding the task's row lock. */
    public void react(UUID taskId) {
        // What has to wait for the commit (asking a person, which may push the task's branch) comes back
        // from the transaction and runs after it, never under the task's row lock.
        Runnable afterCommit = tx.execute(status -> tasks.lockForUpdate(taskId).map(task -> {
            Action action = ReactorDecision.decide(snapshot(task), needsHumanAfter());
            // Waiting for evidence is said once, by the attention item; the sweep would repeat it.
            if (!(action instanceof Action.None) && !(action instanceof Action.WaitForEvidence)) log.info("task {} ({}): {}", task.id(), task.status().dbValue(), action);
            return act(task, action);
        }).orElse(null));
        if (afterCommit != null) afterCommit.run();
    }

    /** Reacts to every task that may have a next step. */
    public void sweep() {
        for (UUID id : tasks.findActiveIds()) safeReact(id);
    }

    @Scheduled(fixedDelayString = "${orange.runs.reactor-sweep:30s}", initialDelayString = "${orange.runs.reactor-sweep:30s}")
    void scheduledSweep() {
        if (props.loopEnabled()) sweep();
    }

    @EventListener
    void onNotification(PgNotificationEvent event) {
        if (!props.loopEnabled()) return;
        if (event.payload() == null || event.payload().isBlank()) return;
        if ("image_changed".equals(event.channel())) {
            onImageChanged(event.payload().strip());
            return;
        }
        if (!"task_changed".equals(event.channel()) && !"run_changed".equals(event.channel())) return;
        UUID taskId;
        try {
            taskId = UUID.fromString(event.payload().strip());
        } catch (IllegalArgumentException e) {
            return;
        }
        // Off the listener thread: a reaction takes a lock and may wait for it.
        Thread.ofVirtual().name("react-" + taskId).start(() -> safeReact(taskId));
    }

    /** A project's image changed: its verifying tasks may have a candidate to verify on now. */
    private void onImageChanged(String payload) {
        UUID projectId;
        try {
            projectId = UUID.fromString(payload);
        } catch (IllegalArgumentException e) {
            return;
        }
        Thread.ofVirtual().name("react-images-" + projectId).start(() -> {
            try {
                for (Task t : tasks.findByProjectAndStatus(projectId, TaskStatus.VERIFYING)) safeReact(t.id());
            } catch (RuntimeException e) {
                log.warn("reacting to the images of project {} failed: {}", projectId, e.toString());
            }
        });
    }

    private void safeReact(UUID taskId) {
        try {
            react(taskId);
        } catch (RuntimeException e) {
            log.warn("reacting to task {} failed: {}", taskId, e.toString());
        }
    }

    TaskSnapshot snapshot(Task t) {
        boolean active = runs.findActiveByTask(t.id()).isPresent();
        boolean paused = pause.current().isPresent();
        // Implement and fix runs need the task's worktree: it exists, or there is a slot for it.
        boolean needsWorktree = t.status() == TaskStatus.READY || t.status() == TaskStatus.RUNNING;
        boolean workspace = !needsWorktree || Files.exists(worktrees.resolve(t.id())) || worktrees.hasCapacity();
        Optional<Run> lastFinished = runs.findLastFinished(t.id());
        LastRun last = lastFinished.map(r -> new LastRun(r.kind(), r.status(), r.outcome(), r.input())).orElse(null);
        boolean imageBackoff = lastFinished.map(r -> imageBackoff(r, OffsetDateTime.now())).orElse(false);
        String head = t.headSha();
        boolean verifyPassed = head != null && runs.hasSucceeded(t.id(), RunKind.VERIFY, head);
        boolean reviewPassed = head != null && evidence.hasPassingDiffReview(t.id(), head);
        // Only a head that passed its checks and has no review yet needs the answer; it may read git.
        boolean reviewRequired = t.status() == TaskStatus.VERIFYING && verifyPassed && !reviewPassed
                && reviewRequired(t, head);
        boolean evidenceMissing = t.status() == TaskStatus.VERIFYING && !verifyPassed && taskEvidence.missing(t);
        // Only a head about to be verified asks for its image; it reads the task's worktree.
        HeadImage image = t.status() == TaskStatus.VERIFYING && !verifyPassed && !evidenceMissing && !active
                && !paused && head != null && !head.isBlank()
                ? projectImages.forHead(t, head, projectImages.verifyVariant(t.projectId())) : HeadImage.SAME;
        return new TaskSnapshot(t.status(), t.failures(), active, paused, workspace, head, last, verifyPassed,
                reviewRequired, reviewPassed, evidenceMissing,
                t.status() == TaskStatus.VERIFIED && t.repoId() != null
                        && !(integration.remotePush() && conventions.remotePush(t.projectId(), null)),
                image, imageBackoff);
    }

    /** How long a task waits after a run of it ended {@code image_unavailable}. */
    static final Duration IMAGE_BACKOFF = Duration.ofMinutes(2);

    /**
     * Whether {@code last} ended {@code image_unavailable} less than {@link #IMAGE_BACKOFF} before {@code now}: the
     * image it needed is being built again, or could not even be looked up; neither is worth a run every sweep.
     */
    static boolean imageBackoff(Run last, OffsetDateTime now) {
        return "image_unavailable".equals(last.error()) && last.finishedAt() != null
                && last.finishedAt().plus(IMAGE_BACKOFF).isAfter(now);
    }

    /**
     * Whether {@code head} needs a diff review (remote-first spec §7.3): the {@code review} convention
     * of the task's project (the global one for a task of no project); the task's own {@code review}
     * and {@code risk} flags decide before its diff is read. A change to the worker image's inputs is
     * reviewed whatever the convention says (R5 spec §6.5).
     */
    private boolean reviewRequired(Task t, String head) {
        ReviewPolicy.Mode mode = conventions.review(t.projectId(), null);
        if (mode == ReviewPolicy.Mode.ALWAYS) return true;
        JsonNode meta = metadata(t);
        boolean taskAsks = meta.path("review").asBoolean(false) || meta.path("risk").asBoolean(false);
        if (mode == ReviewPolicy.Mode.RISKY && taskAsks) return true;
        Optional<List<String>> changed = riskPaths.changed(worktrees.resolve(t.id()), worktrees.base(t.id()).ref(), head);
        boolean risky = changed.map(c -> riskPaths.anyRisky(t.projectId(), c)).orElse(true);
        // A diff that cannot be read may change the image as well: it is reviewed, as it counts as risky.
        boolean imageInputs = changed.isEmpty() || !imageInputsTouched(t, head, changed).isEmpty();
        return ReviewPolicy.required(mode, taskAsks, risky, imageInputs);
    }

    /** The paths of the head's diff that are image inputs; none when the diff cannot be read. */
    private List<String> imageInputsTouched(Task t, String head, Optional<List<String>> changed) {
        if (changed.isEmpty() || changed.get().isEmpty()) return List.of();
        return ProjectImages.touched(projectImages.imageInputPaths(t, head), changed.get());
    }

    private static JsonNode metadata(Task t) {
        if (t.metadata() == null) return Json.mapper().createObjectNode();
        try {
            return Json.mapper().readTree(t.metadata().data());
        } catch (Exception e) {
            return Json.mapper().createObjectNode();
        }
    }

    /** Does {@code action}; returns what has to run once the transaction has committed, or null. */
    private Runnable act(Task task, Action action) {
        switch (action) {
            case Action.QueueImplement a -> {
                Optional<Run> run = queue(task, RunKind.IMPLEMENT, task.role(), feedbackInput(a.feedback()));
                if (run.isPresent() && task.status() == TaskStatus.READY) {
                    tasks.transitionStatus(task.id(), TaskStatus.READY, TaskStatus.RUNNING);
                }
            }
            case Action.QueueFix a -> queue(task, RunKind.CI_FIX, "ci_fixer", feedbackInput(a.feedback()));
            case Action.QueueVerify a -> queue(task, RunKind.VERIFY, ACTOR, headInput(a.headSha()));
            case Action.QueueImageBuild a -> {
                // A fetch and a queueing of their own: after the commit, never under the task's lock.
                String head = a.headSha();
                return () -> projectImages.buildCandidate(task, head, projectImages.verifyVariant(task.projectId()));
            }
            case Action.QueueDiffReview a -> queue(task, RunKind.DIFF_REVIEW, "reviewer", reviewInput(task, a.headSha()));
            case Action.QueueIntegrate a -> queue(task, RunKind.INTEGRATE, ACTOR, headInput(a.headSha()));
            case Action.MarkVerified a -> {
                if (tasks.transitionStatus(task.id(), TaskStatus.VERIFYING, TaskStatus.VERIFIED)) {
                    event(task, "verified", Json.mapper().createObjectNode().put("head_sha", task.headSha()));
                }
            }
            case Action.NeedsHuman a -> {
                if (tasks.transitionStatus(task.id(), task.status(), TaskStatus.NEEDS_HUMAN)) {
                    long eventId = event(task, "needs_human", Json.mapper().createObjectNode().put("reason", a.reason()));
                    String why = whyStuck(task, a.reason());
                    return () -> taskAttention.stuck(task, why, eventId);
                }
            }
            case Action.WaitForEvidence a -> evidenceAsk.ask(projects.findById(task.projectId()).orElse(null),
                    EvidenceDetector.detect(worktrees.resolve(task.id())));
            case Action.None a -> { }
        }
        return null;
    }

    /** The reactor's reason for giving up, in the user's words. */
    private static String whyStuck(Task task, String reason) {
        return switch (reason) {
            case "failures" -> "it failed " + task.failures() + " times; orange stopped retrying";
            case "worktree_moved" -> "its branch moved under orange: someone changed the task's worktree";
            default -> reason;
        };
    }

    private Optional<Run> queue(Task task, RunKind kind, String role, JSONB input) {
        Optional<Run> run = runs.queue(task.id(), kind, role, task.priority(), input);
        run.ifPresent(r -> event(task, "run_queued", Json.mapper().createObjectNode()
                .put("run_id", r.id().toString()).put("kind", kind.dbValue())));
        return run;
    }

    private int needsHumanAfter() {
        return routing.escalation() == null ? Integer.MAX_VALUE : routing.escalation().needsHumanAfterFailures();
    }

    private static JSONB feedbackInput(JSONB feedback) {
        if (feedback == null) return JSONB.valueOf("{}");
        try {
            ObjectNode input = Json.mapper().createObjectNode();
            input.set("feedback", Json.mapper().readTree(feedback.data()));
            return JSONB.valueOf(input.toString());
        } catch (Exception e) {
            return JSONB.valueOf("{}");
        }
    }

    /** The head, and the image inputs its diff touches: the reviewer is told (R5 spec §6.5). */
    private JSONB reviewInput(Task task, String headSha) {
        ObjectNode input = Json.mapper().createObjectNode().put("head_sha", headSha);
        Optional<List<String>> changed = riskPaths.changed(worktrees.resolve(task.id()), worktrees.base(task.id()).ref(),
                headSha);
        List<String> image = imageInputsTouched(task, headSha, changed);
        if (!image.isEmpty()) image.forEach(input.putArray("image_inputs")::add);
        return JSONB.valueOf(input.toString());
    }

    private static JSONB headInput(String headSha) {
        return JSONB.valueOf(Json.mapper().createObjectNode().put("head_sha", headSha).toString());
    }

    private long event(Task task, String type, ObjectNode payload) {
        return taskEvents.append(task.id(), ACTOR, type, JSONB.valueOf(payload.toString()));
    }
}
