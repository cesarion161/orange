package com.ai.orange.run;

import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which queued runs start now (R5 spec, admission), a pure rule. In queue order (priority, then age), a run
 * that is not held starts when its kind has a free slot, the total has room (judge and decide runs pass a full
 * total: a session's stop hook, or what a decide run decides, waits on them, and they are seconds long), the sysbox slot is free if it needs it, and its memory fits the budget. A run whose memory does not fit
 * holds back every run below it that takes more than 1 GiB, so a heavy run is not starved by lighter ones; a
 * held run holds back nothing.
 */
public final class Admission {

    /** Runs this light still start below a heavy run that waits for room. */
    static final long LIGHT_BYTES = 1024L * 1024 * 1024;

    private Admission() {}

    /** A queued run, what it takes, and whether it waits for something else than room (an image, sysbox). */
    public record Candidate(QueuedRun run, Footprint f, boolean held) {}

    /**
     * @param usedBytes   the memory of the runs running now
     * @param budgetBytes the memory budget; 0 or less = no memory gate
     * @param sysboxBusy  whether the sysbox slot is taken
     * @param freeSlots   free slots per kind's pool (an evidence trial takes a verify slot)
     * @param freeTotal   room left under {@code max-concurrent}
     */
    public record State(long usedBytes, long budgetBytes, boolean sysboxBusy, Map<RunKind, Integer> freeSlots,
                        int freeTotal) {}

    /** The runs to start, in the order given. */
    public static List<UUID> pick(List<Candidate> queued, State s) {
        List<UUID> picked = new ArrayList<>();
        long used = s.usedBytes();
        boolean sysboxBusy = s.sysboxBusy();
        Map<RunKind, Integer> free = new EnumMap<>(RunKind.class);
        free.putAll(s.freeSlots());
        int freeTotal = s.freeTotal();
        boolean heavyWaits = false;
        for (Candidate c : queued) {
            if (c.held()) continue;
            RunKind kind = c.run().kind();
            RunKind pool = RunScheduler.pool(kind);
            boolean bypassesTotal = kind == RunKind.JUDGE || kind == RunKind.DECIDE;
            if (free.getOrDefault(pool, 0) <= 0) continue;
            if (!bypassesTotal && freeTotal <= 0) continue;
            if (c.f().sysbox() && sysboxBusy) continue;
            long bytes = c.f().memoryBytes();
            if (s.budgetBytes() > 0) {
                if (heavyWaits && bytes > LIGHT_BYTES) continue;
                // A run larger than the whole budget still starts on an empty host, or it would never start.
                boolean fits = used + bytes <= s.budgetBytes() || used == 0;
                if (!fits) {
                    heavyWaits |= bytes > LIGHT_BYTES;
                    continue;
                }
            }
            picked.add(c.run().id());
            used += bytes;
            free.merge(pool, -1, Integer::sum);
            if (!bypassesTotal) freeTotal--;
            if (c.f().sysbox()) sysboxBusy = true;
        }
        return picked;
    }
}
