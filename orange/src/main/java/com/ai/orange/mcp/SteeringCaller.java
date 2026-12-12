package com.ai.orange.mcp;

import com.ai.orange.json.Json;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.common.McpTransportContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.UUID;

/**
 * Who calls a steering tool: the user directly (the API token, or no token configured), or the
 * user through one of their chats (a running {@code chat} run's own token). A handler reads it with
 * {@link #of(McpTransportContext)} and records {@link #by()} as the author.
 *
 * @param chatId   the chat whose run calls; null for the API token
 * @param runId    that chat run; null for the API token
 * @param actionId the pending action the user confirmed, when this is that confirmed call running; null
 *                 for a run's own call
 */
public record SteeringCaller(UUID chatId, UUID runId, UUID actionId) {

    /** The user, through the API token. */
    public static final SteeringCaller USER = new SteeringCaller(null, null, null);

    /** A chat run's own call. */
    public SteeringCaller(UUID chatId, UUID runId) {
        this(chatId, runId, null);
    }

    /** The {@link McpTransportContext} key the caller is stored under. */
    public static final String KEY = "steering_caller";

    /** The request attribute the security chain leaves a chat run's caller in. */
    public static final String ATTRIBUTE = SteeringCaller.class.getName() + ".caller";

    public boolean isChat() {
        return chatId != null;
    }

    /** The author a steering action is recorded as: {@code user} or {@code user:chat:<chat id>}. */
    public String by() {
        return isChat() ? "user:chat:" + chatId : "user";
    }

    /** The caller in a tool handler's context; {@link #USER} when there is none. */
    public static SteeringCaller of(McpTransportContext ctx) {
        return ctx != null && ctx.get(KEY) instanceof SteeringCaller caller ? caller : USER;
    }

    /**
     * The chat run whose token this request bears, if it is a running {@code chat} run with a chat
     * id. Only the token's SHA-256 is looked up, as on {@code /mcp/worker}.
     */
    public static Optional<SteeringCaller> fromRunToken(HttpServletRequest request, RunRepository runs) {
        return RunTokens.bearer(request)
                .flatMap(token -> runs.findRunningByTokenHash(RunTokens.hash(token), RunKind.CHAT))
                .flatMap(SteeringCaller::ofChatRun);
    }

    private static Optional<SteeringCaller> ofChatRun(Run run) {
        if (run.kind() != RunKind.CHAT || run.input() == null) return Optional.empty();
        try {
            JsonNode chatId = Json.mapper().readTree(run.input().data()).path("chat_id");
            if (!chatId.isTextual()) return Optional.empty();
            return Optional.of(new SteeringCaller(UUID.fromString(chatId.asText()), run.id()));
        } catch (Exception e) {
            return Optional.empty();  // a chat run without a readable chat id authenticates nothing
        }
    }
}
