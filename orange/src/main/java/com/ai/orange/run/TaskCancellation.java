package com.ai.orange.run;

import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.task.StuckBranches;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskRepository;
import com.ai.orange.task.TaskStatus;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cancels a task and everything it has in flight, and resolves what it asked of the user. The task moves to {@code cancelled} first,
 * under its row lock and together with its queued runs, so the reactor (which takes the same lock)
 * can never queue a fresh run in between; then a running agent is killed. Executors that pick up
 * a run of an ended task finish it {@code cancelled} without doing its work.
 */
@Component
public class TaskCancellation {

    private final TaskRepository tasks;
    private final RunRepository runs;
    private final WorkerRunner runner;
    private final AttentionRepository attention;
    private final StuckBranches stuckBranches;
    private final TransactionTemplate tx;

    public TaskCancellation(TaskRepository tasks, RunRepository runs, WorkerRunner runner,
                            AttentionRepository attention, StuckBranches stuckBranches,
                            PlatformTransactionManager txManager) {
        this.attention = attention;
        this.stuckBranches = stuckBranches;
        this.tasks = tasks;
        this.runs = runs;
        this.runner = runner;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * @return the task as it was before the cancel (empty when it does not exist); a task that was
     *         already terminal is left as it is
     */
    public Optional<Task> cancel(UUID taskId) {
        return cancel(taskId, "user");
    }

    /** As {@link #cancel(UUID)}, recording {@code by} (the user, or the user through a chat) as who resolved its items. */
    public Optional<Task> cancel(UUID taskId, String by) {
        Optional<Task> before = tx.execute(status -> tasks.lockForUpdate(taskId).map(t -> {
            if (!t.status().isTerminal()) {
                tasks.transitionStatus(t.id(), t.status(), TaskStatus.CANCELLED);
                runs.cancelQueued(t.id());
                // Nothing is asked of the user about a cancelled task any more.
                attention.resolveForTask(t.id(), by, "cancelled");
            }
            return t;
        }));
        if (before != null && before.isPresent() && !before.get().status().isTerminal()) {
            runner.cancel(taskId);
            // A branch pushed while the task waited for a person goes with the task.
            stuckBranches.delete(before.get());
        }
        return before == null ? Optional.empty() : before;
    }
}
