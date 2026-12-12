package com.ai.orange.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.json.Json;
import com.ai.orange.planner.PlanApproval.Decision;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** orange's rule on whether a plan dispatches at once or asks first (remote-first spec §7.2). */
class PlanApprovalTest {

    private static PlanJson.PlanTask task(String key, Boolean risk, String riskReason) {
        return new PlanJson.PlanTask(key, "Task " + key, null, null, null, null, risk, null, null, riskReason);
    }

    private static PlanJson plan(boolean askFirst, String reason, PlanJson.PlanTask... tasks) {
        return new PlanJson(List.of(tasks), List.of(), null, null, askFirst, reason);
    }

    private static PlanJson safe(int n) {
        List<PlanJson.PlanTask> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) tasks.add(task("t" + i, false, null));
        return plan(false, null, tasks.toArray(PlanJson.PlanTask[]::new));
    }

    private static final PlanApproval.Evidence IN = PlanApproval.Evidence.IN_FORCE;

    private static Decision d(String convention, PlanApproval.Evidence e, PlanJson p) {
        return PlanApproval.decide(convention, e, p);
    }

    @Test
    void noEvidenceAndPlannerCommandsAsks() {
        PlanJson p = new PlanJson(List.of(task("a", false, null)), List.of(), null, null, false, null, null,
                List.of("./gradlew test"));
        assertThat(d("never", PlanApproval.Evidence.NONE, p))
                .isEqualTo(new Decision(PlanApproval.Outcome.ASK, "approving puts its proposed tests in force"));
    }

    @Test
    void noEvidenceAndNoCommandsAsks() {
        assertThat(d("auto", PlanApproval.Evidence.NONE, safe(1)))
                .isEqualTo(new Decision(PlanApproval.Outcome.ASK, "no tests in force yet"));
    }

    @Test
    void trialPendingWaits() {
        assertThat(d("auto", PlanApproval.Evidence.TRIAL_PENDING, safe(1)).outcome())
                .isEqualTo(PlanApproval.Outcome.WAIT_TRIAL);
    }

    @Test
    void alwaysAsks() {
        assertThat(d("always", IN, safe(1)))
                .isEqualTo(new Decision(PlanApproval.Outcome.ASK, "plan-approval is always"));
    }

    @Test
    void neverDispatches() {
        PlanJson risky = plan(true, "big change", task("a", true, "touches the migrations"));
        assertThat(d("never", IN, risky).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
    }

    @Test
    void askFirstGoesToADecision() {
        assertThat(d("auto", IN, plan(true, "the request is ambiguous", task("a", null, null))))
                .isEqualTo(new Decision(PlanApproval.Outcome.DECIDE, "the request is ambiguous"));
        assertThat(d("auto", IN, plan(true, "  ", task("a", null, null))))
                .isEqualTo(new Decision(PlanApproval.Outcome.DECIDE, "the planner asks first"));
    }

    @Test
    void riskyDispatches() {
        PlanJson risky = plan(false, null, task("a", false, null), task("b", true, "touches the migrations"));
        assertThat(d("auto", IN, risky).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
    }

    @Test
    void largeDispatches() {
        assertThat(d("auto", IN, safe(12)).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
    }

    @Test
    void blankConventionIsAuto() {
        assertThat(d(null, IN, safe(1)).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
        assertThat(d("  ", IN, safe(1)).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
        assertThat(d("sometimes", IN, safe(1)).outcome()).isEqualTo(PlanApproval.Outcome.DISPATCH);
        assertThat(d(" ALWAYS ", IN, safe(1)).ask()).isTrue();
    }

    @Test
    void thePlannersFieldsParseFromSnakeCase() throws Exception {
        PlanJson parsed = Json.mapper().readValue("""
                {"tasks":[{"key":"a","title":"A","risk":true,"risk_reason":"touches the migrations"}],
                 "edges":[],"ask_first":true,"reason":"the request is ambiguous"}
                """, PlanJson.class);
        assertThat(parsed.askFirst()).isTrue();
        assertThat(parsed.reason()).isEqualTo("the request is ambiguous");
        assertThat(parsed.tasks().getFirst().riskReason()).isEqualTo("touches the migrations");
        assertThat(Json.mapper().readValue("{\"tasks\":[]}", PlanJson.class).askFirst()).isFalse();
    }
}
