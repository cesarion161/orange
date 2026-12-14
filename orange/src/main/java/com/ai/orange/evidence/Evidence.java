package com.ai.orange.evidence;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One check orange ran on a head of a task, of a session or of a deploy (R7 spec §5.1), or one diff review of it.
 *
 * @param kind     {@code tests}, {@code build}, {@code lint}, {@code custom}, {@code diff_review},
 *                 {@code screenshot} or {@code manual}
 * @param command  the shell command, for command evidence
 * @param exitCode -1 when the command timed out
 * @param deployId the deploy whose own verify ran it; null for a task's or a session's
 */
public record Evidence(UUID id, UUID taskId, UUID runId, String headSha, String kind, String command,
                       Integer exitCode, String outputTail, boolean passed, OffsetDateTime createdAt, UUID sessionId,
                       UUID deployId) {}
