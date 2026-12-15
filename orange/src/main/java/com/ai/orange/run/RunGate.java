package com.ai.orange.run;

import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Whether orange may start new work now: not while the scheduler is paused ({@link SchedulerPause}) and not while
 * a deploy holds it ({@link DeployHold}, R7 spec §5.5). Every place that starts nothing new on a pause asks this;
 * what words the pause or the hold asks each of them.
 */
@Component
public class RunGate {

    private final SchedulerPause pause;
    private final DeployHold hold;

    public RunGate(SchedulerPause pause, DeployHold hold) {
        this.pause = pause;
        this.hold = hold;
    }

    /** True while paused or held: nothing new starts. */
    public boolean blocked() {
        return pause.current().isPresent() || hold.current().isPresent();
    }

    /** The pause, for what words it. */
    public Optional<SchedulerPause.Pause> pause() {
        return pause.current();
    }

    /** The deploy hold, for what words it. */
    public Optional<DeployHold.Hold> hold() {
        return hold.current();
    }

    /**
     * {@code orange is deploying itself (deploy 0000cafe)}, or for a deploy whose rollback failed
     * {@code a failed rollback (deploy 0000cafe) holds orange until orange_resume}.
     */
    public static String words(DeployHold.Hold h) {
        String id = short8(h.deployId().toString());
        return h.rollbackFailed() ? "a failed rollback (deploy " + id + ") holds orange until orange_resume"
                : "orange is deploying itself (deploy " + id + ")";
    }

    /** What a resume that lifted a failed deploy's hold says. */
    public static String liftedWords(java.util.UUID deployId) {
        return "lifted the hold of deploy " + short8(deployId.toString())
                + ", whose rollback failed: new work starts again; check that orange runs the version you expect";
    }

    /** The last 8 characters of an id, as orange shows ids. */
    public static String short8(String id) {
        return id.length() <= 8 ? id : id.substring(id.length() - 8);
    }
}
