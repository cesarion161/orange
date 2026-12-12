package com.ai.orange.inbox;

import static com.ai.orange.inbox.InboxDecisions.Act.ACT;
import static com.ai.orange.inbox.InboxDecisions.Act.FILE;
import static com.ai.orange.inbox.InboxDecisions.Act.FILE_WITH_ANSWER;
import static com.ai.orange.inbox.InboxDecisions.Subject.PLAN;
import static com.ai.orange.inbox.InboxDecisions.Subject.TASK;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.chat.CriticalActions;
import com.ai.orange.run.RunOutcome;
import org.junit.jupiter.api.Test;

/** The pure rules of orange deciding its own inbox (inbox spec §6, §12.4): when it acts and when it files. */
class InboxDecisionsTest {

    static RunOutcome.Decision answer(String a, double confidence) {
        return new RunOutcome.Decision(RunOutcome.Decision.ANSWER, a, confidence, "fits the goals");
    }

    @Test
    void highConfidenceAnswerActs() {
        assertThat(InboxDecisions.judge(PLAN, answer("approve", 0.9), 0.8, false)).isEqualTo(ACT);
        assertThat(InboxDecisions.judge(PLAN, answer("keep auth out of it", 0.8), 0.8, false)).isEqualTo(ACT);
        assertThat(InboxDecisions.judge(TASK, answer("retry with smaller steps", 0.95), 0.8, false)).isEqualTo(ACT);
    }

    @Test
    void lowConfidenceFilesWithAnswer() {
        assertThat(InboxDecisions.judge(PLAN, answer("approve", 0.3), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(TASK, answer("retry", 0.79), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
    }

    @Test
    void escalateFiles() {
        RunOutcome.Decision bare = new RunOutcome.Decision(RunOutcome.Decision.ESCALATE, null, 0.9, "unclear");
        RunOutcome.Decision proposed = new RunOutcome.Decision(RunOutcome.Decision.ESCALATE, "Probably approve.", 0.5, "x");
        assertThat(InboxDecisions.judge(PLAN, bare, 0.8, false)).isEqualTo(FILE);
        assertThat(InboxDecisions.judge(PLAN, proposed, 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(TASK, bare, 0.8, false)).isEqualTo(FILE);
        assertThat(InboxDecisions.judge(TASK, null, 0.8, false)).as("a run without a decision").isEqualTo(FILE);
    }

    @Test
    void approveOfPlanCarryingEvidenceWithNoneInForceIsCriticalAndFiled() {
        boolean critical = CriticalActions.forOrange(PLAN, "approve", false, true);
        assertThat(critical).isTrue();
        assertThat(InboxDecisions.judge(PLAN, answer("approve", 0.99), 0.8, critical)).isEqualTo(FILE_WITH_ANSWER);

        assertThat(CriticalActions.forOrange(PLAN, "approve", true, true)).as("evidence already in force").isFalse();
        assertThat(CriticalActions.forOrange(PLAN, "approve", false, false)).as("nothing proposed").isFalse();
        assertThat(CriticalActions.forOrange(PLAN, "keep it small", false, true)).as("a revision").isFalse();
        assertThat(CriticalActions.forOrange(TASK, "approve", false, true)).isFalse();
    }

    @Test
    void answerOutsideTheClosedListFiles() {
        assertThat(InboxDecisions.judge(TASK, answer("cancel", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(TASK, answer("archive", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(TASK, answer(" Cancel. ", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(TASK, answer("approve", 0.99), 0.8, false))
                .as("a task's answer is a note, not an approval").isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(PLAN, answer("drop", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(PLAN, answer("archive", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(PLAN, answer("no", 0.99), 0.8, false)).isEqualTo(FILE_WITH_ANSWER);
        assertThat(InboxDecisions.judge(PLAN, answer("  ", 0.99), 0.8, false)).isEqualTo(FILE);
    }

    @Test
    void reasonsOrangeCannotFixAreNeverDecided() {
        assertThat(InboxDecisions.fixable("failures", "it failed 3 times", "no_outcome")).isTrue();
        assertThat(InboxDecisions.fixable(null, "Which database?", null)).isTrue();
        assertThat(InboxDecisions.fixable("worktree_moved", "its branch moved", null)).isFalse();
        assertThat(InboxDecisions.fixable("failures", "it failed 3 times", "repo_unavailable")).isFalse();
        assertThat(InboxDecisions.fixable(null, "Integration failed: push rejected", null)).isFalse();
        assertThat(InboxDecisions.fixable(null, "Which database?", "repo_unavailable"))
                .as("an older run's trouble does not matter to a question").isTrue();
    }
}
