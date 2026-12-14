package com.ai.orange.harness;

import java.util.concurrent.CompletableFuture;

/** A started run. */
public interface RunHandle {

    /** Completes once the process has exited and its output has been fully read. */
    CompletableFuture<RunExit> exit();

    /**
     * Kills the run and every process it started (its container, when it has one). The first
     * reason given is the one reported.
     */
    void kill(String reason);

    boolean isAlive();

    /**
     * Whether orange's entrypoint printed the container's nonce as the first line of its stderr: then
     * the process's exit code is the command's, never docker's own. False for a process on the host.
     */
    default boolean nonceSeen() {
        return false;
    }

    /** The operating-system process id of the harness process; for a contained run, the docker client's. */
    long pid();
}
