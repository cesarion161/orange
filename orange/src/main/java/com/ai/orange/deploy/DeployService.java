package com.ai.orange.deploy;

import com.ai.orange.attention.AttentionItem;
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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 */
@Service
public class DeployService implements AttentionResolver {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);

    private static final String APPROVAL_KEY = AttentionItem.DEPLOY_APPROVAL + ":";
    /** The most commits an item lists. */
    private static final int MAX_COMMITS = 30;
    private static final int MAX_TITLE = 200;

    private final DeployRepository deploys;
    private final DeployProperties props;
    private final ProjectRepository projects;
    private final ProjectService projectService;
    private final WorkConventions work;
    private final Mirrors mirrors;
    private final RiskPaths riskPaths;
    private final AttentionService attention;
    private final ObjectProvider<DeployStep> steps;
    private final TransactionTemplate tx;

    public DeployService(DeployRepository deploys, DeployProperties props, ProjectRepository projects,
                         ProjectService projectService, WorkConventions work, Mirrors mirrors, RiskPaths riskPaths,
                         AttentionService attention, ObjectProvider<DeployStep> steps,
                         PlatformTransactionManager txManager) {
        this.deploys = deploys;
        this.props = props;
        this.projects = projects;
        this.projectService = projectService;
        this.work = work;
        this.mirrors = mirrors;
        this.riskPaths = riskPaths;
        this.attention = attention;
        this.steps = steps;
        this.tx = new TransactionTemplate(txManager);
    }

    // ─────────────────────────── the sweep ───────────────────────────

    @Scheduled(fixedDelayString = "${orange.deploy.poll:2m}", initialDelayString = "${orange.deploy.poll:2m}")
    void tick() {
        if (!props.enabled()) return;
        sweep();
    }

    /**
     * Fetches the base branch of every self-deploy project and requests a deploy of a head that is new, then
     * takes approved deploys on. Never throws: one project's trouble is logged and the others go on.
     *
     * @return how many deploys it requested
     */
    public int sweep() {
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
        DeployApproval.Decision decision = DeployApproval.decide(convention, files, guard);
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
            if (decision.outcome() == DeployApproval.Outcome.DEPLOY) {
                Deploy d = deploys.insert(projectId, headSha, from, Deploy.APPROVED, decision.reason(), hasMigration,
                        Deploy.BY_RULE);
                log.info("deploy {}: {} approved by the rule ({})", d.id(), DeployText.shortSha(headSha),
                        decision.reason());
                advance(d.id());
                return deploys.findById(d.id()).orElseThrow();
            }
            Deploy d = deploys.insert(projectId, headSha, from, Deploy.ASKING, decision.reason(), hasMigration, null);
            String name = projects.findById(projectId).map(Project::name).orElse("orange");
            DeployText.Facts facts = new DeployText.Facts(name, t.branch(), headSha, from,
                    reasons(convention, files, migrations, guards), migrations, guards,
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
        Path file = Path.of(props.deployedFile());
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            String text = Files.readString(file).strip();
            String head = text.isEmpty() ? "" : text.split("\\s+")[0];
            if (head.matches("[0-9a-f]{7,64}")) return Optional.of(head);
            log.warn("deploy: {} does not hold a commit", file);
        } catch (IOException e) {
            log.warn("deploy: could not read {}: {}", file, e.toString());
        }
        return Optional.empty();
    }

    /**
     * Takes a deploy on to its next step ({@link DeployStep}), in the caller's transaction or one of its own. An
     * {@code approved} deploy waits while another one is past {@code approved}; a status no step takes on stays.
     *
     * @return the deploy as it is afterwards; empty when there is no such deploy
     */
    public Optional<Deploy> advance(UUID deployId) {
        return tx.execute(s -> {
            deploys.lockAll();
            Deploy d = deploys.lock(deployId).orElse(null);
            if (d == null) return Optional.<Deploy>empty();
            if (Deploy.APPROVED.equals(d.status()) && !deploys.inStatus(Deploy.IN_FLIGHT).isEmpty()) {
                log.info("deploy {}: waits for the deploy in flight", d.id());
                return Optional.of(d);
            }
            DeployStep step = steps.orderedStream().filter(st -> d.status().equals(st.from())).findFirst().orElse(null);
            if (step == null) return Optional.of(d);
            step.start(d).ifPresent(next -> {
                deploys.move(d.id(), d.status(), next);
                log.info("deploy {}: {} → {}", d.id(), d.status(), next);
            });
            return deploys.findById(d.id());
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

    // ─────────────────────────── helpers ───────────────────────────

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
                               List<String> guards) {
        Set<String> out = new LinkedHashSet<>();
        if (files.isEmpty()) out.add("unknown_base");
        if (!migrations.isEmpty()) out.add("migration");
        if (!guards.isEmpty()) out.add("guard");
        if ("ask".equals(convention)) out.add("ask");
        if (out.isEmpty()) out.add("auto");
        return out;
    }

    private static Set<String> openStatuses() {
        Set<String> open = new LinkedHashSet<>(Deploy.WAITING);
        open.add(Deploy.APPROVED);
        open.addAll(Deploy.IN_FLIGHT);
        return open;
    }

    private static UUID deployOf(AttentionItem item) {
        String key = item.dedupeKey();
        if (key == null || !key.startsWith(APPROVAL_KEY)) return null;
        try {
            return UUID.fromString(key.substring(APPROVAL_KEY.length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String clip(String s) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() > MAX_TITLE ? t.substring(0, MAX_TITLE - 1) + "…" : t;
    }
}
