package com.ai.orange.images;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.images.WorkerImage.Variant;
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
 * The {@code worker_image_failed} item of a project (R5 spec §6.4): its worker image does not build. One per
 * variant: the plain image's, and under {@code evidence-docker} the docker variant's, which says so in its title
 * and its key. New failing inputs rewrite the variant's open item instead of filing another; a passing build of
 * that variant resolves it as orange, and never the other variant's.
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
     * Files the project's item of {@code row}'s variant for {@code row}, which failed, or rewrites the open one in
     * place (its key, urgency and push stay as they are). A new item's key carries the variant (when it is docker),
     * the inputs' hash and the time, so it never meets an item that was resolved before.
     */
    public void failed(Project p, WorkerImage row, String meanwhile) {
        String title = title(p, row.variant());
        String body = body(p, row, meanwhile);
        tx.executeWithoutResult(s -> {
            // Under the project's lock: two failures of one variant at once (a refusal and a build) file one item.
            projects.lock(p.id());
            Optional<AttentionItem> open = openItem(p.id(), row.variant());
            if (open.isPresent()) {
                attention.rewrite(open.get().id(), title, body);
                return;
            }
            attention.raise(KIND, key(p.id(), row.variant(), row.inputsHash(), Instant.now()), AttentionItem.NORMAL, p.id(), null,
                    title, body);
        });
    }

    /** Resolves the project's item of variant {@code v}, if one is open, as orange: {@code "built <tag>"}. */
    public void built(UUID projectId, Variant v, String tag) {
        for (AttentionItem item : unresolved(projectId)) {
            if (variantOf(item) == v) attention.resolveByKey(item.dedupeKey(), "orange", "built " + tag);
        }
    }

    /** Resolves the project's items of both variants, if any is open, as orange, saying why. */
    public void resolve(UUID projectId, String resolution) {
        for (AttentionItem item : unresolved(projectId)) attention.resolveByKey(item.dedupeKey(), "orange", resolution);
    }

    /** Resolves the project's item of variant {@code v}, if one is open, as orange, saying why. */
    public void resolve(UUID projectId, Variant v, String resolution) {
        for (AttentionItem item : unresolved(projectId)) {
            if (variantOf(item) == v) attention.resolveByKey(item.dedupeKey(), "orange", resolution);
        }
    }

    /** Whether one of the project's items is open (or acked). */
    public boolean open(UUID projectId) {
        return items.hasUnresolved(projectId, KIND);
    }

    /** Whether the project's item of variant {@code v} is open (or acked). */
    public boolean open(UUID projectId, Variant v) {
        return openItem(projectId, v).isPresent();
    }

    private Optional<AttentionItem> openItem(UUID projectId, Variant v) {
        return unresolved(projectId).stream().filter(i -> variantOf(i) == v).findFirst();
    }

    private List<AttentionItem> unresolved(UUID projectId) {
        return items.findUnresolved(Set.of(KIND)).stream().filter(i -> projectId.equals(i.projectId())).toList();
    }

    /** The variant whose item this is: its key says docker after the project, else it is the plain image's. */
    static Variant variantOf(AttentionItem item) {
        String docker = KIND + ":" + item.projectId() + ":" + Variant.DOCKER.dbValue() + ":";
        return item.dedupeKey() != null && item.dedupeKey().startsWith(docker) ? Variant.DOCKER : Variant.PLAIN;
    }

    static String key(UUID projectId, Variant v, String hash, Instant at) {
        String h = hash == null ? "" : hash.substring(0, Math.min(16, hash.length()));
        String variant = v == Variant.DOCKER ? Variant.DOCKER.dbValue() + ":" : "";
        return KIND + ":" + projectId + ":" + variant + h + ":" + at.toEpochMilli();
    }

    static String title(Project p, Variant v) {
        return p.name() + ": its worker image" + (v == Variant.DOCKER ? " with Docker (evidence-docker)" : "")
                + " does not build";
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
        if (!tail.isEmpty()) {
            // The log is the repo's text: a fence longer than any run of backticks in it, so none of it closes it.
            String fence = fence(tail);
            b.append("The end of its log:\n").append(fence).append('\n').append(tail).append('\n').append(fence)
                    .append('\n');
        }
        b.append("Meanwhile the project uses ").append(meanwhile == null ? NOTHING : meanwhile).append(".\n");
        b.append("To fix it: ").append(FIX).append('.');
        return b.toString();
    }

    /** A run of backticks longer than the longest in {@code text}, and at least three. */
    static String fence(String text) {
        int longest = 0;
        int run = 0;
        for (int i = 0; i < text.length(); i++) {
            run = text.charAt(i) == '`' ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        return "`".repeat(Math.max(3, longest + 1));
    }
}
