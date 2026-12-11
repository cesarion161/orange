package com.ai.orange.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerMcpConfigWriterTest {

    private final WorkerMcpConfigWriter writer = new WorkerMcpConfigWriter(new WorkerMcpUrl("http://127.0.0.1:8080/mcp/worker"));

    private static String url(Path file) throws Exception {
        JsonNode root = Json.mapper().readTree(Files.readString(file));
        return root.path("mcpServers").path("orange").path("url").asText();
    }

    @Test
    void workerPathIsTheDefault(@TempDir Path dir) throws Exception {
        assertThat(url(writer.write(dir, "tok"))).endsWith("/mcp/worker");
    }

    @Test
    void steeringPath(@TempDir Path dir) throws Exception {
        Path file = writer.write(dir, "tok", false, SteeringMcpConfig.PATH);
        assertThat(url(file)).isEqualTo("http://127.0.0.1:8080/mcp/steering");
        assertThat(Files.readString(file)).contains("Bearer tok");
    }

    @Test
    void aTrailingSlashOfTheConfiguredUrlIsAccepted(@TempDir Path dir) throws Exception {
        var w = new WorkerMcpConfigWriter(new WorkerMcpUrl("http://127.0.0.1:8080/mcp/worker/"));
        assertThat(url(w.write(dir, "tok", false, SteeringMcpConfig.PATH))).isEqualTo("http://127.0.0.1:8080/mcp/steering");
    }

    @Test
    void anUnrelatedUrlCannotNameTheSteeringEndpoint(@TempDir Path dir) {
        var w = new WorkerMcpConfigWriter(new WorkerMcpUrl("http://127.0.0.1:8080/elsewhere"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> w.write(dir, "tok", false, SteeringMcpConfig.PATH))
                .isInstanceOf(IllegalStateException.class);
    }
}
