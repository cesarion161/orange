package com.ai.orange.images;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.json.Json;
import com.ai.orange.project.ConventionChanged;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectActivated;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.run.BaseCheckouts;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunImages;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.session.Session;
import com.ai.orange.session.SessionRepository;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskStatus;
import com.ai.orange.worktree.Git;
import com.ai.orange.worktree.WorktreeService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Each project's worker image (R5 spec §6.1, §6.4): what its repo asks for, read from the head of its base, the
 * image its runs start from, and the {@code worker_image_failed} item when it does not build ({@link ImageAsk}).
 *
 * <p>A project's {@code implement} and {@code ci_fix} runs, and the commands of its verifies and evidence trials,
 * start from its newest {@code ready} image; everything else (a plan, a diff review, the export) from the default
 * image. Project images exist only in container mode.
 *
 * <p>A task whose head changes the image's inputs gets a candidate image of its own before its verify
 * ({@link #forHead}, {@link #buildCandidate}; R5 spec §6.5); its implement and fix runs still start from the
 * project's current image.
 *
 * <p>{@link #ensure} runs when a project becomes active, when its {@code worker-image} or {@code evidence-docker}
 * convention changes, and every {@code orange.evidence.trial-recheck} from {@link #sweep}. With the run loop off
 * (tests) nothing queues a build by itself.
 */
@Component
public class ProjectImages implements RunImages {

    private static final Logger log = LoggerFactory.getLogger(ProjectImages.class);
    /** Run kinds that start from their project's image. */
    private static final Set<RunKind> PROJECT_KINDS = EnumSet.of(RunKind.IMPLEMENT, RunKind.CI_FIX, RunKind.VERIFY,
            RunKind.EVIDENCE_TRIAL, RunKind.DEPLOY_BUILD);

    private final WorkerImageRepository images;
    private final ImageBuilder builder;
    private final ImageAsk ask;
    private final ProjectRepository projects;
    private final TaskRepository tasks;
    private final SessionRepository sessions;
    private final BaseCheckouts checkouts;
    private final WorkConventions work;
    private final ContainerRuntime containers;
    private final WorktreeService worktrees;
    private final RunsProperties runsProps;
    private final RunRepository runs;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Duration recheck;
    /** One {@link #ensure} per project at a time. */
    private final Map<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** When {@link #sweep} last looked at a project's base. */
    private final Map<UUID, Instant> looked = new ConcurrentHashMap<>();
    /**
     * Projects whose images are to be derived again (it became active, or its {@code worker-image} or
     * {@code evidence-docker} changed): until {@link #ensure} has, their runs and trials wait ({@link #held}).
     */
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    /** Projects whose images were derived since orange started. */
    private final Set<UUID> derivedSinceStart = ConcurrentHashMap.newKeySet();
    /**
     * Projects whose last derivation could not read their base (a fetch, a clone or a missing repo failed): their
     * runs no longer wait for it (R5 final re-review N3) and go on as before R5, which ends them
     * {@code repo_unavailable} and brings a person when the cause stays. The sweep keeps trying; a success or a
     * new ask takes the project off.
     */
    private final Set<UUID> unreadable = ConcurrentHashMap.newKeySet();

    /**
     * A derivation asked for; {@code retire}: the project's images go first (its {@code worker-image} changed). A
     * class, not a record: each ask is its own, and only the one a derivation started from is released by it.
     */
    private static final class Pending {
        private final boolean retire;

        Pending(boolean retire) {
            this.retire = retire;
        }

        boolean retire() {
            return retire;
        }
    }

    public ProjectImages(WorkerImageRepository images, ImageBuilder builder, ImageAsk ask, ProjectRepository projects,
                         TaskRepository tasks, SessionRepository sessions, BaseCheckouts checkouts,
                         WorkConventions work, ContainerRuntime containers, WorktreeService worktrees,
                         RunsProperties runsProps, RunRepository runs, ApplicationEventPublisher events,
                         PlatformTransactionManager txManager,
                         @Value("${orange.evidence.trial-recheck:10m}") Duration recheck) {
        this.runs = runs;
        this.events = events;
        this.tx = new TransactionTemplate(txManager);
        this.worktrees = worktrees;
        this.images = images;
        this.builder = builder;
        this.ask = ask;
        this.projects = projects;
        this.tasks = tasks;
        this.sessions = sessions;
        this.checkouts = checkouts;
        this.work = work;
        this.containers = containers;
        this.runsProps = runsProps;
        this.recheck = recheck;
    }

    // ─────────────────────────── the image of a project ───────────────────────────

    /**
     * Reads what the head of the project's base asks for (a clone by orange's git, which no container sees), and
     * for each variant in use ({@code plain}; {@code docker} too under {@code evidence-docker}) makes sure its
     * image is recorded and, unless a build of it is under way, waiting or failed for good, queues its build. A
     * repo that asks for the default image retires the project's images. Only in container mode, for an active
     * project.
     *
     * <p>The base is read first, and only then are the rows changed, in one transaction (R5 final review I1): a
     * run claimed meanwhile finds the project's images as they were, or as they are now, never none. A
     * derivation that was asked for ({@link #pending}) holds the project's runs until it has happened.
     */
    public void ensure(UUID projectId) {
        if (!containers.enabled()) return;
        ReentrantLock lock = locks.computeIfAbsent(projectId, id -> new ReentrantLock());
        lock.lock();
        try {
            Pending asked = pending.get(projectId);
            if (deriveOnce(projectId, asked != null && asked.retire())) {
                boolean first = derivedSinceStart.add(projectId);
                // Only the derivation asked for: one asked for meanwhile runs next (its thread waits on the lock).
                boolean released = asked != null && pending.remove(projectId, asked);
                if (first || released) events.publishEvent(new ImagesDerived(projectId));
            }
        } finally {
            lock.unlock();
        }
    }

    /** One derivation; whether it happened (false: not active, or the base could not be read). */
    private boolean deriveOnce(UUID projectId, boolean retire) {
        Project p = projects.findById(projectId).orElse(null);
        if (p == null || !Project.ACTIVE.equals(p.status())) {
            // Nothing of an inactive project runs: nothing waits for its images either.
            pending.remove(projectId);
            return false;
        }
        Optional<BaseCheckouts.BaseHead> head = checkouts.head(projectId,
                why -> log.info("no worker image for {}: {}", p.name(), why));
        if (head.isEmpty()) {
            unreadable.add(projectId);
            return false;
        }
        boolean evidenceDocker = work.evidenceDocker(projectId);
        Set<Variant> variants = evidenceDocker ? EnumSet.allOf(Variant.class) : EnumSet.of(Variant.PLAIN);
        Derived derived;
        try {
            derived = checkouts.read(head.get(), "image-detect", clone -> derive(projectId, clone, variants));
        } catch (IOException | RuntimeException e) {
            log.warn("could not read {} of {} to detect its worker image: {}", head.get().ref(), p.name(),
                    e.toString());
            unreadable.add(projectId);
            return false;
        }
        unreadable.remove(projectId);
        Detection d = derived.detection();
        boolean dflt = d.source() == Detection.Source.DEFAULT;
        boolean docker = variants.contains(Variant.DOCKER);
        // The plain image is the default one. Under evidence-docker the docker variant is still built, on the
        // default base: the default image has no Docker daemon to give evidence-docker runs.
        Set<Variant> toBuild = dflt ? (docker ? EnumSet.of(Variant.DOCKER) : EnumSet.noneOf(Variant.class)) : variants;
        List<Recorded> recorded = tx.execute(s -> {
            if (retire) {
                int n = images.retire(projectId);
                if (n > 0) log.info("worker-image of {} changed: {} image(s) retired", p.name(), n);
            }
            if (dflt) {
                int n = docker ? images.retire(projectId, Variant.PLAIN) : images.retire(projectId);
                if (n > 0) log.info("{} asks for the default image: {} image(s) retired", p.name(), n);
            }
            List<Recorded> out = new ArrayList<>();
            for (Variant v : toBuild) out.add(recordRow(p, d, v, head.get(), derived.inputs().get(v)));
            return out;
        });
        if (dflt) {
            if (docker) ask.resolve(projectId, Variant.PLAIN, "the project uses the default image");
            else if (ask.open(projectId)) ask.resolve(projectId, "the project uses the default image");
        }
        if (!docker && ask.open(projectId, Variant.DOCKER)) {
            // Its builds stopped with evidence-docker: its item says nothing of what runs now.
            ask.resolve(projectId, Variant.DOCKER, "evidence-docker is off");
        }
        for (Recorded r : recorded) told(p, head.get(), r);
        return true;
    }

    /**
     * What one variant's derivation recorded: its row, the row the base wanted before, and whether the inputs
     * were refused ({@code fresh}: the refusal is new).
     */
    private record Recorded(Variant v, WorkerImage row, Optional<UUID> before, boolean refused, boolean fresh) {}

    /** The row of one variant's inputs, in the derivation's transaction; nothing queued or said yet. */
    private Recorded recordRow(Project p, Detection d, Variant v, BaseCheckouts.BaseHead head, ImageInputs.Inputs inputs) {
        Optional<UUID> before = images.wanted(p.id(), v).map(WorkerImage::id);
        if (inputs.refusal().isPresent()) {
            String why = inputs.refusal().get();
            log.warn("the worker image of {} ({}) cannot be built from {}: {}", p.name(), v.dbValue(), head.sha(), why);
            String hash = refusedHash(d, v, why);
            Optional<WorkerImage> fresh = images.refused(p.id(), hash, v, tagOf(p.id(), v, hash), ImageBuilder.source(d),
                    ImageBuilder.baseRef(d), head.sha(), d.notes(), "orange: the inputs are refused: " + why);
            WorkerImage row = fresh.or(() -> images.want(p.id(), hash, v)).orElse(null);
            return new Recorded(v, row, before, true, fresh.isPresent());
        }
        WorkerImage row = images.ensure(p.id(), null, inputs.hash(), v, inputs.tag(p.id(), v), ImageBuilder.source(d),
                ImageBuilder.baseRef(d), head.sha(), d.notes());
        return new Recorded(v, row, before, false, false);
    }

    /** After the derivation's commit: a build queued, or the variant's item said or resolved. */
    private void told(Project p, BaseCheckouts.BaseHead head, Recorded r) {
        WorkerImage row = r.row();
        if (row == null) return;
        Variant v = r.v();
        if (r.refused()) {
            // Said when new, and again (once) when the base goes back to these inputs.
            if (r.fresh() || !r.before().equals(Optional.of(row.id()))) {
                ask.failed(p, row, ImageAsk.meanwhile(images.current(p.id(), v)));
            }
            return;
        }
        // A failed image is never built again; a retrying one waits for its time (the sweep).
        if (WorkerImage.BUILDING.equals(row.status())) {
            builder.queue(p.id(), null, head.sha(), row);
        } else if (WorkerImage.READY.equals(row.status()) && ask.open(p.id(), v) && isWanted(row)) {
            // The base went back to inputs that are built: that image is current again.
            ask.built(p.id(), v, row.tag());
        } else if (WorkerImage.FAILED.equals(row.status()) && !r.before().equals(Optional.of(row.id()))) {
            // The base went back to inputs known not to build: said again, once.
            ask.failed(p, row, ImageAsk.meanwhile(images.current(p.id(), v)));
        }
    }

    private record Derived(Detection detection, Map<Variant, ImageInputs.Inputs> inputs) {}

    private Derived derive(UUID projectId, Path clone, Set<Variant> variants) {
        Detection d = ImageDetector.detect(clone, work.workerImage(projectId).orElse(null),
                builder.evidenceCommands(projectId));
        Map<Variant, ImageInputs.Inputs> inputs = new EnumMap<>(Variant.class);
        if (d.source() != Detection.Source.DEFAULT) {
            for (Variant v : variants) inputs.put(v, ImageInputs.of(clone, d, v, builder.layer()));
        } else if (variants.contains(Variant.DOCKER)) {
            // The default image has no Docker: the docker variant is built on the default base.
            inputs.put(Variant.DOCKER, ImageInputs.of(clone, d, Variant.DOCKER, builder.layer()));
        }
        return new Derived(d, inputs);
    }

    /** What keys refused inputs: what was detected and why it was refused. */
    static String refusedHash(Detection d, Variant v, String why) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String text = String.join("\u0000", "refused", v.dbValue(), ImageBuilder.source(d),
                    ImageBuilder.baseRef(d), why);
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Whether {@code row} holds the inputs the base asks for now (whatever the other rows' status). Only such a
     * row's success answers the item: a late build of older inputs may serve meanwhile, but resolves nothing.
     */
    private boolean isWanted(WorkerImage row) {
        return images.wanted(row.projectId(), row.variant()).map(w -> w.id().equals(row.id())).orElse(false);
    }

    /**
     * The tag a project's runs of this variant start from, its use recorded; empty = the default image (no
     * project, not in container mode, or no {@code ready} image).
     */
    public Optional<String> imageFor(UUID projectIdOrNull, Variant v) {
        if (projectIdOrNull == null || !containers.enabled()) return Optional.empty();
        Optional<WorkerImage> current = images.current(projectIdOrNull, v);
        current.ifPresent(i -> images.touch(i.id()));
        return current.map(WorkerImage::tag);
    }

    /** The tag {@link #imageFor} would give, its use not recorded: what a trial is keyed by. */
    public Optional<String> currentTag(UUID projectIdOrNull, Variant v) {
        if (projectIdOrNull == null || !containers.enabled()) return Optional.empty();
        return images.current(projectIdOrNull, v).map(WorkerImage::tag);
    }

    /**
     * Whether the project's runs of this variant wait for an image: a derivation of its images was asked for and
     * has not happened yet (R5 final review I1), or it is active, has no image of the variant and has not been
     * derived since orange started (with the run loop on); neither while its last derivation could not read its
     * base ({@link #unreadable}). Or it has images and none of them is ready ({@link WorkerImageRepository#held}).
     */
    public boolean held(UUID projectId, Variant v) {
        // A derivation that could not read the base holds nothing: the runs go on as before R5 (N3).
        if (containers.enabled() && !unreadable.contains(projectId)) {
            if (pending.containsKey(projectId)) return true;
            // After a restart nothing is pending in memory: an active project with no image of this variant waits
            // until the sweep has derived it once (a default project, which has none, for at most a sweep or two).
            if (runsProps.loopEnabled() && !derivedSinceStart.contains(projectId) && !images.hasBase(projectId, v)
                    && projects.findById(projectId).map(p -> Project.ACTIVE.equals(p.status())).orElse(false)) {
                return true;
            }
        }
        return images.held(projectId, v);
    }

    /**
     * Whether a queued verify starts from an image of its task's own (R5 final review I2): its head asks for
     * inputs other than the project's current image, and their image is {@code ready} (its evidence runs on it),
     * or does not build (the verify records the head's gap). Such a verify does not wait for the project's image:
     * it may be the very task that mends it.
     */
    public boolean verifiesItsOwnImage(UUID runId) {
        if (!containers.enabled()) return false;
        return runs.findById(runId).flatMap(this::headRow)
                .filter(r -> WorkerImage.READY.equals(r.status()) || isGap(r)).isPresent();
    }

    /**
     * Docker could not start {@code tag}, a ready image of the project (the base's, or a task's candidate), while
     * docker itself answers: it is gone from this host. Its record is {@code building} again and its build queued;
     * meanwhile the project's runs wait, or the candidate's task does (R5 final review I3).
     */
    public void unavailable(UUID projectId, String tag) {
        Optional<WorkerImage> row = images.readyByTag(projectId, tag);
        if (row.isEmpty() || !images.backToBuilding(row.get().id())) return;
        log.warn("the image {} is gone from docker: building it again", tag);
        images.findById(row.get().id()).ifPresent(r -> builder.queue(projectId, r.taskId(), r.headSha(), r));
    }

    // ─────────────────────────── a task's head (R5 spec §6.5) ───────────────────────────

    /** The paths that are always image inputs; a devcontainer Dockerfile's copy sources come on top. */
    public static final List<String> INPUT_PATTERNS = List.of(".orange/**", ".devcontainer/**", ".devcontainer.json");

    /** The variant a project's verifies start from: {@code docker} under {@code evidence-docker}. */
    public Variant verifyVariant(UUID projectIdOrNull) {
        return projectIdOrNull != null && work.evidenceDocker(projectIdOrNull) ? Variant.DOCKER : Variant.PLAIN;
    }

    /**
     * What {@code head} of the task asks of the image of variant {@code v}: read from the task's worktree
     * (orange's own directory, which no container writes) while it is at {@code head}, regular files only.
     * {@link HeadImage#SAME} for a task of no project, in process mode, for a worktree that is not at the head
     * (the verify finds that itself), for a repo that asks for the default image, and when the head's inputs are
     * those of the project's current image. The head is compared with the current image, not with where it
     * branched: a task that branched before the base's image changed asks for the base's older inputs, and gets
     * their row while it is kept, else a candidate of them (a build, never a gap of its own making). A row that
     * ran out of transient tries is {@link HeadImage#PENDING} and tried again ({@link #CANDIDATE_REARM}); only one
     * that failed for good is {@link HeadImage#FAILED}.
     */
    public HeadImage forHead(Task t, String head, Variant v) {
        return resolve(t, head, v).state();
    }

    /**
     * Records the candidate image of the task's head and queues its build: a detached {@code image_build} with
     * the task in its input. Inputs no image can be built from are recorded as a candidate that failed for good,
     * so the verify says why. Nothing when the head asks for nothing new.
     */
    public void buildCandidate(Task t, String head, Variant v) {
        Optional<HeadInputs> read = headInputs(t, head, v);
        if (read.isEmpty()) return;
        HeadInputs hi = read.get();
        ReentrantLock lock = locks.computeIfAbsent(t.projectId(), id -> new ReentrantLock());
        lock.lock();
        try {
            Detection d = hi.detection();
            if (hi.refusal().isPresent()) {
                String why = hi.refusal().get();
                log.info("the image inputs of task {} at {} are refused: {}", t.id(), head, why);
                images.refusedCandidate(t.projectId(), t.id(), hi.hash(), v, hi.tag(), ImageBuilder.source(d),
                        ImageBuilder.baseRef(d), head, d.notes(), "orange: the inputs are refused: " + why);
                return;
            }
            WorkerImage row = images.ensure(t.projectId(), t.id(), hi.hash(), v, hi.tag(), ImageBuilder.source(d),
                    ImageBuilder.baseRef(d), head, d.notes());
            if (WorkerImage.BUILDING.equals(row.status())) {
                UUID run = builder.queue(t.projectId(), t.id(), head, row);
                if (run != null) log.info("task {} changes the worker image: candidate {} queued", t.id(), row.tag());
            }
        } finally {
            lock.unlock();
        }
    }

    /** The image the task's head asks for, as recorded (by this task, another, or the base); empty when none. */
    public Optional<WorkerImage> candidateFor(UUID taskId, String head, Variant v) {
        return tasks.findById(taskId).flatMap(t -> resolve(t, head, v).row());
    }

    /**
     * The paths of the task's repo that are image inputs at {@code head}: {@link #INPUT_PATTERNS}, and the files
     * a devcontainer Dockerfile copies (read from the task's worktree while it is at the head).
     */
    public Set<String> imageInputPaths(Task t, String head) {
        Set<String> paths = new TreeSet<>(INPUT_PATTERNS);
        if (t.projectId() == null || head == null || head.isBlank()) return paths;
        Path wt = worktrees.resolve(t.id());
        try {
            if (!Files.exists(wt.resolve(".git"), LinkOption.NOFOLLOW_LINKS) || !head.equals(Git.head(wt))) {
                return paths;
            }
        } catch (RuntimeException e) {
            return paths;
        }
        paths.addAll(copied(t.projectId(), wt));
        return paths;
    }

    /**
     * The same for a session's work: its head is read from a clone of {@code ref} of the repo's mirror made by
     * orange's git (no container sees it), and only when the head has a devcontainer at all.
     */
    public Set<String> imageInputPaths(UUID projectId, Path mirror, String ref, String head) {
        Set<String> paths = new TreeSet<>(INPUT_PATTERNS);
        if (projectId == null || mirror == null || head == null || head.isBlank()) return paths;
        try {
            String found = Git.run(mirror, Git.QUICK, "ls-tree", "--name-only", head, "--", ".devcontainer",
                    ".devcontainer.json");
            if (found.isBlank()) return paths;
            paths.addAll(checkouts.read(new BaseCheckouts.BaseHead(null, mirror, null, ref, head), "image-inputs",
                    clone -> copied(projectId, clone)));
        } catch (IOException | RuntimeException e) {
            log.warn("could not read the image inputs of {} at {}: {}", mirror, head, e.toString());
        }
        return paths;
    }

    /** The changed paths that are image inputs ({@link #imageInputPaths}), in their order. */
    public static List<String> touched(Set<String> inputPaths, Collection<String> changed) {
        return changed.stream().filter(c -> inputPaths.stream().anyMatch(p -> matches(p, c))).distinct().toList();
    }

    private static boolean matches(String pattern, String path) {
        if (pattern.endsWith("/**")) {
            String dir = pattern.substring(0, pattern.length() - 3);
            return path.equals(dir) || path.startsWith(dir + "/");
        }
        return path.equals(pattern);
    }

    /** The files a devcontainer build ships from {@code checkout}, beyond the patterns; none without one. */
    private Set<String> copied(UUID projectId, Path checkout) {
        Path root = checkout.toAbsolutePath().normalize();
        if (!Files.exists(root.resolve(".devcontainer.json"), LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(root.resolve(".devcontainer"), LinkOption.NOFOLLOW_LINKS)) {
            return Set.of();
        }
        Detection d = ImageDetector.detect(root, work.workerImage(projectId).orElse(null),
                builder.evidenceCommands(projectId));
        if (d.source() != Detection.Source.DEVCONTAINER) return Set.of();
        ImageInputs.Inputs inputs = ImageInputs.of(root, d, Variant.PLAIN, builder.layer());
        return new TreeSet<>(inputs.shippedPaths());
    }

    /** What a head's inputs are; {@code tag} and {@code hash} also for refused inputs (as {@link #refused} keys them). */
    private record HeadInputs(Detection detection, Optional<String> refusal, String hash, String tag) {}

    /** How long an exhausted transient candidate waits before it is tried again, from the first attempt. */
    static final Duration CANDIDATE_REARM = Duration.ofMinutes(30);
    /** Heads read lately, by task, head, variant and what the detection reads besides the files. */
    private final Map<String, Optional<HeadInputs>> headCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Optional<HeadInputs>> eldest) {
                    return size() > 256;
                }
            });

    /** The head's state, and the row of its inputs if one is recorded. */
    private record Resolved(HeadImage state, Optional<WorkerImage> row) {
        static final Resolved SAME = new Resolved(HeadImage.SAME, Optional.empty());
    }

    private Resolved resolve(Task t, String head, Variant v) {
        Optional<HeadInputs> read;
        try {
            read = headInputs(t, head, v);
        } catch (RuntimeException e) {
            log.warn("could not read the image inputs of task {} at {}: {}", t.id(), head, e.toString());
            return Resolved.SAME;
        }
        if (read.isEmpty()) return Resolved.SAME;
        String hash = read.get().hash();
        Optional<WorkerImage> current = images.current(t.projectId(), v);
        if (current.isPresent() && current.get().inputsHash().equals(hash)) return Resolved.SAME;
        Optional<WorkerImage> row = images.byHash(t.projectId(), hash, v)
                .filter(r -> !WorkerImage.REMOVED.equals(r.status()));
        if (row.isEmpty()) return new Resolved(HeadImage.NEEDED, row);
        HeadImage state = switch (row.get().status()) {
            case WorkerImage.READY -> HeadImage.READY;
            // Inputs that do not build are the head's gap. A build that ran out of transient tries (a registry or
            // the network) is tried again once, and the verify waits; running out a second time is the head's gap
            // too: the trouble may well be the fragment's own (a misspelled host), and a person must hear of it.
            case WorkerImage.FAILED -> isGap(row.get()) ? HeadImage.FAILED : rearm(row.get());
            // Recorded but never queued (the queueing failed): queued again.
            case WorkerImage.BUILDING -> row.get().runId() == null ? HeadImage.NEEDED : HeadImage.PENDING;
            default -> HeadImage.PENDING;
        };
        return new Resolved(state, row);
    }

    /**
     * Whether a failed row is the head's gap: it failed for good, or it ran out of transient tries again after
     * {@link #rearm} gave it another round.
     */
    static boolean isGap(WorkerImage row) {
        return WorkerImage.FAILED.equals(row.status()) && (WorkerImage.DETERMINISTIC.equals(row.failureKind())
                || row.notes().contains(REARMED));
    }

    /** The note on a row that {@link #rearm} gave another round. */
    static final String REARMED = "orange: its transient tries ran out once; it was given another round";
    /** What the head's gap says of a row that ran out of transient tries twice. */
    static final String TWICE = "orange: the build failed with what looked like network trouble (transient "
            + "failures twice in a row); check the hosts and URLs in .orange/worker.Dockerfile";

    /**
     * An exhausted transient candidate goes back to {@code retrying}, once: its attempts start over and the first
     * is {@link #CANDIDATE_REARM} away. The task waits for it; nothing counts. This is a write on a read path
     * ({@link #forHead}, {@link #imageFor(Run)}, {@link #imageGap}, the heir lookup of {@link #cancelled}); it
     * is conditional, so whichever reads first re-arms the row and the others change nothing.
     */
    private HeadImage rearm(WorkerImage row) {
        if (images.rearm(row.id(), OffsetDateTime.now().plus(CANDIDATE_REARM), REARMED)) {
            log.info("the build of {} ran out of tries without failing for good: trying again in {}", row.tag(),
                    CANDIDATE_REARM);
        }
        return HeadImage.PENDING;
    }

    /**
     * The head's inputs, read from the task's worktree while it is at {@code head}; empty when nothing to compare.
     * A head's files do not change, so what was read is kept (a task waiting for its candidate is looked at on
     * every sweep, and a devcontainer may ship many files).
     */
    private Optional<HeadInputs> headInputs(Task t, String head, Variant v) {
        if (!containers.enabled() || t.projectId() == null || head == null || head.isBlank()) return Optional.empty();
        Path wt = worktrees.resolve(t.id()).toAbsolutePath().normalize();
        if (!Files.exists(wt.resolve(".git"), LinkOption.NOFOLLOW_LINKS) || !head.equals(Git.head(wt))) {
            return Optional.empty();
        }
        String convention = work.workerImage(t.projectId()).orElse(null);
        List<String> evidence = builder.evidenceCommands(t.projectId());
        String key = String.join("\u0000", t.id().toString(), head, v.dbValue(), String.valueOf(convention),
                String.join("\u0001", evidence));
        Optional<HeadInputs> known = headCache.get(key);
        if (known != null) return known;
        Detection d = ImageDetector.detect(wt, convention, evidence);
        Optional<HeadInputs> read;
        // A repo that asks for the default image has no inputs to differ by: its runs keep the project's.
        if (d.source() == Detection.Source.DEFAULT) {
            read = Optional.empty();
        } else {
            ImageInputs.Inputs inputs = ImageInputs.of(wt, d, v, builder.layer());
            if (inputs.refusal().isPresent()) {
                String hash = refusedHash(d, v, inputs.refusal().get());
                read = Optional.of(new HeadInputs(d, inputs.refusal(), hash, tagOf(t.projectId(), v, hash)));
            } else {
                read = Optional.of(new HeadInputs(d, Optional.empty(), inputs.hash(), inputs.tag(t.projectId(), v)));
            }
        }
        headCache.put(key, read);
        return read;
    }

    private static String tagOf(UUID projectId, Variant v, String hash) {
        String id = projectId.toString().replace("-", "");
        return "orange-project-" + id.substring(id.length() - 8) + ":" + v.dbValue() + "-" + hash.substring(0, 16);
    }

    /**
     * The task is cancelled: its candidates go ({@code removed}), unless another open task of the project has a
     * head with the same inputs, which keeps the image as its own. A build in progress here is stopped.
     */
    public void cancelled(Task t) {
        if (t.projectId() == null) return;
        List<WorkerImage> rows = images.candidatesOf(t.id());
        if (rows.isEmpty()) return;
        List<Task> others = tasks.findByProjectAndStatus(t.projectId(), TaskStatus.READY, TaskStatus.RUNNING,
                TaskStatus.VERIFYING, TaskStatus.VERIFIED, TaskStatus.NEEDS_HUMAN).stream()
                .filter(o -> !o.id().equals(t.id()) && o.headSha() != null).toList();
        for (WorkerImage row : rows) {
            Optional<Task> heir = others.stream().filter(o -> resolve(o, o.headSha(), row.variant()).row()
                    .map(r -> r.id().equals(row.id())).orElse(false)).findFirst();
            if (heir.isPresent() && images.handOver(row.id(), t.id(), heir.get().id())) {
                log.info("candidate {} of cancelled task {} stays: task {} has the same inputs", row.tag(), t.id(),
                        heir.get().id());
            }
        }
        int n = images.removeCandidates(t.id());
        if (n > 0) log.info("task {} cancelled: {} candidate image(s) removed", t.id(), n);
        for (WorkerImage row : rows) {
            if (row.runId() != null && images.findById(row.id()).map(r -> WorkerImage.REMOVED.equals(r.status()))
                    .orElse(false)) {
                builder.cancel(row.runId());
            }
        }
    }

    // ─────────────────────────── RunImages ───────────────────────────

    /**
     * A task's verify of a head whose image inputs are new starts from that head's candidate once it is built;
     * every other run of a project kind from the project's current image.
     */
    @Override
    public String imageFor(Run run) {
        if (!PROJECT_KINDS.contains(run.kind()) || !containers.enabled()) return null;
        Optional<WorkerImage> candidate = headRow(run).filter(r -> WorkerImage.READY.equals(r.status()));
        if (candidate.isPresent()) {
            images.touch(candidate.get().id());
            return candidate.get().tag();
        }
        // A verify or a trial starts from the variant its project's evidence asks for (docker under evidence-docker).
        boolean evidence = run.kind() == RunKind.VERIFY || run.kind() == RunKind.EVIDENCE_TRIAL;
        return projectOf(run).flatMap(id -> imageFor(id, evidence ? verifyVariant(id) : Variant.PLAIN)).orElse(null);
    }

    @Override
    public Optional<UUID> evidenceDocker(Run run) {
        if (!containers.enabled() || (run.kind() != RunKind.VERIFY && run.kind() != RunKind.EVIDENCE_TRIAL)) {
            return Optional.empty();
        }
        // The project's convention, as the scheduler reads it for the run's footprint.
        return projectOf(run).filter(work::evidenceDocker);
    }

    @Override
    public Optional<String> imageGap(Run run) {
        return headRow(run).filter(ProjectImages::isGap).map(r -> {
            String tail = r.logTail() == null || r.logTail().isBlank() ? "(no build log)" : r.logTail();
            // Last, so that the end of the output, which is what the gap keeps, says it.
            return WorkerImage.DETERMINISTIC.equals(r.failureKind()) ? tail : tail.stripTrailing() + "\n" + TWICE;
        });
    }

    /** For a task's verify: the row of the inputs its head asks for, when they are not the current image's. */
    private Optional<WorkerImage> headRow(Run run) {
        if (run.kind() != RunKind.VERIFY || run.taskId() == null || !containers.enabled()) return Optional.empty();
        Task t = tasks.findById(run.taskId()).orElse(null);
        if (t == null || t.projectId() == null) return Optional.empty();
        String head = "";
        try {
            head = run.input() == null ? "" : Json.mapper().readTree(run.input().data()).path("head_sha").asText("");
        } catch (Exception e) {
            return Optional.empty();
        }
        return resolve(t, head, verifyVariant(t.projectId())).row();
    }

    @Override
    public void unavailable(Run run, String tag) {
        if (tag == null) return;
        projectOf(run).ifPresent(id -> unavailable(id, tag));
    }

    /** The run's project: its task's, its session's, its trial's, or its deploy's (a verify of neither, a build). */
    private Optional<UUID> projectOf(Run run) {
        if (run.taskId() != null) return tasks.findById(run.taskId()).map(Task::projectId);
        if (run.attendedSessionId() != null) return sessions.findById(run.attendedSessionId()).map(Session::projectId);
        if ((run.kind() == RunKind.EVIDENCE_TRIAL || run.kind() == RunKind.VERIFY
                || run.kind() == RunKind.DEPLOY_BUILD) && run.input() != null) {
            try {
                String id = Json.mapper().readTree(run.input().data()).path("project_id").asText("");
                return id.isBlank() ? Optional.empty() : Optional.of(UUID.fromString(id));
            } catch (Exception e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    // ─────────────────────────── a build's end ───────────────────────────

    /**
     * The post-run step of an {@code image_build} run: a base image that failed files or rewrites the project's
     * item of its variant, one that is ready resolves that item; the other variant's is not this build's. A
     * candidate's never touches either (it is its task's gap).
     */
    public void after(Run run, RunResult result) {
        WorkerImage row = images.findByRun(run.id()).orElse(null);
        if (row == null || row.taskId() != null) return;
        Project p = projects.findById(row.projectId()).orElse(null);
        if (p == null) return;
        if (WorkerImage.READY.equals(row.status())) {
            // Only the image the base asks for: an older inputs' retry that passed late resolves nothing.
            if (isWanted(row)) ask.built(p.id(), row.variant(), row.tag());
        } else if (WorkerImage.FAILED.equals(row.status()) && isWanted(row)) {
            // Older inputs failing late say nothing about what the base asks for now.
            ask.failed(p, row, ImageAsk.meanwhile(images.current(p.id(), row.variant())));
        }
    }

    // ─────────────────────────── time ───────────────────────────

    @Scheduled(fixedDelayString = "30s", initialDelayString = "30s")
    void scheduledSweep() {
        if (!runsProps.loopEnabled()) return;
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("sweeping the worker images failed: {}", e.toString());
        }
    }

    /**
     * Builds whose run ended without recording them (orange died, the reaper failed the run) wait for another
     * try; retries whose time has come are queued; and every {@code orange.evidence.trial-recheck} each active
     * project's base is read again ({@link #ensure}).
     */
    public void sweep() {
        OffsetDateTime now = OffsetDateTime.now();
        for (WorkerImage row : images.buildingWithEndedRun()) {
            // A restart or a lost lease is no attempt of the image: the attempt is given back.
            if (images.giveBack(row.id(), row.runId(), now.plus(BuildFailures.RETRIES.getFirst()))) {
                log.info("the build of {} ended with its run {}: trying again later", row.tag(), row.runId());
            }
        }
        for (WorkerImage row : images.dueRetries(now)) {
            try {
                builder.queue(row.projectId(), row.taskId(), row.headSha(), row);
            } catch (RuntimeException e) {
                log.warn("could not queue the build of {}: {}", row.tag(), e.toString());
            }
        }
        if (!containers.enabled()) return;
        Instant at = Instant.now();
        for (Project p : projects.findAll()) {
            if (!Project.ACTIVE.equals(p.status())) continue;
            Instant last = looked.get(p.id());
            // A derivation asked for and not yet done (its base could not be read), or none since orange started,
            // is tried at every sweep.
            if (last != null && last.plus(recheck).isAfter(at) && !pending.containsKey(p.id())
                    && derivedSinceStart.contains(p.id())) {
                continue;
            }
            looked.put(p.id(), at);
            try {
                ensure(p.id());
            } catch (RuntimeException e) {
                log.warn("worker image of {}: {}", p.name(), e.toString());
            }
        }
    }

    // ─────────────────────────── what changes it ───────────────────────────

    @EventListener
    void onActivated(ProjectActivated event) {
        react(event.projectId(), false);
    }

    @EventListener
    void onConventionChanged(ConventionChanged event) {
        if (WorkConventions.WORKER_IMAGE.equals(event.key())) react(event.projectId(), true);
        else if (WorkConventions.EVIDENCE_DOCKER.equals(event.key())) react(event.projectId(), false);
    }

    /**
     * A fetch and a clone: not on the thread that changed the project. The project's runs wait from now until
     * its images are derived ({@link #held}).
     */
    private void react(UUID projectId, boolean retire) {
        if (!containers.enabled() || !runsProps.loopEnabled()) return;
        askToDerive(projectId, retire);
        Thread.ofVirtual().name("worker-image-" + projectId).start(() -> {
            try {
                ensure(projectId);
            } catch (RuntimeException e) {
                log.warn("worker image of project {}: {}", projectId, e.toString());
            }
        });
    }

    /** A derivation is asked for: a retire asked for earlier and not yet done is kept. */
    void askToDerive(UUID projectId, boolean retire) {
        unreadable.remove(projectId);
        pending.merge(projectId, new Pending(retire), (a, b) -> new Pending(a.retire() || b.retire()));
    }

    /** What {@link #onConventionChanged} does, here and now; for tests, which run with the loop off. */
    void changed(ConventionChanged event) {
        if (WorkConventions.WORKER_IMAGE.equals(event.key())) askToDerive(event.projectId(), true);
        else if (WorkConventions.EVIDENCE_DOCKER.equals(event.key())) askToDerive(event.projectId(), false);
        else return;
        ensure(event.projectId());
    }
}
