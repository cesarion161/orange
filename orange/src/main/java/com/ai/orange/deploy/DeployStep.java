package com.ai.orange.deploy;

import java.util.Optional;

/**
 * One step of a deploy after its approval (R7 spec §5.1, §5.4, §5.5): the verify of a head nobody verified,
 * the build, the drain. {@link DeployService#advance} hands a deploy in status {@link #from()} to the step
 * that takes it from there, in its transaction and under the deploy's row lock, and moves the row to the
 * status the step returns. With no step for a status the deploy stays where it is.
 */
public interface DeployStep {

    /** The status this step takes a deploy on from (for the first step after approval: {@code approved}). */
    String from();

    /**
     * Starts the step for {@code deploy}, which is in {@link #from()}: it only queues what the step needs (a run, a
     * hold), in the caller's transaction, and does none of the work itself; it returns the status the deploy
     * enters, or empty to leave it where it is, for the next advance. It may run inside the user's answer to the
     * approval item: an exception rolls back only the step's own writes (a savepoint), and the deploy then enters
     * {@link #failedStatus()}.
     */
    Optional<String> start(Deploy deploy);

    /**
     * Whether {@link DeployService#advance} takes the status this step returns on in the same transaction. A step
     * whose effect must be committed before the next step looks (the drain's hold, which the scheduler must see
     * before the drain counts running runs) answers false; the next step then runs at a later advance.
     */
    default boolean chains() {
        return true;
    }

    /** The status a deploy enters when {@link #start} throws; null leaves it where it was, with a note. */
    default String failedStatus() {
        return null;
    }
}
