package com.ai.orange.images;

import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.task.TaskRepository;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps the host's disk (R5 spec §8), daily: removes the project images nothing needs, prunes what Docker leaves
 * behind and empties the registry mirror's data when it grows past its cap. Only tags that are
 * {@code worker_images} rows are ever removed; the default worker image, the builder and the registry are not.
 */
@Component
public class ImageRetention {

    private static final Logger log = LoggerFactory.getLogger(ImageRetention.class);
    private static final Duration DOCKER_WAIT = Duration.ofMinutes(5);
    private static final String TAG_PREFIX = "orange-project-";

    private final WorkerImageRepository images;
    private final ProjectRepository projects;
    private final TaskRepository tasks;
    private final ContainerRuntime containers;
    private final ImagesProperties props;
    private final RunsProperties runsProps;

    public ImageRetention(WorkerImageRepository images, ProjectRepository projects, TaskRepository tasks,
                          ContainerRuntime containers, ImagesProperties props, RunsProperties runsProps) {
        this.images = images;
        this.projects = projects;
        this.tasks = tasks;
        this.containers = containers;
        this.props = props;
        this.runsProps = runsProps;
    }

    /**
     * The rows whose images go. Only {@code ready} rows have an image. Per project and variant the base's wanted
     * row (if ready) and the newest ready base row before it stay whatever the budget, unless the project is
     * archived. A candidate stays while its task is open and goes with its task, or when unused for
     * {@code unusedAfter}. Other images go after {@code unusedAfter} unused; over {@code maxDisk} the least
     * recently used that may go do, until under.
     *
     * @param sizes         bytes by tag; a tag it lacks counts as nothing
     * @param projectStatus status by project id
     * @param openTasks     tasks that are not integrated, failed or cancelled
     */
    public static List<WorkerImage> plan(List<WorkerImage> rows, Map<String, Long> sizes,
                                         Map<UUID, String> projectStatus, Set<UUID> openTasks, Instant now,
                                         long maxDisk) {
        return plan(rows, sizes, projectStatus, openTasks, now, maxDisk, Duration.ofDays(7));
    }

    static List<WorkerImage> plan(List<WorkerImage> rows, Map<String, Long> sizes,
                                  Map<UUID, String> projectStatus, Set<UUID> openTasks, Instant now,
                                  long maxDisk, Duration unusedAfter) {
        Set<UUID> keep = new HashSet<>();
        Map<String, List<WorkerImage>> bases = new LinkedHashMap<>();
        for (WorkerImage r : rows) {
            if (r.taskId() != null || WorkerImage.REMOVED.equals(r.status())) continue;
            if (Project.ARCHIVED.equals(projectStatus.get(r.projectId()))) continue;
            bases.computeIfAbsent(r.projectId() + "/" + r.variant(), k -> new ArrayList<>()).add(r);
        }
        Comparator<WorkerImage> newest = Comparator
                .comparing(WorkerImage::currentAt, Comparator.nullsFirst(Comparator.<java.time.OffsetDateTime>naturalOrder()))
                .thenComparing(WorkerImage::createdAt).thenComparing(WorkerImage::id).reversed();
        for (List<WorkerImage> group : bases.values()) {
            group.sort(newest);
            // The wanted row heads the list; if it is not ready the newest ready ones stay current instead.
            List<WorkerImage> ready = group.stream().filter(r -> WorkerImage.READY.equals(r.status())).toList();
            ready.stream().limit(2).forEach(r -> keep.add(r.id()));
        }

        List<WorkerImage> go = new ArrayList<>();
        List<WorkerImage> stay = new ArrayList<>();
        Set<UUID> protectedFromBudget = new HashSet<>(keep);
        for (WorkerImage r : rows) {
            if (!WorkerImage.READY.equals(r.status())) continue;
            boolean unused = unusedSince(r).isBefore(now.minus(unusedAfter));
            boolean goes;
            if (keep.contains(r.id())) goes = false;
            else if (r.taskId() != null) {
                boolean open = openTasks.contains(r.taskId());
                goes = !open || unused;
                if (open) protectedFromBudget.add(r.id());
            } else goes = unused;
            (goes ? go : stay).add(r);
        }
        long total = stay.stream().mapToLong(r -> sizes.getOrDefault(r.tag(), 0L)).sum();
        List<WorkerImage> lru = stay.stream().filter(r -> !protectedFromBudget.contains(r.id()))
                .sorted(Comparator.comparing(ImageRetention::unusedSince)).toList();
        for (WorkerImage r : lru) {
            if (total <= maxDisk) break;
            go.add(r);
            total -= sizes.getOrDefault(r.tag(), 0L);
        }
        return go;
    }

