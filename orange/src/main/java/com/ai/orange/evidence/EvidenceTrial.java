package com.ai.orange.evidence;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * One try of the commands orange suggested for a repo, on one head of it. A head is tried once.
 *
 * @param imageTag the image's tag, last component (null: the default image)
 * @param result {@code running}, {@code passed}, {@code failed} or {@code unavailable}
 */
public record EvidenceTrial(UUID id, UUID projectId, UUID repoId, String headSha, List<String> commands,
                            String result, String outputTail, UUID runId, OffsetDateTime createdAt,
                            String imageTag) {

    public static final String RUNNING = "running";
    public static final String PASSED = "passed";
    public static final String FAILED = "failed";
    public static final String UNAVAILABLE = "unavailable";
}
