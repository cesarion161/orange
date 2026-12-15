package com.ai.orange.planner;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionResolver;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.evidence.EvidenceTrials;
import com.ai.orange.evidence.TrialFinished;
import com.ai.orange.inbox.InboxDecisions;
import com.ai.orange.json.Json;
import com.ai.orange.project.Conventions;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.run.RunGate;
import com.ai.orange.worktree.Git;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Plans of a project (remote-first spec §7.2): the user's request is planned in the background on a
 * read-only clone of the project's repo, with the project's facts in the prompt; then
 * {@link PlanApproval} dispatches the plan at once or files one urgent {@code plan_approval} item,
 * which the user answers with approve, drop or a note that revises the plan.
 *
 * <p>The planner takes minutes, so no transaction is open while it runs: only recording what it
 * delivered, the decision and the dispatch are one transaction, under the plan's row lock. An answer
 * acts under the same lock, so a plan dispatches exactly once.
 *
 * <p>Only the user puts evidence in force (builder's call 12): commands the planner proposes become the
 * project's {@code evidence} convention when the user approves the plan that carries them, and only
 * when none is in force.
 *
 * <p>orange decides before it asks (inbox spec §5.1, §12.1): a plan whose planner asks first is
 * {@code deciding} while a {@code decide} run answers in the user's place ({@link InboxDecisions}), and one
 * of a project whose tests are being tried waits, {@code deciding}, for the trial's end. A planner that
 * fails is planned once more before the failure is filed.
 */
@Service
public class PlanService implements AttentionResolver {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);

    /** The convention that overrides the planner's judgement: {@code auto}, {@code always} or {@code never}. */
    public static final String PLAN_APPROVAL = "plan-approval";
    static final String RESTARTED = "coordinator restarted";
    /** The note of the one revision orange makes of a plan whose planner failed. */
    static final String RETRIED = "orange retried: ";
    private static final String APPROVAL_KEY = AttentionItem.PLAN_APPROVAL + ":";
    private static final int MAX_ARCHITECTURE = 100_000;
    private static final int MAX_TITLE = 240;

    private final PlanRepository plans;
    private final PlannerService planner;
    private final PlannerProperties props;
    private final PlanGraphService graph;
    private final ProjectService projects;
    private final SpaceService space;
    private final Conventions conventions;
    private final WorkConventions work;
    private final Mirrors mirrors;
    private final AttentionService attention;
    private final RunGate gate;
    private final ObjectProvider<EvidenceTrials> trials;
    private final ObjectProvider<InboxDecisions> decisions;
    private final TransactionTemplate tx;
    /**
     * A transaction of its own: a trial's end is published from the afterCommit of the trial's
     * transaction, where a joined transaction would leave a half-done dispatch to be committed anyway.
     */
    private final TransactionTemplate ownTx;

    /** Plans this instance is planning right now: never failed as leftovers of a restart. */
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    /** The reason of a {@code planning} plan whose planner waits for a deploy hold to lift. */
    public static final String WAITING_FOR_HOLD = "waiting for orange's deploy to finish";
    /** How often a plan that waits for a deploy hold looks again. */
    static final Duration HOLD_POLL = Duration.ofSeconds(5);

    public PlanService(PlanRepository plans, PlannerService planner, PlannerProperties props, PlanGraphService graph,
                       ProjectService projects, SpaceService space, Conventions conventions, WorkConventions work,
                       Mirrors mirrors, AttentionService attention, RunGate gate,
                       ObjectProvider<EvidenceTrials> trials, ObjectProvider<InboxDecisions> decisions,
                       PlatformTransactionManager txManager) {
        this.trials = trials;
        this.decisions = decisions;
        this.plans = plans;
        this.planner = planner;
        this.props = props;
        this.graph = graph;
        this.projects = projects;
        this.space = space;
        this.conventions = conventions;
        this.work = work;
        this.mirrors = mirrors;
        this.attention = attention;
        this.gate = gate;
        this.tx = new TransactionTemplate(txManager);
        this.ownTx = new TransactionTemplate(txManager);
        this.ownTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Starts planning {@code request} for a project and returns at once with the plan, {@code planning}.
     * It then dispatches or asks within minutes.
     *
     * @param projectRef   the project's id or name
     * @param milestoneRef an active milestone of the project, by id or by its text; null or blank for none
     * @throws IllegalArgumentException when the request is blank, the project is unknown, not active or has
     *                                  no GitHub repo, the milestone is not an active one of the project, or
     *                                  the scheduler is paused or a deploy holds it; nothing is planned then
     */
    public Plan start(String projectRef, String request, String milestoneRef) {
        if (request == null || request.isBlank()) {
            throw new IllegalArgumentException("a plan needs a request: say what to build");
        }
        Project project = projects.find(projectRef)
                .orElseThrow(() -> new IllegalArgumentException("no such project: " + projectRef));
        if (!Project.ACTIVE.equals(project.status())) {
            throw new IllegalArgumentException("project " + project.name() + " is " + project.status()
                    + ", not active");
        }
        if (projects.githubRepos(project.id()).isEmpty()) {
            throw new IllegalArgumentException("project " + project.name() + " has no GitHub repo; attach one with "
                    + "orange_project_update add_repo owner/name");
        }
        UUID milestone = null;
        if (milestoneRef != null && !milestoneRef.isBlank()) {
            milestone = milestone(project.id(), milestoneRef)
                    .orElseThrow(() -> new IllegalArgumentException("no active milestone " + milestoneRef.strip()
                            + " in project " + project.name()));
        }
        refuseWhilePaused();
        Plan plan = plans.insert(project.id(), request.strip(), null, null, milestone);
        log.info("plan {} for {}: planning", plan.id(), project.name());
        spawn(plan.id());
        return plan;
    }

    /**
     * Plans {@code planId}, which must be {@code planning}, and decides: dispatch or ask. Takes the
     * planner's minutes; holds no transaction meanwhile. Never throws: a plan that cannot be planned
     * fails and files a {@code plan_failed} item.
     */
    void plan(UUID planId) {
        inFlight.add(planId);
        try {
            Plan plan = plans.findById(planId).orElse(null);
            if (plan == null || !Plan.PLANNING.equals(plan.status())) return;
            boolean mayStart;
            try {
                mayStart = waitForHold(planId);
            } catch (RuntimeException e) {
                // The hold or the plan's row could not be read: the plan fails as any planning trouble does.
                log.error("plan {}: could not wait for the deploy hold: {}", planId, e.toString());
                fail(planId, "could not wait for the deploy hold: " + oneLine(e.getMessage()), null);
                return;
            }
            if (!mayStart) return;
            PlannerService.PlanResult result;
            Path dir = Path.of(props.outputRoot()).toAbsolutePath().normalize().resolve(planId.toString());
            try {
                Files.createDirectories(dir);
                List<Repo> repos = projects.githubRepos(plan.projectId());
                String base = repos.isEmpty() ? null : baseBranch(plan.projectId(), repos.getFirst());
                boolean cloned = !repos.isEmpty() && cloneRepo(planId, repos.getFirst(), base, dir.resolve("repo"));
                Revision revision = revision(plan);
                String prompt = PlannerPrompt.build(plan.request(), revision.notes(), revision.previous(),
                        facts(plan.projectId(), repos, base, cloned));
                result = planner.plan(dir, prompt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(planId, "interrupted", null);
                return;
            } catch (IOException | RuntimeException e) {
                log.error("plan {}: could not plan: {}", planId, e.toString());
                fail(planId, "could not plan: " + oneLine(e.getMessage()), null);
                return;
            } finally {
                // The clone was only for the planner to read; plan.json and architecture.md stay.
                deleteQuietly(dir.resolve("repo"));
            }
            if (!"success".equals(result.status())) {
                fail(planId, result.status(), result.runId());
                return;
            }
            // A project without tests: a trial of what orange detects may start now (inbox spec §12.5),
            // and the plan then waits for it. Outside the transaction: it fetches and clones.
            if (!evidenceInForce(plan.projectId())) {
                try {
                    trials.getObject().request(plan.projectId());
                } catch (RuntimeException e) {
                    log.warn("plan {}: could not start an evidence trial: {}", planId, e.toString());
                }
            }
            try {
                tx.executeWithoutResult(s -> decide(planId, result));
            } catch (RuntimeException e) {
                // Rolled back: the plan is still planning and no task exists.
                log.error("plan {}: could not record or dispatch it: {}", planId, e.toString());
                fail(planId, "could not dispatch: " + oneLine(e.getMessage()), result.runId());
            }
        } catch (RuntimeException e) {
            log.error("plan {}: failed unexpectedly", planId, e);
        } finally {
            inFlight.remove(planId);
        }
    }

    /**
     * Records what the planner delivered and then what orange decided, in the caller's transaction:
     * dispatch, ask, decide itself or wait for the project's evidence trial.
     */
    private void decide(UUID planId, PlannerService.PlanResult result) {
        Plan plan = plans.lock(planId).orElse(null);
        if (plan == null || !Plan.PLANNING.equals(plan.status())) return;
        PlanJson pj = result.plan();
        // Commands that could read one way and run another are not shown to the user to approve.
        String refused = PlanJson.evidenceRefusal(pj.evidence()).orElse(null);
        if (refused != null) {
            log.warn("plan {}: refused the planner's proposed evidence commands: {}", planId, refused);
            pj = pj.withoutEvidence();
        }
        UUID milestone = plan.milestoneId() != null ? plan.milestoneId()
                : pj.milestone() == null ? null : milestoneById(plan.projectId(), pj.milestone()).orElse(null);
        plans.finishPlanning(planId, Plan.PLANNING, null, null, json(pj), architecture(result.architectureMd()), null,
                result.runId(), milestone);
        plan = plans.findById(planId).orElseThrow();
        boolean inForce = evidenceInForce(plan.projectId());
        route(plan, pj, PlanApproval.decide(convention(plan.projectId()), evidence(plan.projectId(), inForce), pj),
                inForce, refused);
    }

    /**
     * Does what {@code decision} says with {@code plan} (planning, or deciding while it waited for a trial):
     * dispatches it, asks the user, queues orange's decide run, or waits for the trial. A paused scheduler
     * (not a deploy hold: the decide run waits in the queue) and a plan orange revised itself already ask
     * instead of deciding again.
     */
    private void route(Plan plan, PlanJson pj, PlanApproval.Decision decision, boolean inForce, String refused) {
        String name = projects.find(plan.projectId().toString()).map(Project::name).orElse("a project");
        PlanApproval.Outcome outcome = decision.outcome();
        if (outcome == PlanApproval.Outcome.DECIDE && (gate.pause().isPresent() || revisedByOrange(plan))) {
            outcome = PlanApproval.Outcome.ASK;
        }
        switch (outcome) {
            case DISPATCH -> {
                int n = graph.ingest(pj, plan.projectId().toString(), repoOf(plan.projectId(), pj), plan.id(),
                        plan.milestoneId()).size();
                plans.decision(plan.id(), plan.status(), false, null);
                plans.move(plan.id(), plan.status(), Plan.DISPATCHED);
                log.info("plan {} for {}: dispatched {} tasks", plan.id(), name, n);
            }
            case ASK -> {
                ask(plan, decision.reason(), inForce, refused, "approve", null);
                log.info("plan {} for {}: asks first ({})", plan.id(), name, decision.reason());
            }
            case DECIDE -> {
                plans.decision(plan.id(), Plan.DECIDING, true, decision.reason());
                decisions.getObject().decidePlan(plan.id());
                log.info("plan {} for {}: orange decides ({})", plan.id(), name, decision.reason());
            }
            case WAIT_TRIAL -> {
                plans.decision(plan.id(), Plan.DECIDING, null, InboxDecisions.WAITING_FOR_TRIAL);
                log.info("plan {} for {}: waits for the evidence trial", plan.id(), name);
            }
        }
    }

    /** Files the plan's urgent {@code plan_approval} item and moves it to {@code asking}. */
    private AttentionItem ask(Plan plan, String reason, boolean inForce, String refused, String proposed,
                              String orangesView) {
        plans.decision(plan.id(), Plan.ASKING, true, reason);
        String name = projects.find(plan.projectId().toString()).map(Project::name).orElse("a project");
        String body = PlanText.body(plan.request(), reason, parse(plan.plan()), inForce, refused);
        if (orangesView != null && !orangesView.isBlank()) body = body + "\n\n" + orangesView.strip();
        AttentionItem item = attention.raise(AttentionItem.PLAN_APPROVAL, APPROVAL_KEY + plan.id(), AttentionItem.URGENT,
                plan.projectId(), null, null, title("Approve the plan for " + name + "? " + reason), body, proposed);
        plans.setAttention(plan.id(), item.id());
        return item;
    }

    /**
     * Files the {@code plan_approval} item of a plan orange was deciding (it did not act, gave up, or was
     * restarted): the plan asks, with orange's answer proposed ({@code proposed}; null proposes approve) and
     * its view in the body. Joins the caller's transaction.
     *
     * @return the item; empty when the plan is no longer deciding
     */
    public Optional<AttentionItem> askDeciding(UUID planId, String proposed, String orangesView) {
        return tx.execute(s -> {
            Plan plan = plans.lock(planId).orElse(null);
            if (plan == null || !Plan.DECIDING.equals(plan.status())) return Optional.<AttentionItem>empty();
            String reason = InboxDecisions.WAITING_FOR_TRIAL.equals(plan.reason()) || plan.reason() == null
                    ? "no tests in force yet" : plan.reason();
            AttentionItem item = ask(plan, reason, evidenceInForce(plan.projectId()), null,
                    proposed == null || proposed.isBlank() ? "approve" : proposed, orangesView);
            log.info("plan {}: asks the user ({})", planId, reason);
            return Optional.of(item);
        });
    }

    /**
     * Decides again about a plan that waited for its project's evidence trial (inbox spec §12.2): it
     * dispatches, decides or asks now, or keeps waiting while a trial is still pending.
     *
     * @return whether the plan stopped waiting
     */
    public boolean redecide(UUID planId) {
        Boolean moved = tx.execute(s -> {
            Plan plan = plans.lock(planId).orElse(null);
            if (plan == null || !Plan.DECIDING.equals(plan.status())
                    || !InboxDecisions.WAITING_FOR_TRIAL.equals(plan.reason())) return false;
            PlanJson pj = parse(plan.plan());
            boolean inForce = evidenceInForce(plan.projectId());
            PlanApproval.Decision d = PlanApproval.decide(convention(plan.projectId()),
                    evidence(plan.projectId(), inForce), pj);
            if (d.outcome() == PlanApproval.Outcome.WAIT_TRIAL) return false;
            route(plan, pj, d, inForce, null);
            return true;
        });
        return Boolean.TRUE.equals(moved);
    }

    /**
     * A project's trial ended: every plan of it that waited decides again, each in a transaction of its
     * own (this runs in the afterCommit of the trial's), so a failure rolls that plan back whole.
     */
    @EventListener
    void onTrialFinished(TrialFinished event) {
        for (Plan p : plans.findByStatus(List.of(Plan.DECIDING))) {
            if (!p.projectId().equals(event.projectId()) || !InboxDecisions.WAITING_FOR_TRIAL.equals(p.reason())) {
                continue;
            }
            try {
                ownTx.execute(s -> redecide(p.id()));
            } catch (RuntimeException e) {
                log.warn("plan {}: could not decide again after the evidence trial: {}", p.id(), e.toString());
            }
        }
    }

    /** Whether the project's evidence trial is pending, when nothing is in force. */
    private PlanApproval.Evidence evidence(UUID projectId, boolean inForce) {
        if (inForce) return PlanApproval.Evidence.IN_FORCE;
        return trials.getObject().state(projectId) == PlanApproval.Evidence.TRIAL_PENDING
                ? PlanApproval.Evidence.TRIAL_PENDING : PlanApproval.Evidence.NONE;
    }

    private String convention(UUID projectId) {
        return conventions.resolve(PLAN_APPROVAL, projectId, null).map(v -> v.asText(PlanApproval.AUTO))
                .orElse(PlanApproval.AUTO);
    }

    /**
     * Whether a plan revises one whose item orange answered itself: orange revises a request once, and
     * the revision that still asks first goes to the user, so a decision never loops.
     */
    private boolean revisedByOrange(Plan plan) {
        Set<UUID> seen = new HashSet<>();
        UUID at = plan.revisesId();
        while (at != null && seen.add(at)) {
            Plan before = plans.findById(at).orElse(null);
            if (before == null) return false;
            if (before.attentionId() != null && attention.find(before.attentionId())
                    .map(i -> InboxDecisions.ORANGE.equals(i.resolvedBy())).orElse(false)) return true;
            at = before.revisesId();
        }
        return false;
    }

    /** Whether the plan, or one it revises, is already orange's retry of a failed planner. */
    private boolean retriedByOrange(Plan plan) {
        Set<UUID> seen = new HashSet<>();
        Plan at = plan;
        while (at != null && seen.add(at.id())) {
            if (at.note() != null && at.note().startsWith(RETRIED)) return true;
            at = at.revisesId() == null ? null : plans.findById(at.revisesId()).orElse(null);
        }
        return false;
    }

    @Override
    public Set<String> kinds() {
        return Set.of(AttentionItem.PLAN_APPROVAL, AttentionItem.PLAN_FAILED);
    }

    /**
     * The user's answer to a plan's item, in {@link AttentionService#resolve}'s transaction. To a
     * {@code plan_approval}: approve ({@link #approves}) dispatches the plan, after
     * putting its proposed evidence in force when the project has none; {@code drop} or {@code no} drops it;
     * any other text drops it and plans the request again with that text as the revision note. A plan
     * that no longer asks is left as it is. A {@code plan_failed} item only resolves.
     *
     * @throws IllegalArgumentException for a blank answer, or a revision while the scheduler is paused or held
     */
    @Override
    public void onResolve(AttentionItem item, String answer) {
        if (!AttentionItem.PLAN_APPROVAL.equals(item.kind())) return;
        UUID planId = planOf(item);
        if (planId == null) return;
        Plan plan = plans.lock(planId).orElse(null);
        if (plan == null || !Plan.ASKING.equals(plan.status())) return;
        String a = answer == null ? "" : answer.strip();
        if (approves(a)) {
            approve(plan, approver(item.resolvedBy()));
            return;
        }
        switch (normalized(a)) {
            case "drop", "no" -> {
                plans.move(planId, Plan.ASKING, Plan.DROPPED);
                log.info("plan {}: dropped by the user", planId);
            }
            case "" -> throw new IllegalArgumentException("answer approve, drop, or what to change");
            default -> revise(plan, a);
        }
    }

    /**
     * Whether the plan carries the planner's proposed evidence commands, which approving it would put in
     * force; a plan that cannot be read counts as carrying some.
     */
    public boolean carriesEvidence(Plan plan) {
        try {
            return !parse(plan.plan()).evidence().isEmpty();
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether {@code answer} to a {@code plan_approval} item approves the plan (and dispatches it):
     * {@code approve}, {@code approved}, {@code yes} or {@code ok}, in any case, with a trailing full stop or
     * exclamation mark ({@code "Approve."}, {@code "ok!"}); never a question ({@code "approve?"}). Anything longer ({@code "approve but split task 3"}) is a
     * revision note.
     */
    public static boolean approves(String answer) {
        return switch (normalized(answer)) {
            case "approve", "approved", "yes", "ok" -> true;
            default -> false;
        };
    }

    /**
     * An answer as orange acts on it and records it: {@code approve} for every way of approving
     * ({@link #approves}), otherwise the answer stripped (a revision note keeps its words and case).
     */
    public static String canonical(String answer) {
        if (answer == null) return null;
        return approves(answer) ? "approve" : answer.strip();
    }

    /**
     * {@code answer} stripped, lower-cased and without trailing full stops and exclamation marks, for
     * comparing; never null. A question mark stays: "approve?" asks, it does not approve.
     */
    public static String normalized(String answer) {
        if (answer == null) return "";
        return answer.strip().toLowerCase(Locale.ROOT).replaceAll("[.!\\s]+$", "");
    }

    /**
     * When {@code attentionId} is a {@code plan_approval} item whose plan carries proposed evidence
     * commands, which approving it would put in force: those commands. A plan that cannot be read counts
     * as carrying some (an empty list). Empty for any other item.
     */
    public Optional<List<String>> approvalEvidence(UUID attentionId) {
        AttentionItem item = attention.find(attentionId).orElse(null);
        if (item == null || !AttentionItem.PLAN_APPROVAL.equals(item.kind())) return Optional.empty();
        UUID planId = planOf(item);
        if (planId == null) return Optional.empty();
        Plan plan = plans.findById(planId).orElse(null);
        if (plan == null) return Optional.empty();
        List<String> evidence;
        try {
            evidence = parse(plan.plan()).evidence();
        } catch (RuntimeException unreadable) {
            return Optional.of(List.of());
        }
        return evidence.isEmpty() ? Optional.empty() : Optional.of(evidence);
    }

    /**
     * Who approved, as the space records it: the user through a chat ({@code resolved_by}
     * {@code user:chat:<id>}) as {@code user} with ref {@code chat:<id>}, orange deciding itself as orange,
     * anyone else as the user.
     */
    static SpaceService.Author approver(String resolvedBy) {
        if (InboxDecisions.ORANGE.equals(resolvedBy)) return SpaceService.Author.ORANGE;
        String prefix = "user:chat:";
        if (resolvedBy != null && resolvedBy.startsWith(prefix)) {
            try {
                UUID chat = UUID.fromString(resolvedBy.substring(prefix.length()));
                return new SpaceService.Author(SpaceItem.USER, "chat:" + chat);
            } catch (IllegalArgumentException notAChat) {
                return SpaceService.Author.USER;
            }
        }
        return SpaceService.Author.USER;
    }

    private void approve(Plan plan, SpaceService.Author approver) {
        PlanJson pj = parse(plan.plan());
        if (!pj.evidence().isEmpty() && !evidenceInForce(plan.projectId())) {
            if (SpaceItem.ORANGE.equals(approver.kind())) {
                // Only the user puts a planner's proposed commands in force (inbox spec §12.3, §12.4).
                throw new IllegalStateException("orange does not approve a plan whose proposed tests would go in "
                        + "force; that is the user's to do");
            }
            // The user's approval is the user putting these commands in force (builder's call 12).
            space.setConvention(plan.projectId(), null, WorkConventions.EVIDENCE,
                    Json.mapper().valueToTree(pj.evidence()), approver);
        }
        int n = graph.ingest(pj, plan.projectId().toString(), repoOf(plan.projectId(), pj), plan.id(),
                plan.milestoneId()).size();
        plans.move(plan.id(), Plan.ASKING, Plan.DISPATCHED);
        log.info("plan {}: approved, dispatched {} tasks", plan.id(), n);
    }

    private void revise(Plan plan, String note) {
        refuseWhilePaused();
        plans.move(plan.id(), Plan.ASKING, Plan.DROPPED);
        Plan next = plans.insert(plan.projectId(), plan.request(), note, plan.id(), plan.milestoneId());
        log.info("plan {}: revised as plan {}", plan.id(), next.id());
        afterCommit(() -> spawn(next.id()));
    }

    /**
     * The repo a plan's tasks go to unless a task names another: the plan's own {@code repo}, else the
     * repo that was cloned for the planner (the project's first GitHub repo).
     */
    private String repoOf(UUID projectId, PlanJson pj) {
        if (pj.repo() != null && !pj.repo().isBlank()) return pj.repo();
        List<Repo> repos = projects.githubRepos(projectId);
        return repos.isEmpty() ? null : repos.getFirst().key().toString();
    }

    /** What a revision tells the planner: every note along its chain, oldest first, and the plan it revises. */
    private record Revision(List<String> notes, PlanJson previous) {}

    private Revision revision(Plan plan) {
        List<String> notes = new ArrayList<>();
        PlanJson previous = null;
        Set<UUID> seen = new HashSet<>();
        Plan at = plan;
        while (at != null && seen.add(at.id())) {
            if (at.note() != null && !at.note().isBlank()) notes.add(at.note());
            if (at.revisesId() == null) break;
            Plan before = plans.findById(at.revisesId()).orElse(null);
            if (previous == null && before != null && before.plan() != null) {
                try {
                    previous = parse(before.plan());
                } catch (IllegalStateException unreadable) {
                    // the revision is planned without it
                }
            }
            at = before;
        }
        return new Revision(notes.reversed(), previous);
    }

    /**
     * At start: a plan left {@code planning} by a previous instance will never finish; it fails and says
     * so, unless its planner never started because it waited for a deploy hold: that one is planned again.
     * One left {@code deciding} asks the user instead (inbox spec §12.1), unless it waited for a trial that
     * is still pending (it then decides again when that trial ends) or its decide run is still queued (the
     * scheduler claims it when nothing holds it).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void failLeftovers() {
        for (Plan p : plans.findByStatus(List.of(Plan.PLANNING))) {
            if (inFlight.contains(p.id())) continue;
            if (WAITING_FOR_HOLD.equals(p.reason())) {
                log.info("plan {}: its planner waited for a deploy hold; planning it now", p.id());
                spawn(p.id());
                continue;
            }
            fail(p.id(), RESTARTED, null);
        }
        for (Plan p : plans.findByStatus(List.of(Plan.DECIDING))) {
            try {
                if (InboxDecisions.WAITING_FOR_TRIAL.equals(p.reason())) redecide(p.id());
                // A decide run still queued (one a deploy hold kept waiting) waits for the scheduler: no item.
                else if (!decisions.getObject().decideQueued(p.id())) {
                    decisions.getObject().fileDecidingPlan(p.id(), null);
                }
            } catch (RuntimeException e) {
                log.warn("plan {}: could not ask after the restart: {}", p.id(), e.toString());
            }
        }
    }

    /**
     * The plan fails with {@code failure} (when it is still planning). The first failure of a request is
     * planned once more by orange, with the failure as the revision's note (inbox spec §5.6); a second one,
     * a restart, a shutdown or a paused scheduler files a normal {@code plan_failed} item.
     */
    private void fail(UUID planId, String failure, UUID runId) {
        try {
            tx.executeWithoutResult(s -> {
                Plan plan = plans.lock(planId).orElse(null);
                if (plan == null || !Plan.PLANNING.equals(plan.status())) return;
                plans.finishPlanning(planId, Plan.FAILED, null, null, null, null, failure, runId, plan.milestoneId());
                boolean retry = !RESTARTED.equals(failure) && !"interrupted".equals(failure)
                        && gate.pause().isEmpty() && !retriedByOrange(plan);
                if (retry) {
                    Plan next = plans.insert(plan.projectId(), plan.request(), RETRIED + failure, planId,
                            plan.milestoneId());
                    log.warn("plan {} failed ({}): orange plans it once more as plan {}", planId, failure, next.id());
                    afterCommit(() -> spawn(next.id()));
                    return;
                }
                String name = projects.find(plan.projectId().toString()).map(Project::name).orElse("a project");
                attention.raise(AttentionItem.PLAN_FAILED, AttentionItem.PLAN_FAILED + ":" + planId, AttentionItem.NORMAL,
                        plan.projectId(), null, null, title("Plan for " + name + " failed: " + failure),
                        "Request: " + oneLine(plan.request()) + "\nThe planner did not deliver: " + failure
                                + ".\nAsk again with orange_plan, or resolve this item.", null);
                log.warn("plan {} for {} failed: {}", planId, name, failure);
            });
        } catch (RuntimeException e) {
            log.error("plan {}: could not record its failure ({}): {}", planId, failure, e.toString());
        }
    }

    // ─────────────────────────── helpers ────────────────────────────────

    /**
     * A plan whose planner would start while a deploy holds new work (a retry orange made, R7 spec §5.5) waits for
     * the hold to lift, marked {@link #WAITING_FOR_HOLD}, so a restart meanwhile (the deploy's own) plans it again
     * ({@link #failLeftovers}) rather than failing it. Interrupted while it waits, it stays marked and files nothing.
     *
     * @return whether the planner may start now
     */
    boolean waitForHold(UUID planId) {
        if (gate.hold().isEmpty()) return true;
        plans.reason(planId, Plan.PLANNING, WAITING_FOR_HOLD);
        log.info("plan {}: waits for the deploy hold to lift", planId);
        try {
            while (gate.hold().isPresent()) Thread.sleep(HOLD_POLL.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.info("plan {}: stopped while it waited for the deploy hold; the next start plans it", planId);
            return false;
        }
        plans.reason(planId, Plan.PLANNING, null);
        return true;
    }

    private void spawn(UUID planId) {
        inFlight.add(planId);
        Thread.ofVirtual().name("plan-" + planId).start(() -> plan(planId));
    }

    private void refuseWhilePaused() {
        gate.pause().ifPresent(p -> {
            throw new IllegalArgumentException("the scheduler is paused (" + p.reason()
                    + "): orange plans nothing until it is resumed");
        });
        gate.hold().ifPresent(h -> {
            throw new IllegalArgumentException(RunGate.words(h) + (h.rollbackFailed()
                    ? ": orange plans nothing until then"
                    : ": orange plans nothing until the new version is up; ask again in a few minutes"));
        });
    }

    private static void afterCommit(Runnable r) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            r.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                r.run();
            }
        });
    }

    /**
     * A clone of {@code origin/<base>} of the repo's mirror at {@code into}, fetched first. orange runs
     * no git there afterwards. False when it cannot be made: the planner then plans without it.
     */
    private boolean cloneRepo(UUID planId, Repo repo, String base, Path into) {
        try {
            mirrors.fetch(repo.key());
        } catch (RuntimeException e) {
            log.warn("plan {}: could not fetch {}; planning on the mirror as it is: {}", planId, repo.key(),
                    e.getMessage());
        }
        try {
            Path mirror = mirrors.path(repo.key());
            Files.createDirectories(into);
            Git.run(into, Git.QUICK, "init", "--quiet");
            // Into FETCH_HEAD: the new repository's unborn HEAD may already name the base branch.
            Git.run(into, Git.SLOW, "fetch", "--quiet", "--no-tags", mirror.toString(), "refs/remotes/origin/" + base);
            // Links the repository holds become plain files: none points the planner out of repo/.
            Git.run(into, Git.SLOW, "-c", "core.symlinks=false", "checkout", "--quiet", "-B", base, "FETCH_HEAD");
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("plan {}: planning without the repository; it could not be cloned: {}", planId, e.getMessage());
            deleteQuietly(into);
            return false;
        }
    }

    /** The branch a task of the repo integrates onto, as {@code RepoTaskBases} finds it. */
    private String baseBranch(UUID projectId, Repo repo) {
        return work.baseBranch(projectId, null)
                .or(() -> Optional.ofNullable(repo.defaultBranch()).filter(b -> !b.isBlank()))
                .or(() -> {
                    try {
                        return mirrors.defaultBranch(repo.key());
                    } catch (RuntimeException e) {
                        return Optional.empty();
                    }
                })
                .orElse("main");
    }

    private PlannerPrompt.Facts facts(UUID projectId, List<Repo> repos, String base, boolean cloned) {
        String name = projects.find(projectId.toString()).map(Project::name).orElse(projectId.toString());
        List<SpaceItem> active = space.current(projectId).stream()
                .filter(i -> SpaceItem.ACTIVE.equals(i.status()) && i.sessionId() == null).toList();
        List<PlannerPrompt.Milestone> milestones = active.stream()
                .filter(i -> SpaceItem.MILESTONE.equals(i.kind()))
                .map(i -> new PlannerPrompt.Milestone(i.id().toString(), text(i),
                        i.dueAt() == null ? null : i.dueAt().toLocalDate().toString()))
                .toList();
        List<String> evidence;
        try {
            evidence = work.evidence(projectId, null).stream().map(c -> c.command()).toList();
        } catch (IllegalArgumentException broken) {
            evidence = List.of();
        }
        String review = conventions.resolve(WorkConventions.REVIEW, projectId, null).map(JsonNode::asText).orElse(null);
        return new PlannerPrompt.Facts(name, repos.stream().map(r -> r.key().toString()).toList(), base,
                texts(active, SpaceItem.GOAL), milestones, texts(active, SpaceItem.DECISION),
                texts(active, SpaceItem.NOTE), evidence, review, cloned,
                repos.isEmpty() ? null : repos.getFirst().key().toString());
    }

    /**
     * Whether the project's work can be verified without the planner's proposal: it has evidence
     * commands in force, or its {@code done} convention asks for none. A convention that is not a list
     * of commands counts as in force: the user set it, and the verify run says what is wrong with it.
     */
    public boolean evidenceInForce(UUID projectId) {
        if (!work.done(projectId, null).contains(WorkConventions.EVIDENCE)) return true;
        try {
            return !work.evidence(projectId, null).isEmpty();
        } catch (IllegalArgumentException broken) {
            return true;
        }
    }

    /** An active milestone of the project, by id or by its text (ignoring case). */
    private Optional<UUID> milestone(UUID projectId, String ref) {
        Optional<UUID> byId = milestoneById(projectId, ref);
        if (byId.isPresent()) return byId;
        List<SpaceItem> named = space.current(projectId).stream()
                .filter(i -> isActiveMilestone(i, projectId) && text(i).equalsIgnoreCase(ref.strip())).toList();
        return named.size() == 1 ? Optional.of(named.getFirst().id()) : Optional.empty();
    }

    private Optional<UUID> milestoneById(UUID projectId, String ref) {
        UUID id;
        try {
            id = UUID.fromString(ref.strip());
        } catch (IllegalArgumentException notAnId) {
            return Optional.empty();
        }
        return space.find(id).filter(i -> isActiveMilestone(i, projectId)).map(SpaceItem::id);
    }

    private static boolean isActiveMilestone(SpaceItem i, UUID projectId) {
        return SpaceItem.MILESTONE.equals(i.kind()) && SpaceItem.ACTIVE.equals(i.status())
                && projectId.equals(i.projectId()) && i.sessionId() == null;
    }

    private static List<String> texts(List<SpaceItem> items, String kind) {
        return items.stream().filter(i -> kind.equals(i.kind())).map(PlanService::text).toList();
    }

    private static String text(SpaceItem i) {
        try {
            return Json.mapper().readTree(i.body().data()).path("text").asText("");
        } catch (IOException e) {
            return "";
        }
    }

    private static UUID planOf(AttentionItem item) {
        String key = item.dedupeKey();
        if (key == null || !key.startsWith(APPROVAL_KEY)) return null;
        try {
            return UUID.fromString(key.substring(APPROVAL_KEY.length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static JSONB json(PlanJson plan) {
        try {
            return JSONB.valueOf(Json.mapper().writeValueAsString(plan));
        } catch (IOException e) {
            throw new IllegalStateException("cannot write the plan as JSON", e);
        }
    }

    private static PlanJson parse(JSONB plan) {
        if (plan == null) throw new IllegalStateException("the plan holds no plan.json");
        try {
            return Json.mapper().readValue(plan.data(), PlanJson.class);
        } catch (IOException e) {
            throw new IllegalStateException("the stored plan cannot be read: " + e.getMessage(), e);
        }
    }

    private static String architecture(Path file) {
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            String s = Files.readString(file);
            return s.length() > MAX_ARCHITECTURE ? s.substring(0, MAX_ARCHITECTURE) : s;
        } catch (IOException e) {
            return null;
        }
    }

    private static String title(String s) {
        String t = oneLine(s);
        return t.length() > MAX_TITLE ? t.substring(0, MAX_TITLE - 1) + "…" : t;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    private static void deleteQuietly(Path p) {
        if (!Files.exists(p)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path f : walk.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(f);
        } catch (IOException e) {
            log.warn("could not remove {}: {}", p, e.getMessage());
        }
    }
}