    private static Instant unusedSince(WorkerImage r) {
        return (r.lastUsedAt() != null ? r.lastUsedAt() : r.createdAt()).toInstant();
    }

    public static boolean mirrorOverCap(long bytes, long cap) {
        return bytes > cap;
    }

    /** Daily housekeeping; does nothing in process mode. Never throws. */
    public void run() {
        if (!containers.enabled()) return;
        try {
            removeImages();
            prune(List.of("image", "prune", "-f"));
            prune(List.of("builder", "prune", "-f"));
            prune(List.of("container", "prune", "-f", "--filter", "label=orange.run"));
            capMirror();
        } catch (RuntimeException e) {
            log.warn("image retention: {}", e.toString());
        }
    }

    private void removeImages() {
        List<WorkerImage> rows = images.findAll();
        Map<String, Long> sizes = new HashMap<>();
        for (WorkerImage r : rows) {
            if (!WorkerImage.READY.equals(r.status())) continue;
            ContainerRuntime.Result res = containers.call(
                    List.of("image", "inspect", "--format", "{{.Size}}", r.tag()), DOCKER_WAIT);
            if (res.exitCode() != 0) continue;
            try {
                sizes.put(r.tag(), Long.parseLong(res.output().strip()));
            } catch (NumberFormatException ignored) {
                // not a size: counts as nothing
            }
        }
        Map<UUID, String> status = new HashMap<>();
        for (Project p : projects.findAll()) status.put(p.id(), p.status());
        List<WorkerImage> go = plan(rows, sizes, status, tasks.openIds(), Instant.now(),
                props.maxDisk().toBytes(), props.unusedAfter());
        for (WorkerImage r : go) {
            // Only a tag orange built is ever removed.
            if (r.tag() == null || !r.tag().startsWith(TAG_PREFIX)) continue;
            ContainerRuntime.Result res = containers.call(List.of("rmi", r.tag()), DOCKER_WAIT);
            if (res.exitCode() == 0 || res.output().contains("No such image")) {
                images.markRemoved(r.id());
                log.info("image retention: removed {}", r.tag());
            } else {
                log.info("image retention: kept {}: {}", r.tag(), res.output().strip());
            }
        }
    }

    private void prune(List<String> args) {
        ContainerRuntime.Result res = containers.call(args, DOCKER_WAIT);
        if (res.exitCode() != 0) log.warn("docker {} failed: {}", String.join(" ", args), res.output().strip());
    }

    private void capMirror() {
        Path dir = props.mirrorDir();
        String name = props.mirrorContainer();
        if (dir == null || dir.toString().isBlank() || name == null || name.isBlank()) return;
        Path root = dir.toAbsolutePath().normalize();
        if (root.getParent() == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            log.warn("image retention: the mirror directory {} is not usable, left alone", root);
            return;
        }
        long bytes = sizeOf(root);
        if (!mirrorOverCap(bytes, props.mirrorMax().toBytes())) return;
        log.info("image retention: the mirror holds {} bytes, over its cap: emptying it", bytes);
        containers.call(List.of("stop", name), DOCKER_WAIT);
        try {
            deleteContents(root);
        } catch (IOException e) {
            log.warn("image retention: could not empty {}: {}", root, e.getMessage());
        } finally {
            containers.call(List.of("start", name), DOCKER_WAIT);
        }
    }

    static long sizeOf(Path root) {
        AtomicLong total = new AtomicLong();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (a.isRegularFile()) total.addAndGet(a.size());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("image retention: could not measure {}: {}", root, e.getMessage());
        }
        return total.get();
    }

    /** Deletes what is under {@code root}, never {@code root} itself; links are deleted, never followed. */
    static void deleteContents(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                if (!d.equals(root)) Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    @Scheduled(fixedDelayString = "24h", initialDelayString = "30m")
    void scheduled() {
        if (runsProps.loopEnabled()) run();
    }
}
