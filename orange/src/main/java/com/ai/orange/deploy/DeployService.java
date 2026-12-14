package com.ai.orange.deploy;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionResolver;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.inbox.InboxDecisions;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoKey;
import com.ai.orange.routing.RiskPaths;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.worktree.GitException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * orange deploys itself (R7 spec §5.1–§5.3): every new head of the self-deploy project's base branch on
 * GitHub becomes a {@code deploys} row, which {@link DeployApproval}'s rule approves or holds for the user's
 * tap on one urgent {@code deploy_approval} item. A newer head supersedes a deploy that still waits, and asks
 * again with every reason from the deployed head. Only one deploy is past {@code approved} at a time; the
 * steps after approval ({@link DeployStep}: verify, build, drain) take it on from there.
 *
 * <p>The self-deploy project is a project whose {@code self-deploy} convention is not {@code off}; its repo is
 * the project's first GitHub repo, its branch the project's base branch. Approving is the user's alone:
 * {@code InboxDecisions} never decides this item, and an answer orange gives itself is refused.
 *
 * <p>Turning {@code self-deploy} off stops every deploy of the project that is not yet in the supervisor's hands
 * ({@link #STOPPABLE}: up to {@code ready}): it ends {@code dropped}, its queued verify and build are cancelled
 * and its hold lifted, at the next sweep, at its next advance, or at once from {@code orange_set}. A running verify
 * or build finishes and its result is dropped (it no longer finds its deploy where it left it). A
 * {@code deploying} deploy is the supervisor's and goes on.
 */
@Service
public class DeployService implements AttentionResolver {

    /** Why an approved deploy waits while a failed rollback holds orange (R7 spec §5.6 step 6). */
    public static final String FAILED_ROLLBACK_WAIT = "waiting: a failed rollback holds orange until orange_resume";

    /** Why a deploy ended when its project's {@code self-deploy} was turned off. */
    public static final String OFF_NOTE = "self-deploy turned off";
    /** Why a deploy ended when {@code orange.deploy.enabled} is false. */
    public static final String DISABLED_NOTE = "orange.deploy disabled";
    /** Why a {@code ready} deploy ended at the user's resume. */
    public static final String RESUME_NOTE = "dropped by orange_resume";

    /**
     * The deploys orange can still stop: not yet in the supervisor's hands. {@code deploying} is root's, and the
     * statuses after it are over.
     */
    public static final Set<String> STOPPABLE = Set.of(Deploy.REQUESTED, Deploy.ASKING, Deploy.APPROVED,
            Deploy.VERIFYING, Deploy.BUILDING, Deploy.BUILT, Deploy.DRAINING, Deploy.READY);

    /** The most steps one {@link #advance} takes a deploy through. */
    static final int MAX_STEPS = 5;

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);

    private static final String APPROVAL_KEY = AttentionItem.DEPLOY_APPROVAL + ":";
    /** The most commits an item lists. */
    private static final int MAX_COMMITS = 30;
    private static final int MAX_TITLE = 200;
    private static final String LAPTOP_KEY = AttentionItem.DEPLOY_NEEDS_LAPTOP + ":";
    private static final String STUCK_KEY = AttentionItem.DEPLOY_STUCK + ":";
    /** What the supervisor never deploys: the VPS setup and the worker image go live from the laptop (D5). */
    private static final List<String> LAPTOP_PATHS = List.of("deploy/vps/", "orange/worker/");

    private final DeployRepository deploys;
    private final DeployProperties props;
    private final ProjectRepository projects;
    private final ProjectService projectService;
    private final WorkConventions work;
    private final Mirrors mirrors;
    private final RiskPaths riskPaths;
    private final AttentionService attention;
    private final AttentionRepository attentionItems;
    private final RunRepository runs;
    private final ObjectProvider<DeployStep> steps;
    private final DeployHold hold;
    private final TransactionTemplate tx;
    private final TransactionTemplate savepoint;

    public DeployService(DeployRepository deploys, DeployProperties props, ProjectRepository projects,
                         ProjectService projectService, WorkConventions work, Mirrors mirrors, RiskPaths riskPaths,
                         AttentionService attention, AttentionRepository attentionItems, RunRepository runs,
                         ObjectProvider<DeployStep> steps, DeployHold hold, PlatformTransactionManager txManager) {
        this.deploys = deploys;
        this.props = props;
        this.projects = projects;
        this.projectService = projectService;
        this.work = work;
        this.mirrors = mirrors;
        this.riskPaths = riskPaths;
        this.attention = attention;
        this.attentionItems = attentionItems;
        this.runs = runs;
        this.steps = steps;
        this.hold = hold;
        this.tx = new TransactionTemplate(txManager);
        this.savepoint = new TransactionTemplate(txManager);
        this.savepoint.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NESTED);
    }

    // ─────────────────────────── the sweep ───────────────────────────

    @Scheduled(fixedDelayString = "${orange.deploy.poll:2m}", initialDelayString = "${orange.deploy.poll:2m}")
    void tick() {
        if (!props.ticks()) return;
        sweep();
    }

    /**
     * Drops the deploys of projects whose {@code self-deploy} is off ({@link #stopOff}), fetches the base branch of
     * every self-deploy project and requests a deploy of a head that is new, then takes approved deploys on. Never
     * throws: one project's trouble is logged and the others go on.
     *
     * @return how many deploys it requested
     */
    public int sweep() {
        try {
            stopOff();
        } catch (RuntimeException e) {
            log.warn("deploy: could not drop the deploys of projects with self-deploy off: {}", e.toString());
        }
        int n = 0;
        for (Project p : projects.findAll()) {
            if (p.muted()) continue;
            try {
                if (DeployApproval.OFF.equals(work.selfDeploy(p.id()))) continue;
                if (check(p.id()).isPresent()) n++;
            } catch (RuntimeException e) {
                log.warn("deploy: could not look at the base of project {}: {}", p.name(), e.toString());
            }
        }
        for (Deploy d : deploys.inStatus(List.of(Deploy.APPROVED))) {
            try {
                advance(d.id());
            } catch (RuntimeException e) {
                log.warn("deploy {}: could not take it on: {}", d.id(), e.toString());
            }
        }
        return n;
    }

    /**
     * Fetches the project's base branch and requests a deploy of its head when that head is new: not the
     * deployed one and never requested before.
     *
     * @return the deploy it requested; empty when there is nothing new, or the project does not deploy itself
     */
    public Optional<Deploy> check(UUID projectId) {
        Project p = projects.findById(projectId).orElse(null);
        if (p == null || p.muted() || DeployApproval.OFF.equals(work.selfDeploy(projectId))) return Optional.empty();
        Target t = target(projectId).orElse(null);
        if (t == null) return Optional.empty();
        mirrors.fetch(t.key());
        String head = mirrors.branchHead(t.key(), t.branch()).orElse(null);
        if (head == null) {
            log.warn("deploy: {} has no branch {} on GitHub", t.key(), t.branch());
            return Optional.empty();
        }
        if (head.equals(deployedHead(projectId).orElse(null)) || deploys.hasHead(projectId, head)) {
            return Optional.empty();
        }
        return Optional.of(request(projectId, head));
    }

    /**
     * A deploy of {@code headSha} of the project's base branch (the mirror must have it): the rule approves it,
     * or it asks. A deploy of that head still open is returned as it is.
     *
     * @throws IllegalArgumentException when the project does not deploy itself, has no GitHub repo, or the head
     *                                  is the deployed one
     */
    public Deploy request(UUID projectId, String headSha) {
        String convention = work.selfDeploy(projectId);
        if (DeployApproval.OFF.equals(convention)) {
            throw new IllegalArgumentException("self-deploy is off for this project");
        }
        Target t = target(projectId)
                .orElseThrow(() -> new IllegalArgumentException("the project has no GitHub repo to deploy from"));
        String from = deployedHead(projectId).orElse(null);
        if (headSha.equals(from)) throw new IllegalArgumentException("that head is deployed already");

        Optional<List<String>> files = from == null ? Optional.empty() : mirrors.changedFiles(t.key(), from, headSha);
        Predicate<String> guard = f -> riskPaths.anyRisky(projectId, List.of(f));
        boolean hasGuards = !work.ownRiskPaths(projectId).isEmpty();
        DeployApproval.Decision decision = DeployApproval.decide(convention, files, guard, hasGuards);
        List<String> migrations = files.map(fs -> fs.stream().filter(DeployApproval::isMigration).toList())
                .orElse(List.of());
        List<String> guards = files.map(fs -> fs.stream().filter(f -> !DeployApproval.isMigration(f))
                .filter(guard).toList()).orElse(List.of());
        boolean hasMigration = files.isEmpty() || !migrations.isEmpty();

        return tx.execute(s -> {
            deploys.lockAll();
            Optional<Deploy> same = deploys.inStatus(projectId, openStatuses()).stream()
                    .filter(d -> headSha.equals(d.headSha())).findFirst();
            if (same.isPresent()) return same.get();
            for (Deploy waiting : deploys.inStatus(projectId, Deploy.WAITING)) {
                String why = "superseded by " + DeployText.shortSha(headSha);
                deploys.move(waiting.id(), waiting.status(), Deploy.SUPERSEDED, why);
                attention.resolveByKey(APPROVAL_KEY + waiting.id(), InboxDecisions.ORANGE, why);
                log.info("deploy {}: {}", waiting.id(), why);
            }
            String name = projects.findById(projectId).map(Project::name).orElse("orange");
            List<String> laptopFiles = files.map(fs -> fs.stream().filter(DeployService::needsLaptop).toList())
                    .orElse(List.of());
            if (!laptopFiles.isEmpty()) {
                attention.raise(AttentionItem.DEPLOY_NEEDS_LAPTOP, LAPTOP_KEY + headSha, AttentionItem.NORMAL,
                        projectId, null, clip(DeployText.laptopTitle(name, headSha)),
                        DeployText.laptopBody(name, headSha, laptopFiles));
            }
            if (decision.outcome() == DeployApproval.Outcome.DEPLOY) {
                Deploy d = deploys.insert(projectId, headSha, from, Deploy.APPROVED, decision.reason(), hasMigration,
                        Deploy.BY_RULE);
                log.info("deploy {}: {} approved by the rule ({})", d.id(), DeployText.shortSha(headSha),
                        decision.reason());
                advance(d.id());
                return deploys.findById(d.id()).orElseThrow();
            }
            Deploy d = deploys.insert(projectId, headSha, from, Deploy.ASKING, decision.reason(), hasMigration, null);
            DeployText.Facts facts = new DeployText.Facts(name, t.branch(), headSha, from,
                    reasons(normalized(convention), files, migrations, guards, hasGuards), migrations, guards,
                    mirrors.subjects(t.key(), from, headSha, MAX_COMMITS));
            AttentionItem item = attention.raise(AttentionItem.DEPLOY_APPROVAL, APPROVAL_KEY + d.id(),
                    AttentionItem.URGENT, projectId, null, clip(DeployText.title(facts)), DeployText.body(facts));
            deploys.setAttention(d.id(), item.id());
            log.info("deploy {}: {} asks ({})", d.id(), DeployText.shortSha(headSha), decision.reason());
            return deploys.findById(d.id()).orElseThrow();
        });
    }

    /**
     * What runs in production for the project: the newest {@code healthy} or {@code laptop} row, else the head
     * in {@code orange.deploy.deployed-file}; empty when neither says.
     */
    public Optional<String> deployedHead(UUID projectId) {
        Optional<String> row = deploys.deployed(projectId).map(Deploy::headSha);
        if (row.isPresent()) return row;
        return deployedFile().map(FileHead::head);
    }

    /** The head in {@code orange.deploy.deployed-file} and when the file was written; empty when it holds none. */
    private Optional<FileHead> deployedFile() {
        Path file = Path.of(props.deployedFile());
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            String text = Files.readString(file).strip();
            String head = text.isEmpty() ? "" : text.split("\\s+")[0];
            if (head.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
                OffsetDateTime at = null;
                try {
                    at = Files.getLastModifiedTime(file).toInstant().atOffset(ZoneOffset.UTC);
                } catch (IOException e) {
                    log.debug("deploy: no time for {}: {}", file, e.toString());
                }
                return Optional.of(new FileHead(head, at));
            }
            log.warn("deploy: {} does not hold a commit", file);
        } catch (IOException e) {
            log.warn("deploy: could not read {}: {}", file, e.toString());
        }
        return Optional.empty();
    }

    private record FileHead(String head, OffsetDateTime at) {}

    // ─────────────────────────── what the user sees ───────────────────────────

    /** The most deploys under way {@link #facts} names. */
    static final int MAX_OPEN = 3;

    /**
     * orange's deploys for the status and the brief (R7 spec §5.7): what runs and since when (of the self-deploy
     * project, else the newest deployed row of any, else the DEPLOYED file), the deploys waiting or under way, and
     * the newest failure since the deployed one. Read in the caller's transaction.
     *
     * @return empty when there is nothing to tell: no deploy, and no DEPLOYED file
     */
    public Optional<DeployFacts> facts() {
        UUID self = selfDeployProjects().stream().findFirst().map(Project::id).orElse(null);
        Deploy row = (self != null ? deploys.deployed(self) : deploys.deployed()).orElse(null);
        OffsetDateTime since = row == null ? null : row.deployedAt() != null ? row.deployedAt() : row.createdAt();
        DeployFacts.Line deployed = row != null ? line(row, since)
                : deployedFile().map(f -> new DeployFacts.Line(null, f.head(), DeployFacts.FILE, null, null,
                        f.at() == null ? null : f.at().toString())).orElse(null);
        List<DeployFacts.Line> open = deploys.inStatus(openStatuses()).stream()
                .sorted(Comparator.comparingInt(DeployService::rank)
                        .thenComparing(Deploy::createdAt, Comparator.reverseOrder()))
                .limit(MAX_OPEN).map(d -> line(d, d.updatedAt())).toList();
        DeployFacts.Line failed = deploys.newestIn(Deploy.FAILED)
                .filter(f -> since == null || f.updatedAt().isAfter(since))
                .map(f -> line(f, f.updatedAt())).orElse(null);
        if (deployed == null && open.isEmpty() && failed == null) return Optional.empty();
        return Optional.of(new DeployFacts(deployed, open, failed));
    }

    /** The one in flight first, then approved deploys, then those that wait for a decision. */
    private static int rank(Deploy d) {
        if (Deploy.IN_FLIGHT.contains(d.status())) return 0;
        return Deploy.APPROVED.equals(d.status()) ? 1 : 2;
    }

    private static DeployFacts.Line line(Deploy d, OffsetDateTime at) {
        String note = d.note() == null ? null : oneLine(d.note());
        return new DeployFacts.Line(d.id().toString(), d.headSha(), d.status(), d.reason(),
                note == null || note.isEmpty() ? null : note, at == null ? null : at.toString());
    }

    /** Every deploy, newest first: what {@code orange_deploys} lists. */
    public List<Deploy> latest(int limit) {
        return deploys.latest(limit);
    }

    /** The projects that deploy themselves: not muted, {@code self-deploy} not {@code off}; by name. */
    public List<Project> selfDeployProjects() {
        return projects.findAll().stream().filter(p -> !p.muted())
                .filter(p -> !DeployApproval.OFF.equals(work.selfDeploy(p.id())))
                .sorted(Comparator.comparing(Project::name)).toList();
    }

    /**
     * What {@code orange_deploy_now} asks for: a deploy of the self-deploy project's base head on GitHub now,
     * through the same rule as every head ({@link #request}): it deploys, or it asks with one item. It never
     * approves anything itself.
     *
     * @return the project, its base head and the deploy of it; no deploy when that head is the deployed one
     * @throws IllegalArgumentException when no project, or more than one, deploys itself; when the project has no
     *                                  GitHub repo, or GitHub lacks its base branch
     */
    public Now deployNow() {
        if (!props.enabled()) {
            throw new IllegalArgumentException("orange.deploy.enabled is false on this host: orange deploys nothing "
                    + "(set ORANGE_DEPLOY_ENABLED=true and restart orange to deploy again)");
        }
        List<Project> self = selfDeployProjects();
        if (self.isEmpty()) {
            throw new IllegalArgumentException("no project deploys itself: self-deploy is off for every project. "
                    + "The user turns it on for orange's own project with orange_set key=self-deploy value=auto "
                    + "(or ask)");
        }
        if (self.size() > 1) {
            throw new IllegalArgumentException("more than one project deploys itself ("
                    + String.join(", ", self.stream().map(Project::name).toList())
                    + "): only orange's own project should have self-deploy on");
        }
        Project p = self.getFirst();
        Target t = target(p.id()).orElseThrow(() -> new IllegalArgumentException(
                "project " + p.name() + " has no GitHub repo to deploy from"));
        try {
            mirrors.fetch(t.key());
        } catch (GitException e) {
            throw new IllegalArgumentException("could not fetch " + t.key() + " from GitHub (" + oneLine(e.getMessage())
                    + "); try again later", e);
        }
        String head = mirrors.branchHead(t.key(), t.branch()).orElseThrow(() -> new IllegalArgumentException(
                t.key() + " has no branch " + t.branch() + " on GitHub"));
        if (head.equals(deployedHead(p.id()).orElse(null))) return new Now(p.name(), t.branch(), head, null);
        return new Now(p.name(), t.branch(), head, request(p.id(), head));
    }

    /** What {@link #deployNow} found: the project, its base branch and head, and the deploy; null when deployed. */
    public record Now(String project, String branch, String head, Deploy deploy) {}

    /**
     * Takes a deploy on through its steps ({@link DeployStep}), in the caller's transaction or one of its own: each
     * status a step returns is taken on by its own step at once (a head with evidence goes from {@code approved}
     * through {@code building} to its build being queued), at most {@value #MAX_STEPS} steps per call. An
     * {@code approved} deploy waits while another one is past {@code approved}; a status no step takes on stays.
     *
     * @return the deploy as it is afterwards; empty when there is no such deploy
     */
    public Optional<Deploy> advance(UUID deployId) {
        return tx.execute(s -> {
            deploys.lockAll();
            Deploy first = deploys.lock(deployId).orElse(null);
            if (first == null) return Optional.<Deploy>empty();
            if (turnedOff(first)) {
                end(first.id(), OFF_NOTE, STOPPABLE);
                return deploys.findById(first.id());
            }
            if (Deploy.APPROVED.equals(first.status())) {
                String stale = stale(first);
                if (stale != null) {
                    deploys.move(first.id(), Deploy.APPROVED, Deploy.SUPERSEDED, stale);
                    log.info("deploy {}: {}", first.id(), stale);
                    return deploys.findById(first.id());
                }
                if (hold.failedRollback().isPresent()) {
                    if (!FAILED_ROLLBACK_WAIT.equals(first.note())) deploys.note(first.id(), FAILED_ROLLBACK_WAIT);
                    log.info("deploy {}: {}", first.id(), FAILED_ROLLBACK_WAIT);
                    return deploys.findById(first.id());
                }
                if (FAILED_ROLLBACK_WAIT.equals(first.note())) deploys.note(first.id(), null);
                if (!deploys.inStatus(Deploy.IN_FLIGHT).isEmpty()) {
                    log.info("deploy {}: waits for the deploy in flight", first.id());
                    return Optional.of(first);
                }
            }
            Deploy d = first;
            for (int i = 0; i < MAX_STEPS; i++) {
                if (i > 0 && turnedOff(d)) {
                    end(d.id(), OFF_NOTE, STOPPABLE);
                    break;
                }
                Deploy at = d;
                DeployStep step = steps.orderedStream().filter(st -> at.status().equals(st.from())).findFirst()
                        .orElse(null);
                if (step == null) break;
                Optional<String> next;
                try {
                    // In a savepoint: a step that fails rolls back only its own writes, never the approval around it.
                    next = savepoint.execute(x -> step.start(at));
                } catch (RuntimeException e) {
                    String failed = step.failedStatus();
                    String note = "could not start the step after " + at.status() + ": " + oneLine(e.getMessage());
                    log.error("deploy {}: {}", at.id(), note, e);
                    if (failed != null) deploys.move(at.id(), at.status(), failed, note);
                    else deploys.note(at.id(), note);
                    break;
                }
                if (next.isEmpty() || next.get().equals(at.status())) break;
                deploys.move(at.id(), at.status(), next.get());
                log.info("deploy {}: {} → {}", at.id(), at.status(), next.get());
                if (!step.chains()) break;
                d = deploys.findById(at.id()).orElseThrow();
            }
            return deploys.findById(first.id());
        });
    }

    // ─────────────────────────── the item ───────────────────────────

    @Override
    public Set<String> kinds() {
        return Set.of(AttentionItem.DEPLOY_APPROVAL);
    }

    /**
     * The user's answer to a {@code deploy_approval} item, in {@link AttentionService#resolve}'s transaction:
     * approve ({@link PlanService#approves}) approves the deploy and takes it on; {@code drop} or {@code no}
     * drops it; any other text drops it with the text as its note. A deploy that no longer asks is left as it is.
     *
     * @throws IllegalArgumentException for a blank answer, or an answer orange gives itself: only the user
     *                                  answers a deploy
     */
    @Override
    public void onResolve(AttentionItem item, String answer) {
        if (!AttentionItem.DEPLOY_APPROVAL.equals(item.kind())) return;
        if (InboxDecisions.ORANGE.equals(item.resolvedBy())) {
            throw new IllegalArgumentException("only the user answers a deploy approval");
        }
        UUID deployId = deployOf(item);
        if (deployId == null) return;
        deploys.lockAll();
        Deploy d = deploys.lock(deployId).orElse(null);
        if (d == null || !Deploy.ASKING.equals(d.status())) return;
        String a = answer == null ? "" : answer.strip();
        if (PlanService.approves(a)) {
            if (!props.enabled()) {
                throw new IllegalArgumentException("orange.deploy.enabled is false on this host, so nothing deploys: "
                        + "answer drop to leave this one");
            }
            if (turnedOff(d)) {
                throw new IllegalArgumentException("self-deploy is off for this project, so nothing deploys: the "
                        + "user turns it on (orange_set key=self-deploy value=auto or ask) and then asks again with "
                        + "orange_deploy_now; answer drop to leave this one");
            }
            deploys.approve(d.id(), Deploy.ASKING, Deploy.BY_ITEM);
            log.info("deploy {}: approved by {}", d.id(), item.resolvedBy());
            advance(d.id());
            return;
        }
        switch (PlanService.normalized(a)) {
            case "drop", "no" -> {
                deploys.move(d.id(), Deploy.ASKING, Deploy.DROPPED);
                log.info("deploy {}: dropped by {}", d.id(), item.resolvedBy());
            }
            case "" -> throw new IllegalArgumentException("answer approve, drop, or a note to drop it with");
            default -> {
                deploys.move(d.id(), Deploy.ASKING, Deploy.DROPPED, a);
                log.info("deploy {}: dropped by {} with a note", d.id(), item.resolvedBy());
            }
        }
    }

    // ─────────────────────────── stopping ───────────────────────────

    /**
     * Ends the deploy {@code dropped} with {@code note} when it is in one of {@code from} (a status-guarded move,
     * so a {@code ready} one the supervisor claimed at the same time stays the supervisor's): its approval item is
     * resolved, its queued verify and build cancelled (a running one finishes and its result is dropped) and its
     * hold lifted. In the caller's transaction or one of its own.
     *
     * @return whether it ended it
     */
    public boolean end(UUID deployId, String note, Set<String> from) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            deploys.lockAll();
            Deploy d = deploys.lock(deployId).orElse(null);
            if (d == null || !from.contains(d.status())) return false;
            if (!deploys.move(d.id(), d.status(), Deploy.DROPPED, note)) return false;
            attention.resolveByKey(APPROVAL_KEY + d.id(), InboxDecisions.ORANGE, note);
            attention.resolveByKey(STUCK_KEY + d.id(), InboxDecisions.ORANGE, note);
            runs.cancelQueuedDetached(RunKind.VERIFY, DeployEvidence.INPUT_KEY, d.id());
            runs.cancelQueuedDetached(RunKind.DEPLOY_BUILD, DeployBuilder.INPUT_KEY, d.id());
            hold.clear(d.id());
            log.info("deploy {}: {} → dropped ({})", d.id(), d.status(), note);
            return true;
        }));
    }

    /**
     * Drops every deploy not yet in the supervisor's hands ({@link #STOPPABLE}) of a project whose
     * {@code self-deploy} is off (R7 spec §5.1: nothing deploys).
     *
     * @return the deploys it dropped
     */
    public List<Deploy> stopOff() {
        List<Deploy> out = new ArrayList<>();
        for (Deploy d : deploys.inStatus(STOPPABLE)) {
            if (turnedOff(d) && end(d.id(), OFF_NOTE, STOPPABLE)) out.add(d);
        }
        return out;
    }

    /**
     * As {@link #stopOff}, for one project: what {@code orange_set self-deploy off} does at once.
     *
     * @return the deploys it dropped and those still deploying; null when the project's {@code self-deploy} is not off
     */
    public Stopped stopOffNow(UUID projectId) {
        if (!DeployApproval.OFF.equals(work.selfDeploy(projectId))) return null;
        List<Deploy> out = new ArrayList<>();
        for (Deploy d : deploys.inStatus(projectId, STOPPABLE)) {
            if (end(d.id(), OFF_NOTE, STOPPABLE)) out.add(d);
        }
        return new Stopped(out, deploys.inStatus(projectId, List.of(Deploy.DEPLOYING)));
    }

    /** What turning {@code self-deploy} off did: the deploys it dropped, and the one it cannot stop. */
    public record Stopped(List<Deploy> dropped, List<Deploy> deploying) {

        /** The words for {@code orange_set}'s answer; null when there is nothing to say. */
        public String words() {
            List<String> parts = new ArrayList<>();
            if (!dropped.isEmpty()) {
                parts.add("dropped " + dropped.size() + (dropped.size() == 1 ? " deploy" : " deploys")
                        + " not yet with the supervisor: " + String.join(", ", dropped.stream()
                        .map(d -> DeployText.shortSha(d.headSha()) + " (" + d.status() + ")").toList()));
            }
            for (Deploy d : deploying) {
                parts.add("deploy " + DeployText.shortSha(d.headSha()) + " is deploying and cannot be stopped: the "
                        + "supervisor owns it until it is healthy or rolled back");
            }
            return parts.isEmpty() ? null : String.join("; ", parts);
        }
    }

    /** Drops every deploy not yet in the supervisor's hands, of any project ({@code orange.deploy.enabled} false). */
    public List<Deploy> stopAll(String note) {
        List<Deploy> out = new ArrayList<>();
        for (Deploy d : deploys.inStatus(STOPPABLE)) {
            if (end(d.id(), note, STOPPABLE)) out.add(d);
        }
        return out;
    }

    /**
     * The user's resume: a {@code ready} deploy the supervisor has not taken for {@code orange.deploy.ready-stuck-after}
     * ends {@code dropped} ("dropped by orange_resume") and its hold is lifted, so orange goes on without the
     * supervisor; a deploy ready for less is left for the supervisor's next tick. A {@code deploying} one is the
     * supervisor's and is not touched.
     *
     * @return what it did: the deploys it dropped and those still deploying
     */
    public Resumed resume() {
        List<Deploy> dropped = new ArrayList<>();
        OffsetDateTime stuckSince = OffsetDateTime.now().minus(props.readyStuckAfter());
        for (Deploy d : deploys.inStatus(List.of(Deploy.READY))) {
            if (d.updatedAt().isAfter(stuckSince)) continue;
            if (end(d.id(), RESUME_NOTE, Set.of(Deploy.READY))) dropped.add(d);
        }
        return new Resumed(dropped, deploys.inStatus(List.of(Deploy.DEPLOYING)));
    }

    /** What {@link #resume} did: the {@code ready} deploys it dropped, and those it left {@code deploying}. */
    public record Resumed(List<Deploy> dropped, List<Deploy> deploying) {

        /** The words for the resume's answer; null when there is nothing to say. */
        public String words() {
            List<String> parts = new ArrayList<>();
            for (Deploy d : dropped) {
                parts.add("deploy " + DeployText.shortSha(d.headSha()) + " was ready and is dropped; its hold is lifted");
            }
            for (Deploy d : deploying) {
                parts.add("deploy " + DeployText.shortSha(d.headSha()) + " is deploying: orange_resume does not touch "
                        + "it; the supervisor owns it until it is healthy or rolled back");
            }
            return parts.isEmpty() ? null : String.join("; ", parts);
        }
    }

    /**
     * Files one urgent {@code deploy_stuck} item for a deploy {@code ready} longer than
     * {@code orange.deploy.ready-stuck-after} or {@code deploying} longer than
     * {@code orange.deploy.deploying-stuck-after}: nothing new starts while it holds orange, and only the
     * supervisor moves it on. Resolves those items of deploys that have moved on since. Called by the drain's sweep.
     *
     * @return how many deploys are stuck now
     */
    public int checkStuck() {
        OffsetDateTime now = OffsetDateTime.now();
        int n = 0;
        Set<UUID> stuck = new java.util.HashSet<>();
        for (Deploy d : deploys.inStatus(List.of(Deploy.READY, Deploy.DEPLOYING))) {
            boolean ready = Deploy.READY.equals(d.status());
            Duration limit = ready ? props.readyStuckAfter() : props.deployingStuckAfter();
            Duration waited = Duration.between(d.updatedAt(), now);
            if (waited.compareTo(limit) < 0) continue;
            n++;
            stuck.add(d.id());
            String name = d.projectId() == null ? "orange"
                    : projects.findById(d.projectId()).map(Project::name).orElse("orange");
            attention.raise(AttentionItem.DEPLOY_STUCK, STUCK_KEY + d.id(), AttentionItem.URGENT, d.projectId(), null,
                    clip(DeployText.stuckTitle(name, d.headSha(), d.status(), waited)),
                    DeployText.stuckBody(name, d.headSha(), d.status(), waited));
        }
        for (AttentionItem item : attentionItems.findUnresolved(List.of(AttentionItem.DEPLOY_STUCK))) {
            UUID id = idOf(item.dedupeKey(), STUCK_KEY);
            if (id != null && !stuck.contains(id)) {
                attention.resolveByKey(item.dedupeKey(), InboxDecisions.ORANGE, "the deploy has moved on");
            }
        }
        return n;
    }

    /** The deploy's project has {@code self-deploy} off (a laptop row has no project and is never stopped). */
    private boolean turnedOff(Deploy d) {
        return d.projectId() != null && STOPPABLE.contains(d.status())
                && DeployApproval.OFF.equals(work.selfDeploy(d.projectId()));
    }

    // ─────────────────────────── helpers ───────────────────────────

    /**
     * Why an approved deploy is no longer worth starting, or null: its head is the deployed one or behind it (a
     * later deploy, a laptop one say, already holds it), or a newer approved deploy of the project will deploy
     * past it.
     */
    private String stale(Deploy d) {
        if (d.projectId() == null) return null;
        String deployed = deployedHead(d.projectId()).orElse(null);
        if (deployed != null) {
            if (deployed.equals(d.headSha())) return "its head is deployed already";
            Target t = target(d.projectId()).orElse(null);
            if (t != null && mirrors.isAncestor(t.key(), d.headSha(), deployed)) {
                return "the deployed head " + DeployText.shortSha(deployed) + " already holds it";
            }
        }
        return deploys.inStatus(d.projectId(), List.of(Deploy.APPROVED)).stream()
                .filter(o -> !o.id().equals(d.id()) && newer(o, d)).findFirst()
                .map(o -> "superseded by the newer approved " + DeployText.shortSha(o.headSha())).orElse(null);
    }

    private static boolean newer(Deploy a, Deploy b) {
        int c = a.createdAt().compareTo(b.createdAt());
        return c != 0 ? c > 0 : a.id().compareTo(b.id()) > 0;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() > 300 ? t.substring(0, 299) + "…" : t;
    }

    /** The repo and branch a self-deploy project deploys from. */
    private record Target(RepoKey key, String branch) {}

    /** The project's first GitHub repo and its base branch, as {@code RepoTaskBases} finds it. */
    private Optional<Target> target(UUID projectId) {
        List<Repo> repos = projectService.githubRepos(projectId);
        if (repos.isEmpty()) return Optional.empty();
        Repo repo = repos.getFirst();
        String branch = work.baseBranch(projectId, null)
                .or(() -> Optional.ofNullable(repo.defaultBranch()).filter(b -> !b.isBlank()))
                .or(() -> mirrors.defaultBranch(repo.key()))
                .orElse("main");
        return Optional.of(new Target(repo.key(), branch));
    }

    /**
     * Every reason that applies to the diff from the deployed head, in the rule's order: what a newer head
     * that supersedes a waiting one asks with.
     */
    static Set<String> reasons(String convention, Optional<List<String>> files, List<String> migrations,
                               List<String> guards, boolean hasGuards) {
        Set<String> out = new LinkedHashSet<>();
        if (files.isEmpty()) out.add("unknown_base");
        if (!migrations.isEmpty()) out.add("migration");
        if (!guards.isEmpty()) out.add("guard");
        if ("ask".equals(convention)) out.add("ask");
        if (!hasGuards && DeployApproval.AUTO.equals(convention)) out.add(DeployText.NO_RISK_PATHS);
        if (out.isEmpty()) out.add("auto");
        return out;
    }

    private static String normalized(String convention) {
        return convention == null ? DeployApproval.OFF : convention.strip().toLowerCase(java.util.Locale.ROOT);
    }

    /** Whether a changed path goes live only through {@code deploy/deploy.sh} (R7 spec D5). */
    static boolean needsLaptop(String path) {
        return path != null && LAPTOP_PATHS.stream().anyMatch(path::startsWith);
    }

    private static Set<String> openStatuses() {
        Set<String> open = new LinkedHashSet<>(Deploy.WAITING);
        open.add(Deploy.APPROVED);
        open.addAll(Deploy.IN_FLIGHT);
        return open;
    }

    private static UUID deployOf(AttentionItem item) {
        return idOf(item.dedupeKey(), APPROVAL_KEY);
    }

    private static UUID idOf(String key, String prefix) {
        if (key == null || !key.startsWith(prefix)) return null;
        try {
            return UUID.fromString(key.substring(prefix.length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String clip(String s) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() > MAX_TITLE ? t.substring(0, MAX_TITLE - 1) + "…" : t;
    }
}
