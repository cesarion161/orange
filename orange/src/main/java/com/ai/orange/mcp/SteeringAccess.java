package com.ai.orange.mcp;

import com.ai.orange.config.ApiToken;
import com.ai.orange.run.RunRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/**
 * Who may call {@code /mcp/steering}, decided inside the security chain: the user with the API
 * token (or anyone while none is configured), or a running {@code chat} run with its own token,
 * whose {@link SteeringCaller} is left in {@link SteeringCaller#ATTRIBUTE} for the MCP context.
 *
 * <p>Any other run's token is refused, whatever its kind or status and even with no API token
 * configured: a run's token is never the user, so a chat run that just ended (its process may
 * still call), a chat run without a chat id or a task run cannot act as {@link SteeringCaller#USER}
 * and skip what a chat's calls are held to.
 */
public final class SteeringAccess {

    private final ApiToken apiToken;
    private final RunRepository runs;

    public SteeringAccess(ApiToken apiToken, RunRepository runs) {
        this.apiToken = apiToken;
        this.runs = runs;
    }

    /** Whether the request may pass; sets or clears the chat caller attribute. */
    public boolean allows(HttpServletRequest request) {
        request.removeAttribute(SteeringCaller.ATTRIBUTE);
        Optional<String> bearer = RunTokens.bearer(request);
        // The user's own token: no run token can equal it, so no lookup.
        if (apiToken.configured() && apiToken.allows(request)) return true;
        if (bearer.isPresent()) {
            String hash = RunTokens.hash(bearer.get());
            Optional<SteeringCaller> chat = SteeringCaller.fromRunToken(request, runs);
            if (chat.isPresent()) {
                request.setAttribute(SteeringCaller.ATTRIBUTE, chat.get());
                return true;
            }
            if (runs.existsByTokenHash(hash)) return false;
        }
        return apiToken.allows(request);
    }
}
