package com.ai.orange.run;

import com.ai.orange.listener.PgNotificationEvent;
import com.ai.orange.project.WorkConventions;
import com.ai.orange.run.RunFootprints.Footprint;
import com.ai.orange.run.RunRepository.QueuedRun;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Starts queued runs (R5 spec, admission): in queue order (priority, then age), per kind up to its slots, in all
 * up to {@code max-concurrent} (judge and decide runs pass it), one sysbox container at a time
 * ({@code slots.sysbox}), and within the memory budget ({@link Admission}); a run that waits for its project's
 * image or for sysbox ({@link RunHolds}) stays queued. Each claimed run executes on its own virtual thread. The
 * counts are this instance's own; plan and brief runs, started directly ({@link WorkerRunner#runDirect}), take
 * no slot, but a running plan's memory counts; an evidence trial takes a verify slot. {@code run_queued},
 * {@code image_changed} and every run's end wake it.
 */
@Component
public class RunScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);
    /** How many queued runs one fill looks at. */
    static final int QUEUE_WINDOW = 200;

    private final RunRepository runs;
    private final RunExecutors executors;
    private final RunsProperties props;
    private final SchedulerPause pause;
    private final RunGate gate;
    private final DeployHold hold;
    private final TransactionTemplate claimTx;
    private final RunFootprints footprints;
    private final RunHolds holds;
    private final WorkConventions work;
    private final Map<RunKind, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();
    /** What each run this instance started takes, until it ends. */
    private final Map<UUID, Footprint> running = new ConcurrentHashMap<>();
    /** Why each held queued run waits, as last logged. */
    private final Map<UUID, String> holdReasons = new ConcurrentHashMap<>();

    public RunScheduler(RunRepository runs, RunExecutors executors, RunsProperties props, SchedulerPause pause,
                        RunGate gate, DeployHold hold, RunFootprints footprints, RunHolds holds, WorkConventions work,
                        PlatformTransactionManager txManager) {
        this.runs = runs;
        this.executors = executors;
        this.props = props;
        this.pause = pause;
        this.gate = gate;
        this.hold = hold;
        this.claimTx = new TransactionTemplate(txManager);
        this.footprints = footprints;
        this.holds = holds;
        this.work = work;
    }

    /** Claims and starts the queued runs {@link Admission} picks. */
    public synchronized void fillSlots() {
        if (gate.blocked()) return;
        // One pass admits one sysbox run; another pass only when there are more sysbox slots.
        while (fillOnce()) {
            if (sysboxInFlight() >= props.sysboxSlots()) break;
        }
    }

    /** @return whether it started a sysbox run */
    private boolean fillOnce() {
        List<QueuedRun> queued = runs.queuedInOrder(QUEUE_WINDOW);
        if (queued.isEmpty()) return false;
        Map<UUID, Boolean> evidenceDocker = new HashMap<>();
        Map<HoldKey, Optional<String>> held = new HashMap<>();
        Map<UUID, Footprint> byId = new HashMap<>();
        List<Admission.Candidate> candidates = new ArrayList<>();
        for (QueuedRun r : queued) {
            if (executors.forKind(r.kind()).isEmpty()) continue;
            boolean docker = r.projectId() != null && (r.kind() == RunKind.VERIFY || r.kind() == RunKind.EVIDENCE_TRIAL)
                    && footprints.contained()
                    && evidenceDocker.computeIfAbsent(r.projectId(), work::evidenceDocker);
            Footprint f = footprints.of(r.kind(), docker);
            // A verify's hold is its own (R5 final re-review N1): one that starts from its task's candidate image
            // is not held where the project's other verifies are, so no verify decides for another.
            Optional<String> why = held.computeIfAbsent(
                    new HoldKey(r.projectId(), r.kind(), f, r.kind() == RunKind.VERIFY ? r.id() : null),
                    k -> holds.held(r, f));
            noteHold(r, why);
            byId.put(r.id(), f);
            candidates.add(new Admission.Candidate(r, f, why.isPresent()));
        }
        // Runs that left the queue are forgotten.
        if (queued.size() < QUEUE_WINDOW) {
            holdReasons.keySet().retainAll(byId.keySet());
        }
        boolean sysboxStarted = false;
        for (UUID id : Admission.pick(candidates, state())) {
            Optional<Run> run = claim(id);
            if (run.isEmpty()) continue; // a cancel or another claim came first
            Footprint f = byId.get(id);
            start(executors.forKind(run.get().kind()).orElseThrow(), run.get(), f);
            sysboxStarted |= f.sysbox();
        }
        return sysboxStarted;
    }

    /**
     * Claims run {@code id} unless a deploy holds new work: under the gate's shared lock, so a hold set meanwhile
     * is seen here or waits for this claim to commit, and the drain then counts the run (R7 spec §5.5).
     */
    Optional<Run> claim(UUID id) {
        return claimTx.execute(s -> {
            hold.lockShared();
            if (hold.current().isPresent()) return Optional.<Run>empty();
            return runs.claim(id, props.workerId(), props.leaseTtl());
        });
    }

    /** Logs a run's hold when its reason changes, not at every fill. */
    private void noteHold(QueuedRun r, Optional<String> why) {
        String before = why.isPresent() ? holdReasons.put(r.id(), why.get()) : holdReasons.remove(r.id());
        if (why.isPresent() && !why.get().equals(before)) {
            log.info("{} run {} waits: {}", r.kind().dbValue(), r.id(), why.get());
        } else if (why.isEmpty() && before != null) {
            log.info("{} run {} no longer waits ({})", r.kind().dbValue(), r.id(), before);
        }
    }

    /** What decides a hold: per project, kind and footprint; per run for a verify ({@code runId}, else null). */
    private record HoldKey(UUID projectId, RunKind kind, Footprint f, UUID runId) {}

    /** What is free now: slots per pool, the total, the sysbox slot and the memory budget. */
    private Admission.State state() {
        Map<RunKind, Integer> free = new EnumMap<>(RunKind.class);
        for (RunKind k : RunKind.values()) free.put(k, props.slots(k) - counter(k).get());
        long budget = footprints.budgetBytes();
        long used = running.values().stream().mapToLong(Footprint::memoryBytes).sum();
        if (budget > 0) {
            // Runs started directly (a plan) are no slot's, but their containers take memory all the same.
            for (Run r : runs.findRunning()) {
                if (props.workerId().equals(r.workerId()) && !running.containsKey(r.id())) {
                    used += footprints.of(r.kind(), false).memoryBytes();
                }
            }
        }
        return new Admission.State(used, budget, sysboxInFlight() >= props.sysboxSlots(), free,
                props.maxConcurrent() - total.get());
    }

    private int sysboxInFlight() {
        return (int) running.values().stream().filter(Footprint::sysbox).count();
    }

    /** The kind whose slots a run takes: an evidence trial takes a verify slot. */
    static RunKind pool(RunKind kind) {
        return kind == RunKind.EVIDENCE_TRIAL ? RunKind.VERIFY : kind;
    }

    /** Runs of {@code kind} this instance is executing now (verify includes evidence trials). */
    public int inFlight(RunKind kind) {
        return counter(kind).get();
    }

    private void start(RunExecutor executor, Run run, Footprint f) {
        running.put(run.id(), f);
        counter(pool(run.kind())).incrementAndGet();
        total.incrementAndGet();
        log.info("starting {} run {} for task {}", run.kind().dbValue(), run.id(), run.taskId());
        Thread.ofVirtual().name("run-" + run.kind().dbValue() + "-" + run.id()).start(() -> {
            try {
                executor.execute(run);
            } catch (Throwable t) {
                // An executor should never throw; if one does, the run would otherwise sit running until
                // its lease expired, and the same failure would recur at once, so the scheduler pauses.
                log.error("{} run {} failed in its executor: {}", run.kind().dbValue(), run.id(), t.toString(), t);
                try {
                    if (runs.finish(run.id(), RunStatus.FAILED, "start_failed", BigDecimal.ZERO, 0, 0, 0, null)) {
                        pause.pause("start_failed", null);
                    }
                } catch (RuntimeException e) {
                    log.warn("could not mark run {} failed: {}", run.id(), e.getMessage());
                }
            } finally {
                counter(pool(run.kind())).decrementAndGet();
                total.decrementAndGet();
                running.remove(run.id());
                if (props.loopEnabled()) wake();
            }
        });
    }

    @Scheduled(fixedDelayString = "${orange.runs.scheduler-poll:5s}")
    void poll() {
        if (props.loopEnabled()) fillSafely();
    }

    @EventListener
    void onNotification(PgNotificationEvent event) {
        if (props.loopEnabled()
                && ("run_queued".equals(event.channel()) || "image_changed".equals(event.channel()))) {
            wake();
        }
    }

    private void wake() {
        Thread.ofVirtual().name("fill-slots").start(this::fillSafely);
    }

    private void fillSafely() {
        try {
            fillSlots();
        } catch (RuntimeException e) {
            log.warn("filling run slots failed: {}", e.toString());
        }
    }

    private AtomicInteger counter(RunKind kind) {
        return inFlight.computeIfAbsent(kind, k -> new AtomicInteger());
    }
}
