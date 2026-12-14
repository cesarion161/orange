package com.ai.orange.images;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A worker image of a project: what it was built from ({@code inputsHash}), where it stands and why.
 * {@code taskId} is set while the image is only a task's candidate; once the base wants it too it is null.
 *
 * @param currentAt  when the base last asked for these inputs; null for a candidate that never was the base's
 * @param tag         the image's tag in the local Docker
 * @param baseDigest  the digest of the base image it was built on, once it is built
 * @param failureKind {@link #TRANSIENT}, {@link #DETERMINISTIC} or {@link #UNKNOWN}; null when nothing failed
 */
public record WorkerImage(UUID id, UUID projectId, UUID taskId, String inputsHash, Variant variant, String tag,
                          String source, String baseRef, String baseDigest, String headSha, List<String> notes,
                          String status, int attempts, OffsetDateTime nextAttemptAt, String failureKind,
                          String logTail, UUID runId, OffsetDateTime lastUsedAt, OffsetDateTime currentAt,
                          OffsetDateTime createdAt,
                          OffsetDateTime updatedAt) {

    public static final String BUILDING = "building";
    public static final String RETRYING = "retrying";
    public static final String READY = "ready";
    public static final String FAILED = "failed";
    public static final String REMOVED = "removed";

    public static final String TRANSIENT = "transient";
    public static final String DETERMINISTIC = "deterministic";
    /** A failure not yet known to recur: recorded while retrying. */
    public static final String UNKNOWN = "unknown";

    /** The image's flavour: with or without Docker inside. */
    public enum Variant {
        PLAIN("plain"),
        DOCKER("docker");

        private final String dbValue;

        Variant(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static Variant fromDb(String value) {
            for (Variant v : values()) if (v.dbValue.equals(value)) return v;
            throw new IllegalArgumentException("unknown image variant: " + value);
        }
    }
}
