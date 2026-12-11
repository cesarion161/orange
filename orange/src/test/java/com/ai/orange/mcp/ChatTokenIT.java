package com.ai.orange.mcp;

import static com.ai.orange.db.jooq.Tables.RUNS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunStatus;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

/**
 * A chat run's own token opens {@code /mcp/steering} while the run runs, and nothing else: not
 * {@code /mcp/worker}, not the operator API. Other runs' tokens do not open the steering tools.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "orange.api.token=t0ken")
@Import(TestcontainersConfiguration.class)
class ChatTokenIT {

    @LocalServerPort int port;
    @Autowired RunRepository runs;
    @Autowired DSLContext dsl;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void clean() {
        dsl.deleteFrom(RUNS).where(RUNS.TASK_ID.isNull()).execute();
    }

    @Test
    void chatTokenReachesSteering() throws Exception {
        String token = RunTokens.newToken();
        chatRun(token);

        HttpResponse<String> res = new McpTestClient(url(SteeringMcpConfig.PATH), token).post(toolsList());

        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body()).contains("orange_status");
    }

    @Test
    void chatTokenRefusedOnWorker() throws Exception {
        String token = RunTokens.newToken();
        chatRun(token);

        assertThat(new McpTestClient(url(WorkerMcpConfig.PATH), token).post(toolsList()).statusCode()).isEqualTo(401);
    }

    @Test
    void workerTokenRefusedOnSteering() throws Exception {
        String token = RunTokens.newToken();
        Run run = runs.insertRunning(RunKind.IMPLEMENT, "implementer", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{}"));
        route(run, token);

        assertThat(new McpTestClient(url(SteeringMcpConfig.PATH), token).post(toolsList()).statusCode())
                .isEqualTo(403);
    }

    @Test
    void endedChatTokenRefused() throws Exception {
        String token = RunTokens.newToken();
        Run run = chatRun(token);
        runs.finish(run.id(), RunStatus.SUCCEEDED, null, BigDecimal.ZERO, 0, 0, 0, null);

        assertThat(new McpTestClient(url(SteeringMcpConfig.PATH), token).post(toolsList()).statusCode())
                .isEqualTo(403);
    }

    @Test
    void chatTokenRefusedElsewhere() throws Exception {
        String token = RunTokens.newToken();
        chatRun(token);

        assertThat(get("/tasks", token)).isEqualTo(403);
        assertThat(get("/steering/context", token)).isEqualTo(403);
        assertThat(get("/app/api/chats", token)).isEqualTo(403);
    }

    @Test
    void theApiTokenStillReachesSteering() throws Exception {
        assertThat(new McpTestClient(url(SteeringMcpConfig.PATH), "t0ken").post(toolsList()).statusCode())
                .isEqualTo(200);
        assertThat(new McpTestClient(url(SteeringMcpConfig.PATH), "wrong").post(toolsList()).statusCode())
                .isEqualTo(403);
    }

    private Run chatRun(String token) {
        Run run = runs.insertRunning(RunKind.CHAT, "chat", null, "w", Duration.ofMinutes(5),
                JSONB.valueOf("{\"chat_id\":\"" + UUID.randomUUID() + "\"}"));
        route(run, token);
        return run;
    }

    private void route(Run run, String token) {
        runs.recordRoute(run.id(), "medium", "claude-sonnet-5-5", "medium", "claude-code", "subscription",
                new BigDecimal("4"), null, RunTokens.hash(token), null);
    }

    private int get(String path, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path)))
                        .header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static String toolsList() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
    }
}
