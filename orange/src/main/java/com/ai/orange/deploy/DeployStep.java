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
     * Starts the step for {@code deploy}, which is in {@link #from()}: queues what it needs in the caller's
     * transaction and returns the status the deploy enters; empty leaves it where it is, for the next advance.
     */
    Optional<String> start(Deploy deploy);
}
