package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.run.Admission.Candidate;
import com.ai.orange.run.Admission.State;
import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Which queued runs start now: in order, within the slots, the memory budget and the one sysbox slot. */
class AdmissionTest {

    static final long GIB = 1024L * 1024 * 1024;
    static final long MIB = 1024L * 1024;
    static final long BUDGET = 5 * GIB;
    static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-13T10:00:00Z");

    private int age;

    Candidate candidate(RunKind kind, int priority, long bytes, boolean sysbox, boolean held) {
        QueuedRun run = new QueuedRun(UUID.randomUUID(), kind, priority, T0.plusSeconds(age++), null);
        return new Candidate(run, new Footprint(bytes, sysbox), held);
    }

    Candidate candidate(RunKind kind, long bytes) {
        return candidate(kind, 100, bytes, false, false);
    }

    static Map<RunKind, Integer> slots(int each) {
        Map<RunKind, Integer> m = new EnumMap<>(RunKind.class);
        for (RunKind k : RunKind.values()) m.put(k, each);
        return m;
    }

    static State state(long used) {
        return new State(used, BUDGET, false, slots(4), 6);
    }

    static List<UUID> ids(Candidate... cs) {
        return java.util.Arrays.stream(cs).map(c -> c.run().id()).toList();
    }

    @Test
    void aRunThatDoesNotFitWaits() {
        Candidate implement = candidate(RunKind.IMPLEMENT, 2560 * MIB);

        assertThat(Admission.pick(List.of(implement), state(3 * GIB))).isEmpty();
    }

    @Test
    void heavyHeadHoldsBackHeavierBelowButNotLight() {
        Candidate verify = candidate(RunKind.VERIFY, 3 * GIB);
        Candidate implement = candidate(RunKind.IMPLEMENT, 2560 * MIB);
        Candidate review = candidate(RunKind.DIFF_REVIEW, GIB);

        assertThat(Admission.pick(List.of(verify, implement, review), state(2560 * MIB)))
                .as("the implement would fit, but the verify at the head waits for that room")
                .containsExactly(review.run().id());
    }

    @Test
    void inPriorityOrder() {
        Candidate urgent = candidate(RunKind.IMPLEMENT, 10, GIB, false, false);
        Candidate later = candidate(RunKind.DIFF_REVIEW, 100, GIB, false, false);

        assertThat(Admission.pick(List.of(urgent, later), state(0))).containsExactly(ids(urgent, later).toArray(UUID[]::new));
    }

    @Test
    void sysboxSlotIsOne() {
        Candidate first = candidate(RunKind.IMAGE_BUILD, 40, 0, true, false);
        Candidate second = candidate(RunKind.IMAGE_BUILD, 40, 0, true, false);

        assertThat(Admission.pick(List.of(first, second), state(0))).containsExactly(first.run().id());
        assertThat(Admission.pick(List.of(first, second), new State(0, BUDGET, true, slots(4), 6))).isEmpty();
    }

    @Test
    void buildsBeforeEvidenceDocker() {
        Candidate build = candidate(RunKind.IMAGE_BUILD, 40, 3 * GIB, true, false);
        Candidate evidenceDocker = candidate(RunKind.VERIFY, 100, 4 * GIB, true, false);

        assertThat(Admission.pick(List.of(build, evidenceDocker), new State(0, 0, false, slots(4), 6)))
                .containsExactly(build.run().id());
    }

    @Test
    void heldRunsAreSkippedNotBlocking() {
        Candidate held = candidate(RunKind.VERIFY, 100, 3 * GIB, false, true);
        Candidate implement = candidate(RunKind.IMPLEMENT, 2560 * MIB);

        assertThat(Admission.pick(List.of(held, implement), state(2 * GIB))).containsExactly(implement.run().id());
    }

    @Test
    void noBudgetMeansNoMemoryGate() {
        Candidate a = candidate(RunKind.IMPLEMENT, 2560 * MIB);
        Candidate b = candidate(RunKind.IMPLEMENT, 2560 * MIB);
        Candidate c = candidate(RunKind.VERIFY, 4 * GIB);

        assertThat(Admission.pick(List.of(a, b, c), new State(64 * GIB, 0, false, slots(4), 6)))
                .containsExactly(ids(a, b, c).toArray(UUID[]::new));
    }

    @Test
    void kindSlotsAndTotalStillApply() {
        Map<RunKind, Integer> slots = slots(4);
        slots.put(RunKind.IMPLEMENT, 1);
        slots.put(RunKind.VERIFY, 2);
        Candidate i1 = candidate(RunKind.IMPLEMENT, 0);
        Candidate i2 = candidate(RunKind.IMPLEMENT, 0);
        Candidate trial = candidate(RunKind.EVIDENCE_TRIAL, 0);
        Candidate v1 = candidate(RunKind.VERIFY, 0);
        Candidate v2 = candidate(RunKind.VERIFY, 0);
        Candidate judge = candidate(RunKind.JUDGE, 0);
        Candidate decide = candidate(RunKind.DECIDE, 0);

        // A trial takes a verify slot; three in all; judge and decide pass the full total.
        assertThat(Admission.pick(List.of(i1, i2, trial, v1, v2, judge, decide), new State(0, 0, false, slots, 3)))
                .containsExactly(ids(i1, trial, v1, judge, decide).toArray(UUID[]::new));
    }

    @Test
    void aRunLargerThanTheBudgetStartsOnlyOnAnEmptyHost() {
        Candidate huge = candidate(RunKind.VERIFY, 6 * GIB);
        Candidate light = candidate(RunKind.DIFF_REVIEW, GIB);

        assertThat(Admission.pick(List.of(huge), state(0))).as("else it would never start")
                .containsExactly(huge.run().id());
        assertThat(Admission.pick(List.of(huge, light), state(GIB / 2)))
                .as("anything running: it waits, and lighter runs still start").containsExactly(light.run().id());
        Candidate next = candidate(RunKind.IMPLEMENT, 2560 * MIB);
        assertThat(Admission.pick(List.of(huge, next), state(0))).as("it took the host")
                .containsExactly(huge.run().id());
    }
}
