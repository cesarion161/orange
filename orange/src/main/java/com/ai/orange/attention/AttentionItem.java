package com.ai.orange.attention;

import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;

/** Something that wants the user (project-space spec §5). */
public record AttentionItem(UUID id, UUID projectId, UUID sessionId, UUID taskId, String kind, String dedupeKey,
                            String urgency, String title, String body, String proposedAnswer, String status,
                            OffsetDateTime pushedAt, String resolvedBy, String resolution, OffsetDateTime resolvedAt,
                            OffsetDateTime createdAt, String rationale) {

    public static final String CRITICAL = "critical";
    public static final String URGENT = "urgent";
    public static final String NORMAL = "normal";
    public static final Set<String> URGENCIES = Set.of(CRITICAL, URGENT, NORMAL);

    public static final String OPEN = "open";
    public static final String ACKED = "acked";
    public static final String RESOLVED = "resolved";

    /** A session stopped with a question in its last message. */
    public static final String SESSION_QUESTION = "session_question";
    /** A session shows a prompt only the user can answer (a permission, an input dialog). */
    public static final String SESSION_WAITING = "session_waiting";
    /** A session stopped with nothing to ask and nobody came back to it. */
    public static final String SESSION_IDLE = "session_idle";
    /** orange answered a session several times in a row and it stopped again: the loop guard. */
    public static final String SESSION_LOOP = "session_loop";
    /** orange saw a repo it does not know and proposes a project for it. */
    public static final String PROJECT_PROPOSED = "project_proposed";
    /** The brief's model flagged something that cannot wait for the next brief and was not in the inbox. */
    public static final String BRIEF_URGENT = "brief_urgent";
    /** orange holds a plan for the user's approve, drop or note (remote-first spec §7.2). */
    public static final String PLAN_APPROVAL = "plan_approval";
    /** The planner did not deliver a plan the user asked for. */
    public static final String PLAN_FAILED = "plan_failed";
    /** A task is stuck and waits for a person (remote-first spec §7.5). */
    public static final String TASK_NEEDS_HUMAN = "task_needs_human";
    /** A project's worker image does not build (R5 spec §6.4): one per project. */
    public static final String WORKER_IMAGE_FAILED = "worker_image_failed";
    /** A project's evidence-docker container did not come up, several times in a row (R5 spec §7.2). */
    public static final String EVIDENCE_DOCKER_UNAVAILABLE = "evidence_docker_unavailable";
    /** The host has no working sysbox runtime: no project image builds, no evidence-docker runs. */
    public static final String SYSBOX_UNAVAILABLE = "sysbox_unavailable";

    /** A new head of orange's own project waits for the user's tap before orange deploys it (R7 spec §5.2). */
    public static final String DEPLOY_APPROVAL = "deploy_approval";
    /** A deployed head changes files only {@code deploy/deploy.sh} puts live (R7 spec D5): one per head. */
    public static final String DEPLOY_NEEDS_LAPTOP = "deploy_needs_laptop";
    /** A deploy stopped (R7 spec §5.1, §5.4): its evidence failed, or its build did. One per deploy. */
    public static final String DEPLOY_FAILED = "deploy_failed";
    /**
     * A deploy has been {@code ready} or {@code deploying} too long: the supervisor is not moving it on, and it holds
     * orange. One per deploy, resolved by orange once the deploy moves on.
     */
    public static final String DEPLOY_STUCK = "deploy_stuck";

    public boolean critical() {
        return CRITICAL.equals(urgency);
    }
}
