package com.ai.orange.mcp;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.config.ApiToken;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * With no API token configured the steering tools are open to the user, but never to a run's
 * token: a run is not the user, so only a running chat run passes, and as its chat.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=")
@Import(TestcontainersConfiguration.class)
class ChatTokenOpenIT {

    @LocalServerPort int port;
    @Autowired RunRepository runs;
    @Autowired ApiToken apiToken;
    @Autowired DSLContext dsl;

    @BeforeEach
    void clean() {
        dsl.deleteFrom(RUNS).where(RUNS.TASK_ID.isNull()).execute();
    }

    @Test
    void endedChatTokenRefused() throws Exception {
        String token = RunTokens.newToken();
        Run run = chatRun(token, UUID.randomUUID().toString());
        runs.finish(run.id(), RunStatus.SUCCEEDED, null, BigDecimal.ZERO, 0, 0, 0, null);

        assertThat(steering(token)).isEqualTo(403);
    }

    @Test
    void implementRunTokenRefused() throws Exception {
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.IMPLEMENT, "implementer", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{}"));
        route(run, token);

        assertThat(steering(token)).isEqualTo(403);
    }

    @Test
    void chatRunWithoutAChatIdRefused() throws Exception {
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5), JSONB.valueOf("{}"));
        route(run, token);

        assertThat(steering(token)).isEqualTo(403);
    }

    @Test
    void liveChatTokenPassesAsItsChat() throws Exception {
        String token = RunTokens.newToken();
        UUID chat = UUID.randomUUID();
        Run run = chatRun(token, chat.toString());

        assertThat(steering(token)).isEqualTo(200);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", SteeringMcpConfig.PATH);
        request.addHeader("Authorization", "Bearer " + token);
        assertThat(new SteeringAccess(apiToken, runs).allows(request)).isTrue();
        assertThat(request.getAttribute(SteeringCaller.ATTRIBUTE)).isEqualTo(new SteeringCaller(chat, run.id()));
        assertThat(((SteeringCaller) request.getAttribute(SteeringCaller.ATTRIBUTE)).by())
                .isEqualTo("user:chat:" + chat);
    }

    @Test
    void noTokenIsTheUser() throws Exception {
        assertThat(steering(null)).isEqualTo(200);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", SteeringMcpConfig.PATH);
        assertThat(new SteeringAccess(apiToken, runs).allows(request)).isTrue();
        assertThat(request.getAttribute(SteeringCaller.ATTRIBUTE)).isNull();
    }

    private int steering(String token) throws Exception {
        return new McpTestClient("http://127.0.0.1:" + port + SteeringMcpConfig.PATH, token)
                .post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}").statusCode();
    }

    private Run chatRun(String token, String chatId) {
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{\"chat_id\":\"" + chatId + "\"}"));
        route(run, token);
        return run;
    }

    private void route(Run run, String token) {
        runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                new BigDecimal("4"), null, RunTokens.hash(token), null);
    }
}
