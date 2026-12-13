package com.ai.orange.run;

import com.ai.orange.harness.RunSpec;
import java.util.function.Consumer;

/** The package-private hooks of {@link WorkerRunner}, for tests in other packages. */
public final class WorkerRunnerHooks {

    private WorkerRunnerHooks() {}

    /** {@code hook} sees each run's spec just before it starts; null removes it. */
    public static void onStart(WorkerRunner runner, Consumer<RunSpec> hook) {
        runner.onStart = hook;
    }
}
