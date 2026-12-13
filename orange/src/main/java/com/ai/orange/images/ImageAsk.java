package com.ai.orange.images;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The one {@code worker_image_failed} item of a project (R5 spec §6.4): its worker image does not build. New
 * failing inputs rewrite the open item instead of filing another; a passing build resolves it as orange.
 */
@Component
public class ImageAsk {

    public static final String KIND = AttentionItem.WORKER_IMAGE_FAILED;
    /** What the project uses while it has no ready image. */
    public static final String NOTHING = "nothing: its runs wait";
    static final String FIX = "fix .orange/worker.Dockerfile or the devcontainer, or set worker-image "
            + "(default releases the runs)";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm 'UTC'", Locale.ENGLISH);

    private final AttentionService attention;
    private final AttentionRepository items;
    private final ProjectRepository projects;
    private final TransactionTemplate tx;

    public ImageAsk(AttentionService attention, AttentionRepository items, ProjectRepository projects,
                    PlatformTransactionManager txManager) {
        this.attention = attention;
        this.items = items;
        this.projects = projects;
        this.tx = new TransactionTemplate(txManager);
    }

    /** {@code "still the image from <date>"} for the image the project keeps using, else {@link #NOTHING}. */
    public static String meanwhile(Optional<WorkerImage> current) {
        return current.map(c -> "still the image from " + DAY.format(c.createdAt().withOffsetSameInstant(ZoneOffset.UTC)))
                .orElse(NOTHING);
    }

    /**
     * Files the project's item for {@code row}, which failed, or rewrites the open one in place (its key, urgency and
     * push stay as they are). A new item's key carries the inputs' hash and the time, so it never meets an item that
     * was resolved before.
     */
    public void failed(Project p, WorkerImage row, String meanwhile) {
        String title = title(p);
        String body = body(p, row, meanwhile);
        tx.executeWithoutResult(s -> {
            // Under the project's lock: two failures at once (two variants, a refusal and a build) file one item.
            projects.lock(p.id());
            Optional<AttentionItem> open = openItem(p.id());
            if (open.isPresent()) {
                attention.rewrite(open.get().id(), title, body);
                return;
            }
            attention.raise(KIND, key(p.id(), row.inputsHash(), Instant.now()), AttentionItem.NORMAL, p.id(), null,
                    title, body);
        });
    }

    /** Resolves the project's item, if one is open, as orange: {@code "built <tag>"}. */
    public void built(UUID projectId, String tag) {
        resolve(projectId, "built " + tag);
    }

    /** Resolves the project's item, if one is open, as orange, saying why. */
    public void resolve(UUID projectId, String resolution) {
        for (AttentionItem item : items.findUnresolved(Set.of(KIND))) {
            if (projectId.equals(item.projectId())) attention.resolveByKey(item.dedupeKey(), "orange", resolution);
        }
    }

    /** Whether the project's item is open (or acked). */
    public boolean open(UUID projectId) {
        return items.hasUnresolved(projectId, KIND);
    }

    private Optional<AttentionItem> openItem(UUID projectId) {
        return items.findUnresolved(Set.of(KIND)).stream().filter(i -> projectId.equals(i.projectId())).findFirst();
    }

    static String key(UUID projectId, String hash, Instant at) {
        String h = hash == null ? "" : hash.substring(0, Math.min(16, hash.length()));
        return KIND + ":" + projectId + ":" + h + ":" + at.toEpochMilli();
    }

    static String title(Project p) {
        return p.name() + ": its worker image does not build";
    }

    /** What was built from what, the end of the log, what the project uses meanwhile, and the fix. */
    static String body(Project p, WorkerImage row, String meanwhile) {
        StringBuilder b = new StringBuilder("orange could not build the worker image of ").append(p.name())
                .append(" (").append(row.variant().dbValue()).append(", ").append(row.tag()).append(").\n");
        b.append("Built from: ").append(row.source() == null ? "?" : row.source())
                .append(", base ").append(row.baseRef() == null ? "?" : row.baseRef());
        if (row.headSha() != null && !row.headSha().isBlank()) {
            b.append(", at ").append(row.headSha(), 0, Math.min(8, row.headSha().length()));
        }
        b.append(".\n");
        List<String> notes = row.notes() == null ? List.of() : row.notes();
        if (!notes.isEmpty()) b.append("Notes: ").append(String.join("; ", notes)).append(".\n");
        if (WorkerImage.TRANSIENT.equals(row.failureKind())) {
            b.append("It failed ").append(row.attempts()).append(" times in a row, each time in a way that "
                    + "usually passes by itself (the network, a registry).\n");
        }
        String tail = ImageBuilder.lastLines(row.logTail(), ImageBuilder.LOG_TAIL_LINES);
        if (!tail.isEmpty()) b.append("The end of its log:\n```\n").append(tail).append("\n```\n");
        b.append("Meanwhile the project uses ").append(meanwhile == null ? NOTHING : meanwhile).append(".\n");
        b.append("To fix it: ").append(FIX).append('.');
        return b.toString();
    }
}
