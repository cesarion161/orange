package com.ai.orange.chat;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A thread the user and orange talk in; about an attention item or a brief when orange opened it. */
public record Chat(UUID id, String title, String origin, String status, UUID attentionId, UUID briefId,
                   UUID projectId, OffsetDateTime lastMessageAt, OffsetDateTime createdAt) {
    public static final String USER = "user";
    public static final String ORANGE = "orange";
    public static final String ACTIVE = "active";
    public static final String ARCHIVED = "archived";
}
