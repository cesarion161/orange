package com.ai.orange.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.planner.Plan;
import com.ai.orange.planner.PlanJson;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectFacts;
import com.ai.orange.project.SpaceItem;
import com.ai.orange.task.Task;
import com.ai.orange.task.TaskEvent;
import com.ai.orange.task.TaskStatus;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;

class DecidePromptTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-12T10:00:00Z");
    private final UUID runId = UUID.randomUUID();
    private final Project project = new Project(UUID.randomUUID(), "alpha", Project.ACTIVE, "A shop", NOW);

    @Test
    void agentTextIsFencedLast() {
        String plan = DecidePrompt.forPlan(plan(), planJson(), facts(), runId);
        String fence = DecidePrompt.fence(runId);
        assertThat(fence).startsWith("<<<").contains(runId.toString());
        assertFencedLast(plan, fence, "PLANNER-REASON");

        String task = DecidePrompt.forTask(task(), List.of(new TaskEvent(1, task().id(), "orange", "needs_human",
                JSONB.valueOf("{\"reason\":\"EVENT-TEXT\"}"), NOW)), "LAST-REPORT", facts(), runId);
        assertFencedLast(task, fence, "LAST-REPORT");
        assertThat(task.indexOf("EVENT-TEXT")).isGreaterThan(task.indexOf(fence));
    }

    @Test
    void planPromptListsTasksAndRequest() {
        String p = DecidePrompt.forPlan(plan(), planJson(), facts(), runId);
        assertThat(p).contains("Add a checkout page");          // the user's request
        assertThat(p).contains("Build the cart").contains("Build the checkout");
        assertThat(p).contains("cart → checkout");
        assertThat(p).contains("2 task(s)");
        assertThat(p).contains("approve");
    }

    @Test
    void aRevisionNoteIsFenced() {
        Plan p = plan();
        Plan revised = new Plan(p.id(), p.projectId(), p.request(), "NOTE-TEXT smaller steps", UUID.randomUUID(),
                p.status(), p.askFirst(), p.reason(), null, null, null, null, null, null, NOW, NOW);
        String prompt = DecidePrompt.forPlan(revised, planJson(), facts(), runId);
        assertFencedLast(prompt, DecidePrompt.fence(runId), "NOTE-TEXT");
        assertThat(prompt.indexOf("NOTE-TEXT")).as("after the fence's opening line")
                .isGreaterThan(prompt.indexOf(DecidePrompt.fence(runId) + "\n"));
    }

    @Test
    void aTaskOfNoProjectSaysSo() {
        String p = DecidePrompt.forTask(task(), List.of(), null,
                new ProjectFacts(null, List.of(), Map.of()), runId);
        assertThat(p).contains("belongs to no project");
        assertThat(p).contains("(no report)");
    }

    private void assertFencedLast(String prompt, String fence, String agentText) {
        int facts = prompt.indexOf("Ship by spring");
        int open = prompt.indexOf(fence);
        int close = prompt.lastIndexOf(fence);
        int text = prompt.indexOf(agentText);
        assertThat(facts).as("the project's facts are there").isPositive();
        assertThat(open).as("facts come first").isGreaterThan(facts);
        assertThat(close).isGreaterThan(open);
        assertThat(text).as("agent text sits inside the fence").isGreaterThan(open).isLessThan(close);
        assertThat(prompt.substring(close + fence.length()).strip()).as("nothing after the fence").isEmpty();
    }

    private ProjectFacts facts() {
        SpaceItem goal = new SpaceItem(UUID.randomUUID(), project.id(), null, null, SpaceItem.GOAL, null,
                JSONB.valueOf("{\"text\":\"Ship by spring\"}"), SpaceItem.ACTIVE, SpaceItem.USER, "u", null, null, NOW);
        Map<String, String> conventions = new LinkedHashMap<>();
        conventions.put("review", "\"risky\"");
        return new ProjectFacts(project, List.of(goal), conventions);
    }

    private Plan plan() {
        return new Plan(UUID.randomUUID(), project.id(), "Add a checkout page", null, null, Plan.DECIDING, true,
                "PLANNER-REASON", null, null, null, null, null, null, NOW, NOW);
    }

    private static PlanJson planJson() {
        return new PlanJson(List.of(
                new PlanJson.PlanTask("cart", "Build the cart", "A cart.", "implementer", null, null),
                new PlanJson.PlanTask("checkout", "Build the checkout", "Pay.", "implementer", null, null)),
                List.of(new PlanJson.PlanEdge("cart", "checkout")), null, null, true, "PLANNER-REASON");
    }

    private Task task() {
        return new Task(UUID.fromString("01900000-0000-7000-8000-0000000abcde"), "Fix login", "The login breaks.",
                "implementer", TaskStatus.NEEDS_HUMAN, 0, 2, null, null, null, null, null, JSONB.valueOf("{}"),
                NOW, NOW, project.id(), null, null, null);
    }
}
