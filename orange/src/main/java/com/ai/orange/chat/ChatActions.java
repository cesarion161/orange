package com.ai.orange.chat;

import com.ai.orange.mcp.SteeringCaller;
import com.ai.orange.mcp.SteeringTools;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pending actions of chats (steering-chats spec §7.4): a critical steering call from a chat run is
 * stored here instead of acting. The user's Confirm runs the stored call once, as the user through
 * that chat ({@code user:chat:<id>}), and puts the result in the thread as an {@code orange} message;
 * Decline and 24 hours drop it. Confirming is a Java path only: no tool argument reaches it.
 */
@Service
public class ChatActions {

    private static final Logger log = LoggerFactory.getLogger(ChatActions.class);

    /** How long an action waits for the user. */
    public static final Duration TTL = Duration.ofHours(24);

    /** What a confirm did: whether the stored call acted, and the line put in the thread. */
    public record Result(boolean done, String message) {}

    private final ChatRepository chats;
    private final ObjectProvider<SteeringTools> tools;
    private final TransactionTemplate tx;

    public ChatActions(ChatRepository chats, ObjectProvider<SteeringTools> tools, PlatformTransactionManager txManager) {
        this.chats = chats;
        this.tools = tools;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Stores a critical call of a chat run, pending the user's confirmation. */
    public ChatAction propose(SteeringCaller caller, String tool, JsonNode args, String summary) {
        if (caller == null || !caller.isChat()) throw new IllegalArgumentException("only a chat's call waits");
        ChatAction action = chats.addAction(caller.chatId(), caller.runId(), tool, args, summary);
        log.info("chat {}: {} waits for a confirmation (action {})", caller.chatId(), tool, action.id());
        return action;
    }

    /**
     * Runs a pending action's call as the user through its chat, once: the row is claimed before
     * anything acts, so a second confirm (or one racing a decline or the expiry) does nothing.
     */
    public Result confirm(UUID actionId) {
        Optional<ChatAction> claimed = chats.claimAction(actionId, ChatAction.CONFIRMED);
        if (claimed.isEmpty()) return new Result(false, "this action is no longer waiting for a confirmation");
        ChatAction action = claimed.get();
        SteeringTools.Outcome outcome = tools.getObject()
                .runConfirmed(action.tool(), action.arguments(), new SteeringCaller(action.chatId(), action.runId()));
        String message = outcome.ok() ? "done: " + action.summary()
                : "failed: " + action.summary() + " (" + outcome.text() + ")";
        tx.executeWithoutResult(s -> {
            chats.finishAction(action.id(), outcome.text());
            chats.addMessage(action.chatId(), ChatMessage.ORANGE, message, null, ChatMessage.COMPLETE);
        });
        log.info("chat {}: action {} ({}) confirmed: {}", action.chatId(), action.id(), action.tool(),
                outcome.ok() ? "done" : "failed");
        return new Result(outcome.ok(), message);
    }

    /** Declines a pending action; false when it was not pending. */
    public boolean decline(UUID actionId) {
        return chats.claimAction(actionId, ChatAction.DECLINED).isPresent();
    }

    /** Expires actions that waited longer than {@link #TTL}. */
    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT1M")
    public void expire() {
        int n = chats.expireActions(TTL);
        if (n > 0) log.info("{} chat actions expired", n);
    }
}
