package com.ai.orange.inbox;

import com.ai.orange.json.Json;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Optional;
import java.util.UUID;
import org.jooq.JSONB;

/**
 * What a {@code decide} run decides about, as its {@code runs.input}: {@code {"subject":"plan",
 * "plan_id":…}} or {@code {"subject":"task","task_id":…}}. A decide run never sets
 * {@code runs.task_id}: a task has at most one queued or running run, and a user's reopen must not
 * collide with orange deciding about it.
 *
 * @param subject {@link #PLAN} or {@link #TASK}
 * @param id      the plan's or the task's id
 */
public record DecideInput(String subject, UUID id) {

    public static final String PLAN = "plan";
    public static final String TASK = "task";
    /** The routing role of decide runs. */
    public static final String ROLE = "decide";
    /** Among decide runs only; they have a slot pool of their own. */
    public static final int PRIORITY = 10;

    public DecideInput {
        if (!PLAN.equals(subject) && !TASK.equals(subject)) throw new IllegalArgumentException("subject: " + subject);
        if (id == null) throw new IllegalArgumentException("id is null");
    }

    public static DecideInput plan(UUID planId) {
        return new DecideInput(PLAN, planId);
    }

    public static DecideInput task(UUID taskId) {
        return new DecideInput(TASK, taskId);
    }

    public boolean isPlan() {
        return PLAN.equals(subject);
    }

    public JSONB toJsonb() {
        return JSONB.valueOf(Json.mapper().createObjectNode().put("subject", subject)
                .put(isPlan() ? "plan_id" : "task_id", id.toString()).toString());
    }

    /** Queues a {@code decide} run about this subject; the scheduler starts it in a decide slot. */
    public Run queue(RunRepository runs) {
        return runs.queueDetached(RunKind.DECIDE, ROLE, PRIORITY, toJsonb());
    }

    /**
     * As {@link #queue(RunRepository)}, with more of what the decision is about in the input ({@code extra}:
     * for a task, the stuck episode's event and why it is stuck).
     */
    public Run queue(RunRepository runs, ObjectNode extra) {
        ObjectNode in = Json.mapper().createObjectNode().put("subject", subject)
                .put(isPlan() ? "plan_id" : "task_id", id.toString());
        if (extra != null) extra.properties().forEach(e -> {
            if (!in.has(e.getKey())) in.set(e.getKey(), e.getValue());
        });
        return runs.queueDetached(RunKind.DECIDE, ROLE, PRIORITY, JSONB.valueOf(in.toString()));
    }

    /** The input's {@code key} of {@code run}, or null. */
    public static JsonNode input(Run run, String key) {
        if (run == null || run.input() == null) return null;
        try {
            JsonNode v = Json.mapper().readTree(run.input().data()).get(key);
            return v == null || v.isNull() ? null : v;
        } catch (Exception e) {
            return null;
        }
    }

    /** The subject of {@code run}; empty when it is not a decide run or its input does not say. */
    public static Optional<DecideInput> of(Run run) {
        if (run == null || run.kind() != RunKind.DECIDE || run.input() == null) return Optional.empty();
        try {
            JsonNode in = Json.mapper().readTree(run.input().data());
            String subject = in.path("subject").asText("");
            String id = in.path(PLAN.equals(subject) ? "plan_id" : "task_id").asText("");
            return Optional.of(new DecideInput(subject, UUID.fromString(id)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
