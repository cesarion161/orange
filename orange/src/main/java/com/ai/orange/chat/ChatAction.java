package com.ai.orange.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.UUID;

/** An action a chat run proposed and the user has yet to confirm. */
public record ChatAction(UUID id, UUID chatId, UUID runId, String tool, JsonNode arguments, String summary,
                         String status, String result, OffsetDateTime createdAt) {
    public static final String PENDING = "pending";
    public static final String CONFIRMED = "confirmed";
    public static final String DECLINED = "declined";
    public static final String EXPIRED = "expired";
}
