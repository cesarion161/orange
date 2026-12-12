package com.ai.orange.harness.claude;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ai.orange.harness.Credentials;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.harness.RunEvent;
import com.ai.orange.harness.RunExit;
import com.ai.orange.harness.RunSpec;
import com.ai.orange.json.Json;
import com.ai.orange.roles.ToolPolicy;
import com.ai.orange.routing.Effort;
import com.ai.orange.run.RunKind;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The chat run's command line against the installed {@code claude}: {@code --include-partial-messages}
 * with stream-json, no built-in tools ({@code --tools ""}) and an MCP config naming a steering URL,
 * built through the real {@code ClaudeCodeCommand} with the CHAT tool policy. The first test uses an
 * invalid token (rejected before any model call, no secret, no cost); the second makes one tool-less
 * Haiku call (needs {@code CLAUDE_CODE_OAUTH_TOKEN}) and wants the reply to arrive as text deltas.
 * Run with {@code ./gradlew liveTest}.
 */
@Tag("live")
class ChatCliContractLiveIT {

    @Test
    void realClaudeAcceptsTheChatCommandLine() throws Exception {
        assumeTrue(claudeInstalled(), "claude is not on PATH");
        Path runRoot = Files.createTempDirectory("orange-live-chat-runs-");
        Path cwd = Files.createTempDirectory("orange-live-chat-cwd-");
        Path mcpConfig = Files.writeString(runRoot.resolve("mcp.json"), """
                {"mcpServers":{"orange":{"type":"http","url":"http://127.0.0.1:9/mcp/steering",
                "headers":{"Authorization":"Bearer not-a-real-run-token"}}}}""");
        RunSpec spec = chatSpec(cwd, mcpConfig, "sk-ant-oat01-orange-contract-check-not-a-real-token");

        List<RunEvent> events = new CopyOnWriteArrayList<>();
        RunExit exit = adapter(runRoot).start(spec, events::add).exit().get(3, TimeUnit.MINUTES);

        Path runDir = runRoot.resolve(spec.runId().toString());
        String stderr = Files.exists(runDir.resolve("stderr.log")) ? Files.readString(runDir.resolve("stderr.log")) : "";
        assertThat(stderr).as("claude rejected part of the chat command line").doesNotContainIgnoringCase("error:");

        JsonNode init = Json.mapper().readTree(Files.readAllLines(runDir.resolve("stream.jsonl")).getFirst());
        assertThat(init.path("subtype").asText()).isEqualTo("init");
        assertThat(init.path("tools").isArray() && init.path("tools").isEmpty()).as("tools: %s", init.path("tools")).isTrue();
        assertThat(exit.killReason()).isNull();
        assertThat(exit.result()).isNotNull();
        assertThat(exit.result().isError()).isTrue();
        assertThat(AuthFailure.matches(exit.result().text())).as("result: %s", exit.result().text()).isTrue();
        assertThat(events.stream().filter(RunEvent.ToolUse.class::isInstance)).isEmpty();
        assertThat(cwd.toFile().list()).isEmpty();
    }

    @Test
    void aHaikuChatReplyStreamsAsTextDeltas() throws Exception {
        String token = System.getenv("CLAUDE_CODE_OAUTH_TOKEN");
        assumeTrue(token != null && !token.isBlank(), "CLAUDE_CODE_OAUTH_TOKEN is not set");
        Path runRoot = Files.createTempDirectory("orange-live-chat-runs-");
        Path cwd = Files.createTempDirectory("orange-live-chat-cwd-");
        RunSpec spec = chatSpec(cwd, null, token);

        List<RunEvent> events = new CopyOnWriteArrayList<>();
        RunExit exit = adapter(runRoot).start(spec, events::add).exit().get(3, TimeUnit.MINUTES);

        Path runDir = runRoot.resolve(spec.runId().toString());
        assertThat(exit.exitCode()).as("stderr: %s", Files.exists(runDir.resolve("stderr.log"))
                ? Files.readString(runDir.resolve("stderr.log")) : "").isZero();
        assertThat(exit.result()).isNotNull();
        assertThat(exit.result().isError()).isFalse();
        assertThat(Files.readString(runDir.resolve("stream.jsonl"))).contains("\"stream_event\"");
        assertThat(events).as("stream_event lines become text deltas").anySatisfy(e -> assertThat(e).isInstanceOf(RunEvent.TextDelta.class));
        String streamed = events.stream().filter(RunEvent.TextDelta.class::isInstance)
                .map(e -> ((RunEvent.TextDelta) e).text()).reduce("", String::concat);
        assertThat(streamed).contains("ORANGE_OK");
    }

    private static RunSpec chatSpec(Path cwd, Path mcpConfig, String token) {
        ToolPolicy policy = ToolPolicy.forKind(RunKind.CHAT);
        return new RunSpec(UUID.randomUUID(), "Reply with exactly: ORANGE_OK", "You are orange's chat contract check.",
                "claude-haiku-5-5", "claude-haiku-5-5", Effort.LOW, cwd, policy.tools(), policy.allowedTools(),
                List.of(), policy.permissionMode(), mcpConfig, new Credentials.Subscription(token),
                Duration.ofMinutes(2), List.of(), null, policy.projectSettings(), true);
    }

    private static ClaudeCodeAdapter adapter(Path runRoot) {
        return new ClaudeCodeAdapter(new HarnessProperties(runRoot,
                new HarnessProperties.ClaudeCode(List.of("claude"), List.of("PATH", "HOME", "LANG", "USER", "TMPDIR"))));
    }

    private static boolean claudeInstalled() {
        try {
            return new ProcessBuilder("claude", "--version").start().waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
