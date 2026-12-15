package com.ai.orange.inbox;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.chat.CriticalActions;
import com.ai.orange.evidence.EvidenceTrialRepository;
import com.ai.orange.evidence.EvidenceTrials;
import com.ai.orange.json.Json;
import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.Conventions;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunGate;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunOutcome;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.task.StuckBranches;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskAttention;
import com.ai.orange.task.TaskEvent;
import com.ai.orange.task.TaskEventRepository;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskStatus;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * orange decides its own inbox (inbox spec §5.1, §5.3, §6, §12): a plan whose planner asks first and a
 * task stuck for a reason orange can do something about go to a {@code decide} run before anything is
 * filed. There is no item while orange decides (§12.1).
 *
 * <p>orange acts only on a confident answer ({@code auto-decide-confidence}, default 0.8) from a closed
 * list (§12.4): a plan's approve or revision note, a stuck task's reopen note. Acting files the item and
 * resolves it at once as {@code orange} with the run's rationale, through the item's resolver, so what
 * orange decided stays in the inbox for the user to audit. An answer outside the list, a critical one
 * ({@link CriticalActions#forOrange}), an unsure one or an escalation files the item for the user,
 * with orange's answer proposed. Whatever comes back is checked again under the subject's row lock: a
 * plan no longer {@code deciding}, or a task the user reopened, drops the answer.
 *
 * <p>Time ({@link #sweep}): a decide run that has not ended within {@code orange.inbox.decide-grace}, or
 * ended without a word, files the item; a paused scheduler files at once. A plan waiting for its
 * project's evidence trial asks once the trial's run started longer ago than the verify timeout plus
 * that grace (never while the run is queued).
 */
@Component
public class InboxDecisions {

    private static final Logger log = LoggerFactory.getLogger(InboxDecisions.class);

    /** Who resolved an item orange decided itself, and the author of what it does. */
    public static final String ORANGE = "orange";
    /** A plan's reason while it waits, {@code deciding}, for its project's evidence trial (inbox spec §12.2). */
    public static final String WAITING_FOR_TRIAL = "waiting for the evidence trial";
    /** The convention: how sure a decide run must be for orange to act on its answer. */
    public static final String CONFIDENCE = "auto-decide-confidence";
    static final double DEFAULT_CONFIDENCE = 0.8;
    private static final int MAX_TEXT = 1_000;
    private static final int MAX_WHY = 2_000;

    /** What a decide run decides about. */
    public enum Subject { PLAN, TASK }

    /**
     * The only kinds of item orange decides itself: a plan's approval and a stuck task. Never a
     * {@code deploy_approval} (R7 spec §5.2, builder's call R7-5): orange replacing itself is the user's call.
     */
    public static final Set<String> DECIDES = Set.of(AttentionItem.PLAN_APPROVAL, AttentionItem.TASK_NEEDS_HUMAN);

    /** What orange does with a decide run's answer. */
    public enum Act { ACT, FILE_WITH_ANSWER, FILE }

    /** Answers that would do something else than the closed list allows: they are the user's to give. */
    private static final Set<String> NOT_ORANGES = Set.of("drop", "no", "cancel", "archive", "ignore", "abandon",
            "delete", "dismiss", "reject", "stop", "confirm", "skip");

    private final RunRepository runs;
    private final PlanRepository plans;
    private final PlanService planService;
    private final TaskRepository tasks;
    private final TaskEventRepository events;
    private final TaskAttention taskAttention;
    private final StuckBranches branches;
    private final AttentionService attention;
    private final AttentionRepository items;
    private final Conventions conventions;
    private final SchedulerPause pause;
    private final RunGate gate;
    private final InboxProperties props;
    private final RunsProperties runProps;
    private final EvidenceTrialRepository trials;
    private final TransactionTemplate tx;
    /**
     * When a deploy hold was last seen (null: not since this instance started). A decide run queued during a
     * drain is counted from then, not from its queueing, once the hold lifts.
     */
    private volatile OffsetDateTime holdSeen;

    public InboxDecisions(RunRepository runs, PlanRepository plans, PlanService planService, TaskRepository tasks,
                          TaskEventRepository events, TaskAttention taskAttention, StuckBranches branches,
                          AttentionService attention, AttentionRepository items, Conventions conventions,
                          SchedulerPause pause, RunGate gate, InboxProperties props, RunsProperties runProps,
                          EvidenceTrialRepository trials, PlatformTransactionManager txManager) {
        this.runs = runs;
        this.plans = plans;
        this.planService = planService;
        this.tasks = tasks;
        this.events = events;
        this.taskAttention = taskAttention;
        this.branches = branches;
        this.attention = attention;
        this.items = items;
        this.conventions = conventions;
        this.pause = pause;
        this.gate = gate;
        this.props = props;
        this.runProps = runProps;
        this.trials = trials;
        this.tx = new TransactionTemplate(txManager);
    }

    // ─────────────────────────── the rules ───────────────────────────

    /** Whether orange decides items of {@code kind} itself ({@link #DECIDES}). */
    public static boolean decides(String kind) {
        return DECIDES.contains(kind);
    }

    /**
     * What orange does with {@code v} (null: the run gave no decision). An escalation files, with its
     * answer when it has one. An answer acts when it is on the closed list, not critical and at least
     * {@code threshold} sure; otherwise it is filed as orange's proposal.
     */
    public static Act judge(Subject subject, RunOutcome.Decision v, double threshold, boolean answerIsCritical) {
        if (v == null) return Act.FILE;
        String answer = v.answer() == null || v.answer().isBlank() ? null : v.answer().strip();
        if (answer == null) return Act.FILE;
        if (!RunOutcome.Decision.ANSWER.equals(v.verdict())) return Act.FILE_WITH_ANSWER;
        if (!onTheList(subject, answer) || answerIsCritical || v.confidence() < threshold) return Act.FILE_WITH_ANSWER;
        return Act.ACT;
    }

    /**
     * The closed list (§12.4): for a plan, approve or a revision note; for a task, a reopen note. A word
     * that drops, cancels, archives or ignores is not on it, nor is a bare approval as a task's note.
     */
    static boolean onTheList(Subject subject, String answer) {
        if (NOT_ORANGES.contains(PlanService.normalized(answer))) return false;
        return subject == Subject.PLAN || !PlanService.approves(answer);
    }

    /**
     * Whether orange can do anything about a stuck task by reopening it: not when its worktree moved
     * under orange ({@code reason} {@code worktree_moved}), not when integration failed on git, and not
     * when it gave up after failures whose last one was its repo or its convention
     * ({@code repo_unavailable}, {@code bad_convention}).
     *
     * @param reason       the {@code needs_human} event's reason (the reactor's), or null for a run's question
     * @param why          the words the item would carry
     * @param lastRunError the task's last finished run's failure reason, or null
     */
    static boolean fixable(String reason, String why, String lastRunError) {
        if ("worktree_moved".equals(reason)) return false;
        if (why != null && why.startsWith("Integration failed")) return false;
        return !("failures".equals(reason)
                && ("repo_unavailable".equals(lastRunError) || "bad_convention".equals(lastRunError)));
    }

    // ─────────────────────────── starting a decision ───────────────────────────

    /** Queues the decide run about {@code planId}, which is {@code deciding} already, in the caller's transaction. */
    public void decidePlan(UUID planId) {
        Run run = DecideInput.plan(planId).queue(runs);
        log.info("plan {}: orange decides it (run {})", planId, run.id());
    }

    /**
     * Takes a task that has just gone {@code needs_human} to a decide run, when orange may: the episode's
     * event was recorded, the reason is one orange can fix ({@link #fixable}), the task is under its cap
     * ({@code orange.inbox.unstick-max}, counted over its life) and the scheduler is not paused. A deploy
     * hold does not stop it: the decide run waits in the queue, and the hold is over within the drain and a
     * restart.
     *
     * @return true when a decide run was queued; false means the caller files the item now
     */
    public boolean decideTask(Task task, String why, long eventId) {
        if (eventId < 0 || props.unstickMax() <= 0 || pause.current().isPresent()) return false;
        TaskEvent event = events.findLatestOfType(task.id(), "needs_human").filter(e -> e.id() == eventId)
                .orElse(null);
        if (event == null) return false;
        String reason = text(event.payload(), "reason");
        String lastError = runs.findLastFinished(task.id()).map(Run::error).orElse(null);
        if (!fixable(reason, why, lastError)) {
            log.info("task {}: stuck for a reason orange cannot fix; it goes to the user", task.id());
            return false;
        }
        Boolean queued = tx.execute(s -> {
            Task t = tasks.lockForUpdate(task.id()).orElse(null);
            if (t == null || t.status() != TaskStatus.NEEDS_HUMAN) return false;
            if (tasks.autoUnstick(t.id()) >= props.unstickMax()) return false;
            int n = tasks.incrementAutoUnstick(t.id());
            Run run = DecideInput.task(t.id()).queue(runs, Json.mapper().createObjectNode()
                    .put("event_id", eventId).put("why", clip(why == null ? "" : why.strip(), MAX_WHY)));
            log.info("task {}: orange decides it (run {}, {} of {})", t.id(), run.id(), n, props.unstickMax());
            return true;
        });
        return Boolean.TRUE.equals(queued);
    }

    // ─────────────────────────── after the run ───────────────────────────

    /** The post-run step of a decide run: act, or file the item with what orange made of it. */
    public void after(Run run, RunResult result) {
        DecideInput in = DecideInput.of(run).orElse(null);
        if (in == null) return;
        RunOutcome.Decision d = result.reason() == null && result.outcome() instanceof RunOutcome.Decision o ? o : null;
        String failure = d == null ? (result.reason() == null ? "no decision" : result.reason()) : null;
        try {
            if (in.isPlan()) afterPlan(run, in.id(), d, failure);
            else afterTask(run, in.id(), d, failure);
        } catch (RuntimeException e) {
            log.error("decide run {}: could not apply its decision: {}", run.id(), e.toString(), e);
        }
    }

    private void afterPlan(Run run, UUID planId, RunOutcome.Decision raw, String failure) {
        // One form of the answer from here on: "Approve." is the approve the critical list guards.
        RunOutcome.Decision d = canonical(raw);
        Plan plan = plans.findById(planId).orElse(null);
        Run latest = runs.findDetached(RunKind.DECIDE, "plan_id", planId).stream().findFirst().orElse(null);
        if (plan == null || !Plan.DECIDING.equals(plan.status()) || WAITING_FOR_TRIAL.equals(plan.reason())
                || latest == null || !latest.id().equals(run.id())) {
            log.info("decide run {}: plan {} has moved on; its answer is dropped", run.id(), planId);
            return;
        }
        boolean critical = d != null && CriticalActions.forOrange(Subject.PLAN, d.answer(),
                planService.evidenceInForce(plan.projectId()), planService.carriesEvidence(plan));
        double threshold = threshold(plan.projectId());
        Act act = judge(Subject.PLAN, d, threshold, critical);
        if (act == Act.ACT) {
            try {
                String acted = tx.execute(s -> {
                    Optional<AttentionItem> item = planService.askDeciding(planId, d.answer(), null);
                    if (item.isEmpty()) return "moved";
                    // Again under the plan's lock: evidence dropped since the check makes the approve critical.
                    Plan locked = plans.findById(planId).orElseThrow();
                    if (CriticalActions.forOrange(Subject.PLAN, d.answer(),
                            planService.evidenceInForce(locked.projectId()), planService.carriesEvidence(locked))) {
                        s.setRollbackOnly();
                        return "critical";
                    }
                    resolveAsOrange(item.get(), d.answer(), rationale(d));
                    return "acted";
                });
                if (!"critical".equals(acted)) {
                    if ("acted".equals(acted)) log.info("plan {}: orange answered \"{}\" itself", planId, d.answer());
                    return;
                }
                critical = true;
                act = Act.FILE_WITH_ANSWER;
            } catch (RuntimeException e) {
                // Rolled back (a revision while the scheduler is paused, say): the plan is still deciding.
                log.warn("plan {}: orange could not act on its answer; asking instead: {}", planId, e.toString());
                failure = "it could not act on its answer: " + oneLine(e.getMessage());
            }
        }
        planService.askDeciding(planId, act == Act.FILE ? null : d.answer(),
                view(d, act, critical, threshold, failure));
    }

    private void afterTask(Run run, UUID taskId, RunOutcome.Decision d, String failure) {
        long eventId = Optional.ofNullable(DecideInput.input(run, "event_id")).map(JsonNode::asLong).orElse(-1L);
        String why = Optional.ofNullable(DecideInput.input(run, "why")).map(JsonNode::asText).orElse(null);
        Task task = tasks.findById(taskId).orElse(null);
        if (task == null || !current(task, eventId)) {
            log.info("decide run {}: task {} has moved on; its answer is dropped", run.id(), taskId);
            return;
        }
        double threshold = threshold(task.projectId());
        Act act = judge(Subject.TASK, d, threshold, false);
        if (act == Act.ACT) {
            try {
                Boolean acted = tx.execute(s -> {
                    Task t = tasks.lockForUpdate(taskId).orElse(null);
                    if (t == null || !current(t, eventId)) return null;
                    AttentionItem item = taskAttention.raise(t, why, eventId, null, null, null);
                    resolveAsOrange(item, d.answer().strip(), rationale(d));
                    return true;
                });
                if (acted == null) {
                    log.info("decide run {}: task {} has moved on; its answer is dropped", run.id(), taskId);
                } else {
                    log.info("task {}: orange reopened it with \"{}\"", taskId, d.answer());
                }
                return;
            } catch (RuntimeException e) {
                log.warn("task {}: orange could not act on its answer; asking instead: {}", taskId, e.toString());
                failure = "it could not act on its answer: " + oneLine(e.getMessage());
            }
        }
        fileTask(taskId, eventId, why, act == Act.FILE ? null : d.answer(), view(d, act, false, threshold, failure));
    }

    /** Resolves an item as orange, only of a kind orange decides ({@link #DECIDES}). */
    private void resolveAsOrange(AttentionItem item, String answer, String rationale) {
        if (!decides(item.kind())) throw new IllegalStateException("orange does not decide " + item.kind() + " items");
        attention.resolve(item.id(), answer, ORANGE, rationale);
    }

    /**
     * At start: a hold still there (the deploy that restarted orange is not yet confirmed healthy) counts as seen
     * now, so the decide runs it kept queued through the drain and the restart get their grace from here.
     */
    @EventListener(ApplicationReadyEvent.class)
    void noteHoldAtStart() {
        try {
            if (gate.hold().isPresent()) holdSeen = OffsetDateTime.now();
        } catch (RuntimeException e) {
            log.warn("could not look at the deploy hold at start: {}", e.toString());
        }
    }

    /** Forgets the hold it saw (tests: one test's hold is not the next one's). */
    void forgetHold() {
        holdSeen = null;
    }

    private static OffsetDateTime later(OffsetDateTime a, OffsetDateTime b) {
        if (a == null) return b;
        return b != null && b.isAfter(a) ? b : a;
    }

    // ─────────────────────────── filing ───────────────────────────

    /** Whether the plan's latest decide run is still queued: it has not started, so a restart lost nothing. */
    public boolean decideQueued(UUID planId) {
        return runs.findDetached(RunKind.DECIDE, "plan_id", planId).stream().findFirst()
                .map(r -> r.status() == com.ai.orange.run.RunStatus.QUEUED).orElse(false);
    }

    /**
     * Files a plan orange was deciding as an ask, and calls off its decide runs that have not started.
     *
     * @param orangesView why orange did not decide it, for the body; may be null
     */
    public boolean fileDecidingPlan(UUID planId, String orangesView) {
        boolean filed = planService.askDeciding(planId, null, orangesView).isPresent();
        runs.cancelQueuedDetached(RunKind.DECIDE, "plan_id", planId);
        return filed;
    }

    /**
     * Files the item of a task's stuck episode {@code eventId}, when the task is still stuck in it and
     * nothing is filed for it yet. The branch is pushed first, outside the lock (it talks to GitHub).
     */
    private boolean fileTask(UUID taskId, long eventId, String why, String proposed, String orangesView) {
        Task task = tasks.findById(taskId).orElse(null);
        if (task == null || !current(task, eventId)) return false;
        StuckBranches.Pushed branch = branches.push(task);
        Boolean filed = tx.execute(s -> {
            Task t = tasks.lockForUpdate(taskId).orElse(null);
            if (t == null || !current(t, eventId)) return false;
            taskAttention.raise(t, why, eventId, branch, proposed, orangesView);
            return true;
        });
        return Boolean.TRUE.equals(filed);
    }

    /** The task is still stuck in episode {@code eventId}, and its item is not filed yet. */
    private boolean current(Task t, long eventId) {
        if (eventId < 0 || t.status() != TaskStatus.NEEDS_HUMAN) return false;
        boolean same = events.findLatestOfType(t.id(), "needs_human").map(e -> e.id() == eventId).orElse(false);
        return same && items.findByKey(TaskAttention.key(t.id(), eventId)).isEmpty();
    }

    // ─────────────────────────── time ───────────────────────────

    /**
     * Files what orange decided about for too long ({@code decide-grace}), or can no longer decide (its run
     * ended without a word, or is gone); with the scheduler paused, everything it was deciding. Plans that
     * wait for a trial that is no longer pending decide again. Returns how many items it filed.
     */
    public int sweep() {
        boolean paused = pause.current().isPresent();
        // A deploy hold is not a pause: a decide run queued meanwhile waits for the new version, not for the user.
        boolean held = !paused && gate.hold().isPresent();
        if (held) holdSeen = OffsetDateTime.now();
        OffsetDateTime seen = holdSeen;
        OffsetDateTime cutoff = OffsetDateTime.now().minus(props.decideGrace());
        int n = 0;
        for (Plan plan : plans.findByStatus(List.of(Plan.DECIDING))) {
            try {
                if (WAITING_FOR_TRIAL.equals(plan.reason())) {
                    if (paused) {
                        if (fileDecidingPlan(plan.id(), "orange is paused, so the evidence trial cannot run.")) n++;
                    } else if (!planService.redecide(plan.id()) && waitedTooLong(plan)) {
                        // A trial that never ends (one retried again and again) must not hold the plan for good.
                        if (fileDecidingPlan(plan.id(), "orange waited too long for the evidence trial.")) n++;
                    }
                    continue;
                }
                Run latest = runs.findDetached(RunKind.DECIDE, "plan_id", plan.id()).stream().findFirst().orElse(null);
                String why = giveUp(latest, paused, held, seen, cutoff);
                if (why != null && fileDecidingPlan(plan.id(), "orange could not decide this itself: " + why + ".")) n++;
            } catch (RuntimeException e) {
                log.warn("plan {}: could not file it: {}", plan.id(), e.toString());
            }
        }
        for (Task task : tasks.findByStatus(TaskStatus.NEEDS_HUMAN, null)) {
            try {
                Run latest = runs.findDetached(RunKind.DECIDE, "task_id", task.id()).stream().findFirst().orElse(null);
                if (latest == null) continue;
                String why = giveUp(latest, paused, held, seen, cutoff);
                if (why == null) continue;
                long eventId = Optional.ofNullable(DecideInput.input(latest, "event_id")).map(JsonNode::asLong)
                        .orElse(-1L);
                String stuck = Optional.ofNullable(DecideInput.input(latest, "why")).map(JsonNode::asText).orElse(null);
                if (fileTask(task.id(), eventId, stuck, null, "orange could not decide this itself: " + why + ".")) {
                    runs.cancelQueuedDetached(RunKind.DECIDE, "task_id", task.id());
                    n++;
                }
            } catch (RuntimeException e) {
                log.warn("task {}: could not file it: {}", task.id(), e.toString());
            }
        }
        return n;
    }

    /**
     * A plan has waited for its evidence trial longer than the trial may take: its pending run started
     * more than the verify timeout plus {@code decide-grace} ago. Never while that run is queued (it may
     * wait behind task verifies on the shared verify slots), and a retried trial counts from its new run.
     */
    private boolean waitedTooLong(Plan plan) {
        Run run = trials.pendingRun(plan.projectId()).flatMap(runs::findById).orElse(null);
        if (run == null) return false;
        // What the trial may take: its commands' timeouts may stretch the verify's.
        Duration timeout = runProps.timeout(RunKind.VERIFY);
        Duration mayTake = trials.findByRun(run.id())
                .map(t -> EvidenceTrials.deadline(timeout, t.commands().size())).orElse(timeout);
        return tooLong(run.status(), run.startedAt(), mayTake.plus(props.decideGrace()), OffsetDateTime.now());
    }

    /** Pure: a trial run that is running and started more than {@code limit} before {@code now}. */
    static boolean tooLong(com.ai.orange.run.RunStatus status, OffsetDateTime startedAt, Duration limit,
                           OffsetDateTime now) {
        return status == com.ai.orange.run.RunStatus.RUNNING && startedAt != null
                && startedAt.plus(limit).isBefore(now);
    }

    /**
     * Why orange gives up deciding with {@code run}, or null while it may still answer. The grace counts from the
     * run's start once it started; a queued run's from its queueing, or from when a deploy hold was last seen
     * ({@code holdSeen}, may be null) if that is later. A run queued while a deploy holds new work ({@code held})
     * waits it out: the time a deploy takes, its restart included, is never the user's item.
     */
    static String giveUp(Run run, boolean paused, boolean held, OffsetDateTime holdSeen, OffsetDateTime cutoff) {
        if (paused) return "the scheduler is paused";
        if (run == null) return "its decision run is gone";
        if (!run.status().isActive()) return "its decision run ended without an answer ("
                + (run.error() == null ? run.status().dbValue() : run.error()) + ")";
        if (held && run.status() == com.ai.orange.run.RunStatus.QUEUED) return null;
        OffsetDateTime from = run.startedAt() != null ? run.startedAt() : later(run.queuedAt(), holdSeen);
        if (from != null && from.isBefore(cutoff)) return "it took too long";
        return null;
    }

    // ─────────────────────────── helpers ───────────────────────────

    /** {@code d} with its answer in the one form orange acts on ({@link PlanService#canonical}). */
    static RunOutcome.Decision canonical(RunOutcome.Decision d) {
        if (d == null || d.answer() == null || d.answer().isBlank()) return d;
        return new RunOutcome.Decision(d.verdict(), PlanService.canonical(d.answer()), d.confidence(), d.rationale());
    }

    private double threshold(UUID projectId) {
        return conventions.resolve(CONFIDENCE, projectId, null).map(n -> n.asDouble(DEFAULT_CONFIDENCE))
                .orElse(DEFAULT_CONFIDENCE);
    }

    /** What orange made of it, a paragraph of the item's body. */
    static String view(RunOutcome.Decision d, Act act, boolean critical, double threshold, String failure) {
        if (d == null) {
            return "orange's view: it could not decide this itself (" + oneLine(failure == null ? "no decision" : failure)
                    + ").";
        }
        StringBuilder b = new StringBuilder("orange's view: ");
        String answer = d.answer() == null ? null : "\"" + clip(oneLine(d.answer()), MAX_TEXT) + "\"";
        if (failure != null) {
            b.append("it would answer ").append(answer).append(", but ").append(oneLine(failure)).append('.');
        } else if (!RunOutcome.Decision.ANSWER.equals(d.verdict())) {
            b.append("it leaves this to you");
            if (answer != null) b.append("; it would answer ").append(answer);
            b.append('.');
        } else if (critical) {
            b.append("it would answer ").append(answer).append(", but approving puts the plan's proposed tests in ")
                    .append("force, which only you do.");
        } else if (d.confidence() < threshold) {
            b.append("it would answer ").append(answer).append(String.format(Locale.ROOT,
                    ", but is not sure enough to act (confidence %.2f, below %.2f).", d.confidence(), threshold));
        } else {
            b.append("it would answer ").append(answer).append(", which is yours to give, not orange's.");
        }
        String why = rationale(d);
        if (why != null) b.append(" Why: ").append(why);
        return b.toString();
    }

    private static String rationale(RunOutcome.Decision d) {
        return d.rationale() == null || d.rationale().isBlank() ? null : clip(oneLine(d.rationale()), MAX_TEXT);
    }

    private static String text(JSONB payload, String key) {
        if (payload == null) return null;
        try {
            JsonNode v = Json.mapper().readTree(payload.data()).get(key);
            return v == null || v.isNull() ? null : v.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
