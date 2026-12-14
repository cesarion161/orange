package com.ai.orange.evidence;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.images.ProjectImages;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.json.Json;
import com.ai.orange.listener.PgNotificationEvent;
import com.ai.orange.planner.PlanApproval;
import com.ai.orange.project.ConventionChanged;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectActivated;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.repo.Mirrors;
import com.ai.orange.repo.Repo;
import com.ai.orange.repo.RepoRepository;
import com.ai.orange.run.BaseCheckouts;
import com.ai.orange.run.EvidenceGap;
import com.ai.orange.run.EvidenceRunner;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunOutcome;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunWorkspaces;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SessionChecks;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.GitException;
import com.ai.orange.worktree.RepoUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jooq.JSONB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The evidence trial (inbox spec §5.2, user decision D1): a project with no evidence commands in force
 * gets the commands {@link EvidenceDetector} finds in its repo tried once on the head of
 * {@code origin/<base>} of its mirror, exactly as evidence runs in container mode: a clone under the
 * run's directory, each command in a container of its own. When all pass, orange puts them in force
 * itself, authored {@code orange}, records a decision and resolves the {@code evidence_missing} item.
 * When any fails, or the trial cannot run, nothing goes in force and the item is filed or updated
 * with what happened ({@link EvidenceAsk#trialFailed}); a run that only stopped (a restart, a lease
 * that ran out, a cancel) tells nothing, and the sweep tries the head again.
 *
 * <p>Only the detector's fixed table qualifies (orange's own strings, never text from the repo or a
 * model), only in container mode, one trial per project, repo, head and image (R5 spec §7.1: the
 * project's image of the variant its {@code evidence-docker} asks for, null for the default image), and
 * never for a project where the user dropped an evidence convention. While that image is not ready, no
 * trial starts; a change of the project's images ({@code image_changed}) or of its {@code worker-image} or
 * {@code evidence-docker} convention asks again, so a head that failed on one image is tried on the next.
 * A trial is an {@code evidence_trial} run that {@code EvidenceRunner} executes on a verify slot; it has
 * neither task nor session, and its {@code input} names the project, repo, head and base.
 *
 * <p>Started when a project becomes active ({@link ProjectActivated}), when a plan needs one (the
 * planner's caller asks {@link #request}), and by {@link #sweep} (called from the attention sweep,
 * {@code SessionSweeper}) when the base has moved since the last trial.
 */
@Component
public class EvidenceTrials {

    private static final Logger log = LoggerFactory.getLogger(EvidenceTrials.class);
    /** Ahead of task work: a plan may wait on it. */
    static final int PRIORITY = 50;
    static final String ROLE = "verify";
    /** Where a trial's head is kept in the mirror while it is cloned. */
    static final String REF_PREFIX = "refs/orange/trials/";
    /** A command's own limit, within the run's. */
    public static final Duration COMMAND_TIMEOUT = Duration.ofMinutes(20);

    /** What decides whether a project gets a trial, apart from its repo. */
    record Facts(boolean contained, String projectStatus, boolean inForce, boolean userDropped) {}

    private final ContainerRuntime containers;
    private final ProjectRepository projects;
    private final RepoRepository repos;
    private final Mirrors mirrors;
    private final WorkConventions work;
    private final SpaceService space;
    private final SpaceRepository spaceItems;
    private final AttentionService attention;
    private final AttentionRepository attentionItems;
    private final EvidenceAsk ask;
    private final EvidenceTrialRepository trials;
    private final RunRepository runs;
    private final RunWorkspaces workspaces;
    private final HarnessProperties harness;
    private final BaseCheckouts checkouts;
    private final ApplicationEventPublisher publisher;
    private final ProjectImages images;
    private final RunsProperties runsProps;
    private final TransactionTemplate tx;
    private final Duration recheck;
    /** When {@link #sweep} last looked at a project's base. */
    private final Map<UUID, Instant> looked = new ConcurrentHashMap<>();
    /**
     * Heads in which the detector found nothing, as {@code project/repo/head}: such a head is not cloned
     * again at every recheck. Kept in memory; a restart reads each one once more.
     */
    private final Set<String> nothingDetected = ConcurrentHashMap.newKeySet();
    /** How many times a head was cloned to detect commands; for tests. */
    private final java.util.concurrent.atomic.AtomicLong detections = new java.util.concurrent.atomic.AtomicLong();

    public EvidenceTrials(ContainerRuntime containers, ProjectRepository projects, RepoRepository repos,
                          Mirrors mirrors, WorkConventions work, SpaceService space, SpaceRepository spaceItems,
                          AttentionService attention, AttentionRepository attentionItems, EvidenceAsk ask,
                          EvidenceTrialRepository trials, RunRepository runs, RunWorkspaces workspaces,
                          HarnessProperties harness, ApplicationEventPublisher publisher,
                          PlatformTransactionManager txManager, BaseCheckouts checkouts, ProjectImages images,
                          RunsProperties runsProps, @Value("${orange.evidence.trial-recheck:10m}") Duration recheck) {
        this.images = images;
        this.runsProps = runsProps;
        this.containers = containers;
        this.projects = projects;
        this.repos = repos;
        this.mirrors = mirrors;
        this.work = work;
        this.space = space;
        this.spaceItems = spaceItems;
        this.attention = attention;
        this.attentionItems = attentionItems;
        this.ask = ask;
        this.trials = trials;
        this.runs = runs;
        this.workspaces = workspaces;
        this.harness = harness;
        this.checkouts = checkouts;
        this.publisher = publisher;
        this.tx = new TransactionTemplate(txManager);
        this.recheck = recheck;
    }

    // ─────────────────────────── the rules ───────────────────────────

    /** Why a project gets no trial; empty when it may have one. Pure. */
    static Optional<String> whyNot(Facts f) {
        if (!f.contained()) return Optional.of("trials run only in container mode");
        if (!Project.ACTIVE.equals(f.projectStatus())) return Optional.of("the project is " + f.projectStatus());
        if (f.inForce()) return Optional.of("evidence is in force");
        if (f.userDropped()) return Optional.of("the user dropped an evidence convention");
        return Optional.empty();
    }

    static String shortSha(String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(7, sha.length()));
    }

    private Facts facts(Project p) {
        return new Facts(containers.enabled(), p.status(), evidenceInForce(p.id()), userDropped(p.id()));
    }

    /**
     * Whether the project needs no trial for its evidence: its {@code done} asks for none, or commands
     * are set (a broken value is the user's to fix, not orange's to replace).
     */
    private boolean evidenceInForce(UUID projectId) {
        if (!work.done(projectId, null).contains(WorkConventions.EVIDENCE)) return true;
        try {
            return !work.evidence(projectId, null).isEmpty();
        } catch (IllegalArgumentException broken) {
            return true;
        }
    }

    /** Dropping the evidence convention is the user's choice: no trial until the user sets one again. */
    private boolean userDropped(UUID projectId) {
        return spaceItems.find(projectId, Set.of(SpaceItem.DROPPED)).stream()
                .anyMatch(i -> SpaceItem.CONVENTION.equals(i.kind()) && WorkConventions.EVIDENCE.equals(i.key())
                        && i.sessionId() == null && SpaceItem.USER.equals(i.authorKind()));
    }

    /** Whether the project's tests are in force, being tried, or missing (for the plan's decision). */
    public PlanApproval.Evidence state(UUID projectId) {
        if (evidenceInForce(projectId)) return PlanApproval.Evidence.IN_FORCE;
        if (trials.pending(projectId)) return PlanApproval.Evidence.TRIAL_PENDING;
        return PlanApproval.Evidence.NONE;
    }

    // ─────────────────────────── starting one ───────────────────────────

    /**
     * Queues a trial for the project when it is eligible: container mode, active, nothing in force, the
     * user never dropped evidence, the detector finds commands at {@code origin/<base>}'s head, and that
     * head has no trial on the image the project's evidence runs on now, or only one that could not run
     * ({@code unavailable}), which is tried again. Nothing while that image is not ready. Fetches the project's
     * mirror first. A head in which nothing was detected is remembered (in memory) and not cloned again.
     *
     * @return the queued run's id; empty when not eligible
     */
    public Optional<UUID> request(UUID projectId) {
        Project p = projects.findById(projectId).orElse(null);
        if (p == null) return Optional.empty();
        Optional<String> why = whyNot(facts(p));
        if (why.isPresent()) {
            log.debug("no evidence trial for {}: {}", p.name(), why.get());
            return Optional.empty();
        }
        if (trials.pending(projectId)) return Optional.empty();
        Optional<TrialImage> image = trialImage(projectId);
        if (image.isEmpty()) {
            log.debug("no evidence trial for {} yet: its image is not ready", p.name());
            return Optional.empty();
        }
        String tag = image.get().tag();
        Optional<BaseCheckouts.BaseHead> found = checkouts.head(projectId,
                reason -> log.info("no evidence trial for {}: {}", p.name(), reason));
        if (found.isEmpty()) return Optional.empty();
        BaseCheckouts.BaseHead baseHead = found.get();
        Repo repo = baseHead.repo();
        String base = baseHead.branch();
        String head = baseHead.sha();
        // A head is judged once: a trial that passed or failed is final. One that could not run (a restart,
        // a lease that ran out, Docker down) said nothing about the commands, and is tried again.
        Optional<EvidenceTrial> earlier = trials.findByHead(projectId, repo.id(), head, tag);
        if (earlier.isPresent() && !EvidenceTrial.UNAVAILABLE.equals(earlier.get().result())) return Optional.empty();
        String seen = projectId + "/" + repo.id() + "/" + head;
        if (nothingDetected.contains(seen)) return Optional.empty();
        List<String> detected = detect(baseHead);
        if (detected == null) return Optional.empty();
        if (detected.isEmpty()) {
            // Only a clean read is remembered: a clone that failed says nothing about the head.
            nothingDetected.add(seen);
            log.info("no evidence trial for {}: nothing detected at {}@{}", p.name(), base, shortSha(head));
            return Optional.empty();
        }
        UUID runId = tx.execute(s -> {
            projects.lock(projectId);
            // Again under the project's lock: a convention set or a trial queued meanwhile wins.
            Project now = projects.findById(projectId).orElse(null);
            if (now == null || whyNot(facts(now)).isPresent() || trials.pending(projectId)) return null;
            ObjectNode input = Json.mapper().createObjectNode().put("project_id", projectId.toString())
                    .put("repo_id", repo.id().toString()).put("head_sha", head).put("base", base);
            ArrayNode commands = input.putArray("commands");
            detected.forEach(commands::add);
            Run run = runs.queueDetached(RunKind.EVIDENCE_TRIAL, ROLE, PRIORITY, JSONB.valueOf(input.toString()));
            boolean started = earlier.isPresent()
                    ? trials.retry(earlier.get().id(), detected, run.id())
                    : trials.insert(projectId, repo.id(), head, detected, run.id(), tag).isPresent();
            if (!started) {
                s.setRollbackOnly();
                return null;
            }
            return run.id();
        });
        if (runId != null) {
            log.info("evidence trial for {}: {} on {}@{} in {} (run {})", p.name(), detected, base, shortSha(head),
                    tag == null ? "the default image" : tag, runId);
        }
        return Optional.ofNullable(runId);
    }

    /** The image a trial runs on: its tag, null for the default image. */
    record TrialImage(String tag) {}

    /**
     * The image the project's trials run on now: its ready image of the variant its evidence asks for (the
     * default image when it has none of {@code plain}); empty while the project waits for one, and always for
     * {@code docker} without a ready image (the default image has no Docker).
     */
    private Optional<TrialImage> trialImage(UUID projectId) {
        Variant v = images.verifyVariant(projectId);
        if (images.held(projectId, v)) return Optional.empty();
        Optional<String> tag = images.currentTag(projectId, v);
        if (v == Variant.DOCKER && tag.isEmpty()) return Optional.empty();
        return Optional.of(new TrialImage(tag.orElse(null)));
    }

    /** {@link EvidenceDetector} on a checkout of the base head that no container sees; null when it cannot be read. */
    private List<String> detect(BaseCheckouts.BaseHead head) {
        detections.incrementAndGet();
        try {
            return checkouts.read(head, "trial-detect", EvidenceDetector::detect);
        } catch (IOException | RuntimeException e) {
            log.warn("could not read {} to detect evidence commands: {}", head.ref(), e.toString());
            return null;
        }
    }

    /** How many heads were cloned to detect commands since start. */
    long detections() {
        return detections.get();
    }

    @EventListener
    void onActivated(ProjectActivated event) {
        if (!containers.enabled()) return;
        // A fetch and a clone: not in the thread that activated the project.
        Thread.ofVirtual().name("evidence-trial-" + event.projectId()).start(() -> {
            try {
                request(event.projectId());
            } catch (RuntimeException e) {
                log.warn("could not start an evidence trial for project {}: {}", event.projectId(), e.toString());
            }
        });
    }

    /** A project's image changed (built, failed, retired): a trial may wait for it, or may now run on another. */
    @EventListener
    void onNotification(PgNotificationEvent event) {
        if (!"image_changed".equals(event.channel()) || event.payload() == null) return;
        try {
            askAgain(UUID.fromString(event.payload().strip()));
        } catch (IllegalArgumentException e) {
            // not a project id
        }
    }

    /** The image the project's evidence runs on is the user's to change: its head is tried on the new one. */
    @EventListener
    void onConventionChanged(ConventionChanged event) {
        if (WorkConventions.WORKER_IMAGE.equals(event.key()) || WorkConventions.EVIDENCE_DOCKER.equals(event.key())) {
            askAgain(event.projectId());
        }
    }

    /** {@link #request}, off the thread that told: a fetch and a clone. Only with the run loop on. */
    private void askAgain(UUID projectId) {
        if (!containers.enabled() || !runsProps.loopEnabled()) return;
        Thread.ofVirtual().name("evidence-trial-" + projectId).start(() -> {
            try {
                request(projectId);
            } catch (RuntimeException e) {
                log.warn("could not start an evidence trial for project {}: {}", projectId, e.toString());
            }
        });
    }

    /**
     * Finishes trials whose run ended without them (as {@code unavailable}), then tries the bases that
     * moved: every active project is looked at, at most once per {@code orange.evidence.trial-recheck}.
     */
    public void sweep() {
        for (EvidenceTrialRepository.Ended e : trials.runningWithEndedRun()) {
            try {
                ended(e.trial(), EvidenceTrial.UNAVAILABLE, unavailable(e.runError()), e.runError(), false);
            } catch (RuntimeException ex) {
                log.warn("could not finish evidence trial {}: {}", e.trial().id(), ex.toString());
            }
        }
        if (!containers.enabled()) return;
        Instant now = Instant.now();
        for (Project p : projects.findAll()) {
            if (!Project.ACTIVE.equals(p.status())) continue;
            Instant last = looked.get(p.id());
            if (last != null && last.plus(recheck).isAfter(now)) continue;
            looked.put(p.id(), now);
            try {
                request(p.id());
            } catch (RuntimeException e) {
                log.warn("evidence trial for {}: {}", p.name(), e.toString());
            }
        }
    }

    // ─────────────────────────── running one ───────────────────────────

    /**
     * Runs the trial of {@code run} (called by the verify executor, which owns processes, containers,
     * the lease and the timeout): its head is cloned from the mirror under the run's directory and each
     * command runs there; the first failure ends it.
     *
     * @throws RepoUnavailableException when the repo's mirror or the head cannot be read
     */
    public RunOutcome.Verification check(Run run, SessionChecks.Commands commands, Duration kindTimeout,
                                         String image, boolean evidenceDocker) {
        long started = System.nanoTime();
        EvidenceTrial trial = trials.findByRun(run.id())
                .orElseThrow(() -> new IllegalStateException("run " + run.id() + " carries no evidence trial"));
        // The trial is keyed by the image it was requested for: run on another, its result would be recorded under the
        // wrong one. It ends unjudged (IMAGE_CHANGED) and the head is asked for again on the image of now.
        if (!java.util.Objects.equals(image, trial.imageTag()) || (evidenceDocker && image == null)) {
            log.info("evidence trial {}: requested for {}, but its run starts from {}: not run", trial.id(),
                    trial.imageTag() == null ? "the default image" : trial.imageTag(),
                    image == null ? "the default image" : image);
            commands.close();
            return new RunOutcome.Verification(true, false, List.of());
        }
        Repo repo = repos.findById(trial.repoId())
                .orElseThrow(() -> new RepoUnavailableException("the trial's repo is gone", null));
        Path mirror;
        try {
            mirror = mirrors.ensure(repo.key());
        } catch (GitException e) {
            throw new RepoUnavailableException("could not clone " + repo.key() + ": " + e.getMessage(), e);
        }
        if (Git.exitCode(mirror, Git.QUICK, "cat-file", "-e", trial.headSha() + "^{commit}") != 0) {
            throw new RepoUnavailableException(repo.key() + " has no commit " + trial.headSha(), null);
        }
        String ref = REF_PREFIX + trial.id();
        Path runDir = harness.runRoot().resolve(run.id().toString()).toAbsolutePath();
        Git.run(mirror, Git.QUICK, "update-ref", ref, trial.headSha());
        long deadlineNanos = started + deadline(kindTimeout, trial.commands().size()).toNanos();
        try {
            Path where;
            try {
                where = workspaces.cloneRef(mirror, ref, runDir);
            } catch (IOException e) {
                throw new IllegalStateException("could not clone " + trial.headSha() + " under " + runDir, e);
            }
            int n = 0;
            for (String command : trial.commands()) {
                n++;
                Duration budget = Duration.ofNanos(Math.max(0,
                        Math.min(COMMAND_TIMEOUT.toNanos(), deadlineNanos - System.nanoTime())));
                SessionChecks.Commands.Result r = commands.run(where, n, command, budget);
                if (r.exitCode() != 0) {
                    // Read before the clone goes; a command may have written it, but it only words a hint. Whether
                    // orange gives the hint is the gap's source, orange's own word: never read from the output.
                    boolean hint = !evidenceDocker && dockerHint(r.outputTail(), where).isPresent();
                    return new RunOutcome.Verification(false, false, List.of(new EvidenceGap(
                            hint ? NEEDS_DOCKER : "tests", command, r.exitCode(), r.outputTail())));
                }
            }
            return new RunOutcome.Verification(false, true, List.of());
        } finally {
            commands.close();
            workspaces.discard(run.id(), runDir);
            Git.exitCode(mirror, Git.QUICK, "update-ref", "-d", ref);
        }
    }

    /** How long a trial of {@code commands} commands may take: {@link EvidenceRunner#deadline}, each {@link #COMMAND_TIMEOUT}. */
    public static Duration deadline(Duration kindTimeout, int commands) {
        return EvidenceRunner.deadline(kindTimeout, Collections.nCopies(commands, COMMAND_TIMEOUT));
    }

    // ─────────────────────────── its end ───────────────────────────

    /** The trial run's post-run step: the trial's result, and what it does to the project. */
    public void after(Run run, RunResult result) {
        EvidenceTrial trial = trials.findByRun(run.id()).orElse(null);
        if (trial == null || !EvidenceTrial.RUNNING.equals(trial.result())) return;
        if (result.reason() == null && result.outcome() instanceof RunOutcome.Verification v && v.stale()) {
            // Its run started from another image than the trial was keyed by: nothing was run, the head is tried again.
            ended(trial, EvidenceTrial.UNAVAILABLE, unavailable(IMAGE_CHANGED), IMAGE_CHANGED, false);
            askAgain(trial.projectId());
        } else if (result.reason() == null && result.outcome() instanceof RunOutcome.Verification v) {
            if (v.passed()) {
                passed(trial, inputBase(run));
            } else {
                EvidenceGap gap = v.gaps().isEmpty() ? null : v.gaps().getFirst();
                ended(trial, EvidenceTrial.FAILED, failedTail(gap), null,
                        gap != null && NEEDS_DOCKER.equals(gap.source()));
            }
        } else {
            ended(trial, EvidenceTrial.UNAVAILABLE, unavailable(result.reason()), result.reason(), false);
        }
    }

    private void passed(EvidenceTrial trial, String base) {
        UUID projectId = trial.projectId();
        String where = (base == null ? "the base" : base) + "@" + shortSha(trial.headSha());
        String commands = String.join(", ", trial.commands());
        tx.executeWithoutResult(s -> {
            projects.lock(projectId);
            if (!trials.finish(trial.id(), trial.runId(), EvidenceTrial.PASSED, null)) {
                log.info("evidence trial {}: already finished; run {} is stale", trial.id(), trial.runId());
                return;
            }
            Project p = projects.findById(projectId).orElse(null);
            Optional<String> why = p == null ? Optional.of("the project is gone") : whyNot(facts(p));
            if (why.isPresent()) {
                log.info("evidence trial {} passed, but nothing goes in force: {}", trial.id(), why.get());
            } else {
                ArrayNode value = Json.mapper().createArrayNode();
                trial.commands().forEach(value::add);
                space.setConvention(projectId, null, WorkConventions.EVIDENCE, value, SpaceService.Author.ORANGE);
                // orange's own proposal of commands is answered: it is no longer waiting for an accept.
                for (SpaceItem i : spaceItems.find(projectId, Set.of(SpaceItem.PROPOSED))) {
                    if (SpaceItem.CONVENTION.equals(i.kind()) && WorkConventions.EVIDENCE.equals(i.key())
                            && i.sessionId() == null && SpaceItem.ORANGE.equals(i.authorKind())) {
                        space.drop(i.id());
                    }
                }
                space.add(projectId, SpaceItem.DECISION, "orange put the evidence commands it detected in force: "
                        + commands + ". They passed on " + where + " in a container (evidence trial "
                        + trial.id() + "); set your own with orange_set to change them",
                        SpaceService.Author.ORANGE, null, null, null);
                String resolution = "orange put in force: " + commands + ", which passed on " + where;
                for (AttentionItem item : attentionItems.findUnresolved(Set.of(EvidenceAsk.EVIDENCE_MISSING))) {
                    if (projectId.equals(item.projectId())) {
                        attention.resolveByKey(item.dedupeKey(), "orange", resolution);
                    }
                }
                log.info("evidence trial {} passed: {} in force for {}", trial.id(), commands, p.name());
            }
            finished(new TrialFinished(projectId, why.isEmpty()));
        });
    }

    /**
     * A trial that failed or could not run: nothing goes in force, and the item says what happened,
     * except for a run that only stopped ({@link #retried}): the sweep tries that head again, so there is
     * nothing to tell yet.
     *
     * @param runError how the run ended when it could not run the trial; null for a trial that failed
     */
    private void ended(EvidenceTrial trial, String result, String outputTail, String runError, boolean dockerHint) {
        UUID projectId = trial.projectId();
        tx.executeWithoutResult(s -> {
            projects.lock(projectId);
            if (!trials.finish(trial.id(), trial.runId(), result, outputTail)) {
                log.info("evidence trial {}: already finished; run {} is stale", trial.id(), trial.runId());
                return;
            }
            Project p = projects.findById(projectId).orElse(null);
            if (p != null && Project.ACTIVE.equals(p.status()) && !evidenceInForce(projectId)
                    && !retried(runError)) {
                ask.trialFailed(p, new EvidenceTrial(trial.id(), projectId, trial.repoId(), trial.headSha(),
                        trial.commands(), result, outputTail, trial.runId(), trial.createdAt(), trial.imageTag()),
                        dockerHint);
            }
            log.info("evidence trial {} of {}: {}", trial.id(), p == null ? projectId : p.name(), result);
            finished(new TrialFinished(projectId, false));
        });
    }

    /** Run ends that say nothing about the commands or the setup: the run stopped, and the sweep retries it. */
    static boolean retried(String runError) {
        return runError != null && Set.of("coordinator_restart", "lease_expired", "lease_lost", "cancelled",
                IMAGE_CHANGED).contains(runError);
    }

    /** A trial whose run started from another image than it was requested for: not run, and asked for again. */
    static final String IMAGE_CHANGED = "image_changed";
    /** The source of a failed command's gap when orange detected that the tests need Docker ({@link #dockerHint}). */
    static final String NEEDS_DOCKER = "tests_need_docker";

    /** What exit code 127 means in a trial: the command is not in the project's image. */
    public static final String EXIT_127 = "the image lacks this tool: add it in .orange/worker.Dockerfile, or set "
            + "worker-image";

    /** What a trial that failed for want of Docker suggests (R5 spec §7.1). */
    public static final String DOCKER_HINT = "these tests need Docker; set evidence-docker to true to run them under "
            + "sysbox";
    /** What a command says when it finds no Docker. */
    private static final List<String> NO_DOCKER = List.of("Could not find a valid Docker environment",
            "docker: not found");
    /** The files that say how a repo builds and tests, read at its root and one directory down. */
    private static final Set<String> BUILD_FILES = Set.of("build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "pom.xml", "package.json", "pyproject.toml", "requirements.txt",
            "requirements-dev.txt", "setup.py", "setup.cfg", "go.mod", "Cargo.toml", "Gemfile", "composer.json",
            "Makefile", "docker-compose.yml", "docker-compose.yaml", "compose.yml", "compose.yaml");
    private static final long MAX_BUILD_FILE = 1024 * 1024;

    /**
     * The hint for a trial whose output says it found no Docker, in a repo whose build files name Testcontainers or
     * docker-compose (a compose file counts as naming it); empty otherwise. Only regular files are read, never
     * through a link.
     */
    public static Optional<String> dockerHint(String output, Path checkout) {
        if (output == null || NO_DOCKER.stream().noneMatch(output::contains) || checkout == null) return Optional.empty();
        return namesDocker(checkout, 1) ? Optional.of(DOCKER_HINT) : Optional.empty();
    }

    private static boolean namesDocker(Path dir, int depth) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        List<Path> entries;
        try (var stream = Files.list(dir)) {
            entries = stream.sorted().toList();
        } catch (IOException | RuntimeException e) {
            return false;
        }
        for (Path f : entries) {
            String name = f.getFileName().toString();
            if (!BUILD_FILES.contains(name) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
            if (name.contains("compose")) return true;
            try {
                if (Files.size(f) > MAX_BUILD_FILE) continue;
                String text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if (text.contains("testcontainers") || text.contains("docker-compose")) return true;
            } catch (IOException | RuntimeException e) {
                // unreadable: it names nothing
            }
        }
        if (depth <= 0) return false;
        for (Path d : entries) {
            String name = d.getFileName().toString();
            if (name.startsWith(".") || name.equals("node_modules")) continue;
            if (Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS) && namesDocker(d, depth - 1)) return true;
        }
        return false;
    }

    /** The item's lines of a failed command: the command, its exit (127 worded), the end of its output. */
    static String failedTail(EvidenceGap gap) {
        if (gap == null) return "";
        String exit = "exit " + gap.exitCode() + (Integer.valueOf(127).equals(gap.exitCode()) ? ": " + EXIT_127 : "");
        return "$ " + gap.command() + "  (" + exit + ")\n" + (gap.outputTail() == null ? "" : gap.outputTail());
    }

    /** What the item says of a trial that could not run, by how its run ended. */
    static String unavailable(String reason) {
        String why = reason == null ? "its run ended without a result" : switch (reason) {
            case "container_unavailable" -> "docker could not start a command's container (is the worker image "
                    + "built and the Docker daemon running?)";
            case "evidence_docker_unavailable" -> "the Docker daemon of its evidence container did not come up";
            case "not_contained" -> "orange is not in container mode, and trials run only in containers";
            case "repo_unavailable" -> "the repo's mirror or the head could not be read";
            case "lease_expired", "coordinator_restart", "lease_lost" -> "its run ended before it finished";
            case "cancelled" -> "its run was cancelled";
            case IMAGE_CHANGED -> "the project's image changed before it ran";
            default -> "its run failed";
        };
        return why + " (" + (reason == null ? "no_result" : reason) + ")";
    }

    private static String inputBase(Run run) {
        if (run.input() == null) return null;
        try {
            JsonNode in = Json.mapper().readTree(run.input().data());
            return in.hasNonNull("base") ? in.get("base").asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Published after the surrounding transaction commits. */
    private void finished(TrialFinished event) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.publishEvent(event);
                }
            });
        } else {
            publisher.publishEvent(event);
        }
    }
}
