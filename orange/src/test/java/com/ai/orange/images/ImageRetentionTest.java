package com.ai.orange.images;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.Project;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImageRetentionTest {

    static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");
    static final long GB = 1_000_000_000L;
    static final UUID P = UUID.randomUUID();

    static OffsetDateTime ago(int days) {
        return NOW.minusSeconds(days * 86_400L).atOffset(ZoneOffset.UTC);
    }

    /** A ready row; {@code task} null for a base row, whose current_at is {@code currentDays} ago. */
    static WorkerImage row(String tag, UUID project, UUID task, int usedDays, Integer currentDays) {
        return new WorkerImage(UUID.randomUUID(), project, task, tag, Variant.PLAIN, tag, "convention", "x", null, "h",
                List.of(), WorkerImage.READY, 1, null, null, null, null, ago(usedDays),
                currentDays == null ? null : ago(currentDays), ago(usedDays), ago(usedDays));
    }

    static List<String> tags(List<WorkerImage> rows) {
        return rows.stream().map(WorkerImage::tag).toList();
    }

    static List<WorkerImage> plan(List<WorkerImage> rows, Map<String, Long> sizes, Map<UUID, String> st,
                                  Set<UUID> open, long max) {
        return ImageRetention.plan(rows, sizes, st, open, NOW, max);
    }

    static final Map<UUID, String> ACTIVE = Map.of(P, Project.ACTIVE);

    @Test
    void candidatesNeverCountAsCurrent() {
        UUID task = UUID.randomUUID();
        WorkerImage base = row("base", P, null, 30, 30);
        WorkerImage cand = row("cand", P, task, 30, 0);

        assertThat(tags(plan(List.of(base, cand), Map.of(), ACTIVE, Set.of(), 100 * GB))).containsExactly("cand");
    }

    @Test
    void currentAndOneBeforeStay() {
        WorkerImage a = row("a", P, null, 20, 20);
        WorkerImage b = row("b", P, null, 20, 10);
        WorkerImage c = row("c", P, null, 20, 1);

        assertThat(tags(plan(List.of(a, b, c), Map.of(), ACTIVE, Set.of(), 100 * GB))).containsExactly("a");
    }

    @Test
    void openTasksCandidateStays() {
        UUID task = UUID.randomUUID();
        WorkerImage cand = row("cand", P, task, 2, 0);
        assertThat(plan(List.of(cand), Map.of(), ACTIVE, Set.of(task), 100 * GB)).isEmpty();
    }

    @Test
    void closedTasksCandidateGoes() {
        UUID task = UUID.randomUUID();
        WorkerImage cand = row("cand", P, task, 1, 0);
        assertThat(tags(plan(List.of(cand), Map.of(), ACTIVE, Set.of(), 100 * GB))).containsExactly("cand");
    }

    @Test
    void candidateOlderThanSevenDaysGoes() {
        UUID task = UUID.randomUUID();
        WorkerImage cand = row("cand", P, task, 8, 0);
        assertThat(tags(plan(List.of(cand), Map.of(), ACTIVE, Set.of(task), 100 * GB))).containsExactly("cand");
    }

    @Test
    void unusedSevenDaysGo() {
        UUID other = UUID.randomUUID();
        WorkerImage current = row("cur", P, null, 30, 30);
        WorkerImage old = row("old", other, null, 8, 8);
        WorkerImage old2 = row("old2", other, null, 9, 9);
        WorkerImage old3 = row("old3", other, null, 10, 10);
        WorkerImage fresh = row("fresh", P, null, 1, 1);

        List<WorkerImage> go = plan(List.of(current, old, old2, old3, fresh), Map.of(),
                Map.of(P, Project.ACTIVE, other, Project.ACTIVE), Set.of(), 100 * GB);

        assertThat(tags(go)).containsExactly("old3");
    }

    @Test
    void archivedProjectsImagesGoAfterSevenDays() {
        UUID arch = UUID.randomUUID();
        WorkerImage stale = row("stale", arch, null, 8, 8);
        WorkerImage recent = row("recent", arch, null, 2, 2);

        assertThat(tags(plan(List.of(stale, recent), Map.of(), Map.of(arch, Project.ARCHIVED), Set.of(), 100 * GB)))
                .containsExactly("stale");
    }

    @Test
    void overBudgetLeastRecentlyUsedNonCurrentFirst() {
        UUID o = UUID.randomUUID();
        WorkerImage cur1 = row("cur1", P, null, 1, 1);
        WorkerImage cur2 = row("cur2", P, null, 2, 2);
        WorkerImage x = row("x", o, null, 3, 3);
        WorkerImage y = row("y", o, null, 4, 4);
        WorkerImage z = row("z", o, null, 6, 6);
        Map<String, Long> sizes = Map.of("cur1", 11 * GB, "cur2", 11 * GB, "x", 4 * GB, "y", 4 * GB, "z", 3 * GB);

        // 33 GB; the other project's two newest are its current ones, so only z is free to go: 30 GB.
        assertThat(tags(plan(List.of(cur1, cur2, x, y, z), sizes, Map.of(P, Project.ACTIVE, o, Project.ACTIVE),
                Set.of(), 30 * GB))).containsExactly("z");
        // Tighter: nothing but current ones are free, they stay.
        assertThat(tags(plan(List.of(cur1, cur2, x, y, z), sizes, Map.of(P, Project.ACTIVE, o, Project.ACTIVE),
                Set.of(), 1 * GB))).containsExactly("z");
    }

    @Test
    void mirrorOverCap() {
        assertThat(ImageRetention.mirrorOverCap(16 * GB, 15 * GB)).isTrue();
        assertThat(ImageRetention.mirrorOverCap(15 * GB, 15 * GB)).isFalse();
    }

    @Test
    void deleteContentsKeepsTheRootAndNeverFollowsLinks(@TempDir Path tmp) throws IOException {
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        Files.writeString(outside.resolve("keep"), "x");
        Path root = Files.createDirectory(tmp.resolve("mirror"));
        Files.createDirectories(root.resolve("a/b"));
        Files.writeString(root.resolve("a/b/f"), "data");
        Files.createSymbolicLink(root.resolve("link"), outside);

        ImageRetention.deleteContents(root);

        assertThat(root).isEmptyDirectory();
        assertThat(outside.resolve("keep")).exists();
    }

    @Test
    void anImageOfUnknownSizeIsNeverRemovedForTheBudget() {
        WorkerImage cur1 = row("cur1", P, null, 1, 1);
        WorkerImage cur2 = row("cur2", P, null, 2, 2);
        UUID o = UUID.randomUUID();
        WorkerImage a = row("a", o, null, 3, 3);
        WorkerImage b = row("b", o, null, 4, 4);
        WorkerImage unknown = row("unknown", o, null, 5, 5);

        assertThat(plan(List.of(cur1, cur2, a, b, unknown), Map.of("cur1", 20 * GB, "cur2", 20 * GB, "a", GB, "b", GB),
                Map.of(P, Project.ACTIVE, o, Project.ACTIVE), Set.of(), 1 * GB)).isEmpty();
    }

    @Test
    void mirrorDirGuards(@TempDir Path tmp) throws IOException {
        Path orange = Files.createDirectories(tmp.resolve("a/orange-root"));
        Path mirror = Files.createDirectories(tmp.resolve("a/mirror"));
        Path file = Files.writeString(tmp.resolve("a/file"), "x");
        Path link = Files.createSymbolicLink(tmp.resolve("a/link"), mirror);
        List<Path> roots = List.of(orange);

        assertThat(ImageRetention.mirrorDirRefusal(mirror, roots)).isEmpty();
        assertThat(ImageRetention.mirrorDirRefusal(Path.of("relative/dir/x"), roots)).contains("not an absolute path");
        assertThat(ImageRetention.mirrorDirRefusal(Path.of("/"), roots)).contains("too shallow");
        assertThat(ImageRetention.mirrorDirRefusal(Path.of("/home/orange"), roots)).contains("too shallow");
        assertThat(ImageRetention.mirrorDirRefusal(file, roots)).contains("not a directory");
        assertThat(ImageRetention.mirrorDirRefusal(link, roots)).contains("not a directory");
        assertThat(ImageRetention.mirrorDirRefusal(tmp.resolve("a"), roots)).isPresent(); // contains orange's root
        assertThat(ImageRetention.mirrorDirRefusal(Files.createDirectories(orange.resolve("sub")), roots))
                .isPresent(); // inside orange's root
    }
}
