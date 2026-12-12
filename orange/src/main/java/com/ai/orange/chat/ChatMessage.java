package com.ai.orange.chat;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One message of a chat: the user's, orange's own words by rule, or a chat run's reply. */
public record ChatMessage(UUID id, UUID chatId, String author, String body, UUID runId, String status,
                          OffsetDateTime createdAt) {
    public static final String USER = "user";
    public static final String ORANGE = "orange";
    public static final String ASSISTANT = "assistant";
    public static final String COMPLETE = "complete";
    public static final String STREAMING = "streaming";
    public static final String FAILED = "failed";
}
