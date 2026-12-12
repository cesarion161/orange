package com.ai.orange.planner;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param outputRoot directory under which each planner run gets its own {@code <plan-id>/} subdir
 *                   (cwd of the planner agent). Kept after the run for inspection. The run's
 *                   timeout is the {@code plan} kind's, {@code orange.runs.timeouts.plan}.
 * @param askAboveTasks no longer asks: a plan's size alone never sends it to the user (orange decides
 *                      its own inbox); the brief shows how large a plan was
 */
@ConfigurationProperties(prefix = "orange.planner")
public record PlannerProperties(@DefaultValue("./.plans") String outputRoot,
                                @DefaultValue("6") int askAboveTasks) {
}
