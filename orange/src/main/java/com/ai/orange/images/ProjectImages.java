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
import com.ai.orange.run.RunResult;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.session.Session;
import com.ai.orange.session.SessionRepository;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Each project's worker image (R5 spec §6.1, §6.4): what its repo asks for, read from the head of its base, the
 * image its runs start from, and the {@code worker_image_failed} item when it does not build ({@link ImageAsk}).
 *
 * <p>A project's {@code implement} and {@code ci_fix} runs, and the commands of its verifies and evidence trials,
 * start from its newest {@code ready} image; everything else (a plan, a diff review, the export) from the default
 * image. Project images exist only in container mode.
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
            RunKind.EVIDENCE_TRIAL);

    private final WorkerImageRepository images;
    private final ImageBuilder builder;
    private final ImageAsk ask;
    private final ProjectRepository projects;
    private final TaskRepository tasks;
    private final SessionRepository sessions;
    private final BaseCheckouts checkouts;
    private final WorkConventions work;
    private final ContainerRuntime containers;
    private final RunsProperties runsProps;
    private final Duration recheck;
    /** One {@link #ensure} per project at a time. */
    private final Map<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** When {@link #sweep} last looked at a project's base. */
    private final Map<UUID, Instant> looked = new ConcurrentHashMap<>();

    public ProjectImages(WorkerImageRepository images, ImageBuilder builder, ImageAsk ask, ProjectRepository projects,
                         TaskRepository tasks, SessionRepository sessions, BaseCheckouts checkouts,
                         WorkConventions work, ContainerRuntime containers, RunsProperties runsProps,
                         @Value("${orange.evidence.trial-recheck:10m}") Duration recheck) {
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
     */
    public void ensure(UUID projectId) {
        ensure(projectId, false);
    }

    /** @param retire the user changed {@code worker-image}: the project's images go first */
    private void ensure(UUID projectId, boolean retire) {
        if (!containers.enabled()) return;
        ReentrantLock lock = locks.computeIfAbsent(projectId, id -> new ReentrantLock());
        lock.lock();
        try {
            Project p = projects.findById(projectId).orElse(null);
            if (p == null || !Project.ACTIVE.equals(p.status())) return;
            if (retire) {
                int n = images.retire(projectId);
                if (n > 0) log.info("worker-image of {} changed: {} image(s) retired", p.name(), n);
            }
            Optional<BaseCheckouts.BaseHead> head = checkouts.head(projectId,
                    why -> log.info("no worker image for {}: {}", p.name(), why));
            if (head.isEmpty()) return;
            Set<Variant> variants = work.evidenceDocker(projectId) ? EnumSet.allOf(Variant.class)
                    : EnumSet.of(Variant.PLAIN);
            Derived derived;
            try {
                derived = checkouts.read(head.get(), "image-detect", clone -> derive(projectId, clone, variants));
            } catch (IOException | RuntimeException e) {
                log.warn("could not read {} of {} to detect its worker image: {}", head.get().ref(), p.name(),
                        e.toString());
                return;
            }
            Detection d = derived.detection();
            if (d.source() == Detection.Source.DEFAULT) {
                int n = images.retire(projectId);
                if (n > 0) log.info("{} asks for the default image: {} image(s) retired", p.name(), n);
                if (ask.open(projectId)) ask.resolve(projectId, "the project uses the default image");
                return;
            }
            for (Variant v : variants) {
                ImageInputs.Inputs inputs = derived.inputs().get(v);
                if (inputs.refusal().isPresent()) {
                    refused(p, d, v, head.get(), inputs.refusal().get());
                    continue;
                }
                String tag = inputs.tag(projectId, v);
                Optional<UUID> before = images.wanted(projectId, v).map(WorkerImage::id);
                WorkerImage row = images.ensure(projectId, null, inputs.hash(), v, tag, ImageBuilder.source(d),
                        ImageBuilder.baseRef(d), head.get().sha(), d.notes());
                // A failed image is never built again; a retrying one waits for its time (the sweep).
                if (WorkerImage.BUILDING.equals(row.status())) {
                    builder.queue(projectId, null, head.get().sha(), row);
                } else if (WorkerImage.READY.equals(row.status()) && ask.open(projectId) && isWanted(row)) {
                    // The base went back to inputs that are built: that image is current again.
                    ask.built(projectId, row.tag());
                } else if (WorkerImage.FAILED.equals(row.status()) && !before.equals(Optional.of(row.id()))) {
                    // The base went back to inputs known not to build: said again, once.
                    ask.failed(p, row, ImageAsk.meanwhile(images.current(projectId, v)));
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private record Derived(Detection detection, Map<Variant, ImageInputs.Inputs> inputs) {}

    private Derived derive(UUID projectId, Path clone, Set<Variant> variants) {
        Detection d = ImageDetector.detect(clone, work.workerImage(projectId).orElse(null),
                builder.evidenceCommands(projectId));
        Map<Variant, ImageInputs.Inputs> inputs = new EnumMap<>(Variant.class);
        if (d.source() != Detection.Source.DEFAULT) {
            for (Variant v : variants) inputs.put(v, ImageInputs.of(clone, d, v, builder.layer()));
        }
        return new Derived(d, inputs);
    }

    /**
     * Inputs no image can be built from: recorded as an image that failed for good (deterministic, the refusal
     * as its log), so the project's runs wait or keep its last ready image, and said once in the project's item.
     */
    private void refused(Project p, Detection d, Variant v, BaseCheckouts.BaseHead head, String why) {
        log.warn("the worker image of {} ({}) cannot be built from {}: {}", p.name(), v.dbValue(), head.sha(), why);
        String hash = refusedHash(d, v, why);
        String id = p.id().toString().replace("-", "");
        String tag = "orange-project-" + id.substring(id.length() - 8) + ":" + v.dbValue() + "-" + hash.substring(0, 16);
        Optional<UUID> before = images.wanted(p.id(), v).map(WorkerImage::id);
        Optional<WorkerImage> fresh = images.refused(p.id(), hash, v, tag, ImageBuilder.source(d),
                ImageBuilder.baseRef(d), head.sha(), d.notes(), "orange: the inputs are refused: " + why);
        WorkerImage row = fresh.or(() -> images.want(p.id(), hash, v)).orElse(null);
        // Said when new, and again (once) when the base goes back to these inputs.
        if (row != null && (fresh.isPresent() || !before.equals(Optional.of(row.id())))) {
            ask.failed(p, row, ImageAsk.meanwhile(images.current(p.id(), v)));
        }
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

    /** Whether the project's runs of this variant wait for an image (see {@link WorkerImageRepository#held}). */
    public boolean held(UUID projectId, Variant v) {
        return images.held(projectId, v);
    }

    /**
     * Docker could not start {@code tag}, a ready image of the project, while docker itself answers: it is gone
     * from this host. Its record is {@code building} again and its build queued; meanwhile the project's runs wait.
     */
    public void unavailable(UUID projectId, String tag) {
        Optional<WorkerImage> row = images.readyByTag(projectId, tag);
        if (row.isEmpty() || !images.backToBuilding(row.get().id())) return;
        log.warn("the image {} is gone from docker: building it again", tag);
        images.findById(row.get().id()).ifPresent(r -> builder.queue(projectId, null, r.headSha(), r));
    }

    // ─────────────────────────── RunImages ───────────────────────────

    @Override
    public String imageFor(Run run) {
        if (!PROJECT_KINDS.contains(run.kind()) || !containers.enabled()) return null;
        return projectOf(run).flatMap(id -> imageFor(id, Variant.PLAIN)).orElse(null);
    }

    @Override
    public void unavailable(Run run, String tag) {
        if (tag == null) return;
        projectOf(run).ifPresent(id -> unavailable(id, tag));
    }

    /** The run's project: its task's, its session's, or its trial's. */
    private Optional<UUID> projectOf(Run run) {
        if (run.taskId() != null) return tasks.findById(run.taskId()).map(Task::projectId);
        if (run.attendedSessionId() != null) return sessions.findById(run.attendedSessionId()).map(Session::projectId);
        if (run.kind() == RunKind.EVIDENCE_TRIAL && run.input() != null) {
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
     * item, one that is ready resolves it. A candidate's never touches it (it is its task's gap).
     */
    public void after(Run run, RunResult result) {
        WorkerImage row = images.findByRun(run.id()).orElse(null);
        if (row == null || row.taskId() != null) return;
        Project p = projects.findById(row.projectId()).orElse(null);
        if (p == null) return;
        if (WorkerImage.READY.equals(row.status())) {
            // Only the image the base asks for: an older inputs' retry that passed late resolves nothing.
            if (isWanted(row)) ask.built(p.id(), row.tag());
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
            if (last != null && last.plus(recheck).isAfter(at)) continue;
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

    /** A fetch and a clone: not on the thread that changed the project. */
    private void react(UUID projectId, boolean retire) {
        if (!containers.enabled() || !runsProps.loopEnabled()) return;
        Thread.ofVirtual().name("worker-image-" + projectId).start(() -> {
            try {
                ensure(projectId, retire);
            } catch (RuntimeException e) {
                log.warn("worker image of project {}: {}", projectId, e.toString());
            }
        });
    }

    /** What {@link #onConventionChanged} does, here and now; for tests, which run with the loop off. */
    void changed(ConventionChanged event) {
        if (WorkConventions.WORKER_IMAGE.equals(event.key())) ensure(event.projectId(), true);
        else if (WorkConventions.EVIDENCE_DOCKER.equals(event.key())) ensure(event.projectId(), false);
    }
}
