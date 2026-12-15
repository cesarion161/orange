package com.ai.orange.deploy;

import com.ai.orange.listener.PgNotificationEvent;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunRepository;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The drain (R7 spec §5.5, D3): a {@code built} deploy sets the {@linkplain DeployHold deploy hold}, so nothing new
 * starts, and is {@code draining} until no run is running (its own build aside) or {@code orange.deploy.drain-max}
 * has passed since the hold was set; then it is {@code ready} for the supervisor. Running runs are never stopped:
 * an integrate in flight finishes first. After the cap the runs still running are left to the restart, which reaps
 * them as {@code coordinator_restart}. The user's pause does not stop the drain.
 *
 * <p>Setting the hold and counting the running runs are two transactions: the count only runs once the hold is
 * committed, under the gate's lock ({@link DeployHold#lockExclusive}), so a scheduler pass that read no hold
 * either claimed before (and its run is counted) or sees the hold and claims nothing.
 *
 * <p>The drain is checked by a sweep every {@value #SWEEP_MS} ms, and at once when a run's status changes while a
 * deploy drains. The hold outlives a restart (it is a row): at start a draining deploy goes on waiting, and a hold
 * whose deploy is over is deleted.
 */
@Component
public class DeployDrain implements DeployStep {

    private static final Logger log = LoggerFactory.getLogger(DeployDrain.class);
    static final long SWEEP_MS = 10_000;
    /**
     * Runs the drain does not wait for: chat replies and briefs are short and safe to cut, and the restart reaps them
     * ({@code coordinator_restart}, which does not count).
     */
    static final java.util.Set<com.ai.orange.run.RunKind> UNCOUNTED =
            java.util.Set.of(com.ai.orange.run.RunKind.CHAT, com.ai.orange.run.RunKind.BRIEF);

    private final DeployRepository deploys;
    private final RunRepository runs;
    private final DeployHold hold;
    private final DeployProperties props;
    private final ObjectProvider<DeployService> service;
    /** Whether a deploy of this instance's knowing drains: only then does a run's change wake the sweep. */
    private volatile boolean draining;
    private final AtomicBoolean sweeping = new AtomicBoolean();

    public DeployDrain(DeployRepository deploys, RunRepository runs, DeployHold hold, DeployProperties props,
                       ObjectProvider<DeployService> service) {
        this.deploys = deploys;
        this.runs = runs;
        this.hold = hold;
        this.props = props;
        this.service = service;
    }

    /** The same drain over another hold: what a new instance of orange would be (tests). */
    public DeployDrain restartedWith(DeployHold other) {
        return new DeployDrain(deploys, runs, other, props, service);
    }

    /** The same drain with other settings: an instance started with them (tests). */
    public DeployDrain with(DeployProperties other) {
        return new DeployDrain(deploys, runs, hold, other, service);
    }

    // ─────────────────────────── built → draining ───────────────────────────

    @Override
    public String from() {
        return Deploy.BUILT;
    }

    /**
     * Sets the hold (in the caller's transaction, with the move) and drains. Whether it is drained is looked at only
     * by a later advance ({@link #chains}), once the hold is committed and every claim sees it.
     */
    @Override
    public Optional<String> start(Deploy d) {
        if (!hold.set(d.id())) {
            deploys.note(d.id(), DeployService.FAILED_ROLLBACK_WAIT);
            return Optional.empty();
        }
        draining = true;
        log.info("deploy {}: built; nothing new starts while it drains", d.id());
        return Optional.of(Deploy.DRAINING);
    }

    @Override
    public boolean chains() {
        return false;
    }

    /** draining → ready, once drained. */
    @Component
    static class Drained implements DeployStep {

        private final DeployDrain drain;

        Drained(DeployDrain drain) {
            this.drain = drain;
        }

        @Override
        public String from() {
            return Deploy.DRAINING;
        }

        @Override
        public Optional<String> start(Deploy d) {
            return drain.drained(d);
        }
    }

    /**
     * {@code ready} when no run but the deploy's own build is running, or the cap has passed since the hold was set;
     * otherwise empty, to wait. A draining deploy without its hold (deleted by hand) gets it again, from now.
     */
    Optional<String> drained(Deploy d) {
        DeployHold.Hold h = hold.stored().filter(x -> d.id().equals(x.deployId())).orElse(null);
        if (h == null) {
            if (!hold.set(d.id())) {
                deploys.note(d.id(), DeployService.FAILED_ROLLBACK_WAIT);
                return Optional.empty();
            }
            h = hold.stored().orElseThrow();
        }
        draining = true;
        // No claim is half-way while the runs are counted: one that began before the hold was committed is counted.
        hold.lockExclusive();
        List<Run> running = runs.findRunning().stream().filter(r -> !r.id().equals(d.runId()))
                .filter(r -> !UNCOUNTED.contains(r.kind())).toList();
        if (running.isEmpty()) {
            log.info("deploy {}: drained; ready for the supervisor", d.id());
            return Optional.of(Deploy.READY);
        }
        Duration waited = Duration.between(h.since(), OffsetDateTime.now());
        if (waited.compareTo(props.drainMax()) >= 0) {
            String note = "ready after draining for " + minutes(waited) + " with " + running.size()
                    + (running.size() == 1 ? " run" : " runs") + " still running; the restart reaps "
                    + (running.size() == 1 ? "it" : "them");
            deploys.note(d.id(), note);
            log.warn("deploy {}: {}", d.id(), note);
            return Optional.of(Deploy.READY);
        }
        return Optional.empty();
    }

    // ─────────────────────────── the sweep ───────────────────────────

    @Scheduled(fixedDelay = SWEEP_MS, initialDelay = SWEEP_MS)
    void tick() {
        if (!props.scheduled()) return;
        if (!props.enabled()) {
            disabled();
            return;
        }
        sweep();
    }

    /**
     * {@code orange.deploy.enabled} is false: every deploy not yet in the supervisor's hands ends {@code dropped}
     * and its hold is lifted, so a deploy under way never holds orange for good. Never throws.
     */
    void disabled() {
        try {
            service.getObject().stopAll(DeployService.DISABLED_NOTE);
            hold.clearStale();
            // A deploying one is root's and goes on: if it never ends, the user still hears of it.
            service.getObject().checkStuck();
        } catch (RuntimeException e) {
            log.warn("deploy: could not drop the deploys of a disabled orange.deploy: {}", e.toString());
        }
    }

    /**
     * Deletes a stale hold, then takes every {@code built} and {@code draining} deploy on ({@link
     * DeployService#advance}), then files a {@code deploy_stuck} item for a deploy the supervisor has not
     * moved on ({@link DeployService#checkStuck}). Never throws.
     */
    public void sweep() {
        try {
            hold.clearStale();
            List<Deploy> pending = deploys.inStatus(List.of(Deploy.BUILT, Deploy.DRAINING));
            for (Deploy d : pending) {
                try {
                    service.getObject().advance(d.id());
                } catch (RuntimeException e) {
                    log.warn("deploy {}: could not take its drain on: {}", d.id(), e.toString());
                }
            }
            draining = !deploys.inStatus(List.of(Deploy.DRAINING)).isEmpty();
            service.getObject().checkStuck();
        } catch (RuntimeException e) {
            log.warn("deploy: the drain's sweep failed: {}", e.toString());
        }
    }

    /**
     * At start: a hold whose deploy is over (healthy, rolled back, gone) is deleted, so orange is never held for
     * good by a hold nobody cleared; a deploy still draining keeps its hold and goes on waiting at the next sweep.
     * With {@code orange.deploy.enabled} false every deploy up to {@code ready} is dropped first.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onStart() {
        if (!props.enabled()) disabled();
        try {
            hold.clearStale();
            draining = !deploys.inStatus(List.of(Deploy.DRAINING)).isEmpty();
            hold.stored().ifPresent(h -> log.info("deploy {} holds new work since {}", h.deployId(), h.since()));
        } catch (RuntimeException e) {
            log.warn("deploy: could not look at the deploy hold at start: {}", e.toString());
        }
    }

    /** A run's status changed while a deploy drains: look again now rather than at the next tick. */
    @EventListener
    void onNotification(PgNotificationEvent event) {
        if (!draining || !props.ticks() || !"run_changed".equals(event.channel())) return;
        if (!sweeping.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("deploy-drain").start(() -> {
            try {
                sweep();
            } finally {
                sweeping.set(false);
            }
        });
    }

    private static String minutes(Duration d) {
        long m = d.toMinutes();
        return m >= 1 ? m + " min" : d.toSeconds() + " s";
    }
}
