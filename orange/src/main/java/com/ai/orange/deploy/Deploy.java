package com.ai.orange.deploy;

import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;

/**
 * One attempt to put a head of the self-deploy project's base branch in production (R7 spec §5.3).
 *
 * @param projectId   the self-deploy project; null only on a {@code laptop} row {@code deploy.sh} wrote without it
 * @param fromSha     the deployed head the diff was read from; null when none was known
 * @param reason      the first rule that applied: {@code auto}, {@code unknown_base}, {@code migration},
 *                    {@code guard}, {@code ask}
 * @param approvedBy  {@link #BY_RULE} or {@link #BY_ITEM} (the user's answer to {@link #attentionId})
 * @param attentionId the {@code deploy_approval} item, when it asked
 * @param hasMigration the diff changes a migration, or could not be read: the supervisor dumps the database first
 */
public record Deploy(UUID id, UUID projectId, String headSha, String fromSha, String status, String reason,
                     String approvedBy, UUID attentionId, boolean hasMigration, String jarPath, String jarSha256,
                     UUID runId, String dumpPath, String note, OffsetDateTime approvedAt, OffsetDateTime deployedAt,
                     OffsetDateTime createdAt, OffsetDateTime updatedAt) {

    /**
     * Reserved: V32 allows it, but nothing writes it today (a new head is {@code asking} or {@code approved} at
     * once). It is kept in the migration, which is immutable, and read wherever a waiting deploy is.
     */
    public static final String REQUESTED = "requested";
    public static final String ASKING = "asking";
    public static final String APPROVED = "approved";
    public static final String VERIFYING = "verifying";
    public static final String BUILDING = "building";
    public static final String BUILT = "built";
    public static final String DRAINING = "draining";
    public static final String READY = "ready";
    public static final String DEPLOYING = "deploying";
    public static final String HEALTHY = "healthy";
    public static final String DROPPED = "dropped";
    public static final String SUPERSEDED = "superseded";
    public static final String EVIDENCE_FAILED = "evidence_failed";
    public static final String BUILD_FAILED = "build_failed";
    public static final String ROLLED_BACK = "rolled_back";
    public static final String ROLLBACK_FAILED = "rollback_failed";
    /** A deploy {@code deploy.sh} made from the laptop: it counts as deployed. */
    public static final String LAPTOP = "laptop";

    /** Waiting for a decision; a newer head supersedes them. */
    public static final Set<String> WAITING = Set.of(REQUESTED, ASKING);
    /** Past approved and not finished: only one at a time. */
    public static final Set<String> IN_FLIGHT = Set.of(VERIFYING, BUILDING, BUILT, DRAINING, READY, DEPLOYING);
    /** Stopped by a failure: its evidence or its build, or the supervisor's health check. */
    public static final Set<String> FAILED = Set.of(EVIDENCE_FAILED, BUILD_FAILED, ROLLED_BACK, ROLLBACK_FAILED);
    /** What runs in production. */
    public static final Set<String> DEPLOYED = Set.of(HEALTHY, LAPTOP);

    public static final String BY_RULE = "rule";
    public static final String BY_ITEM = "item";
}
