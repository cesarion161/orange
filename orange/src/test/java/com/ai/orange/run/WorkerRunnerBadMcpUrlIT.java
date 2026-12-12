package com.ai.orange.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** A chat run whose steering URL cannot be worked out ends failed at once; it does not stay running. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WorkerRunnerBadMcpUrlIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("worker-run-badurl-it-");
    static final Path BASE_REPO = RunTestSupport.baseRepo();
    static final Path WORKTREES = RunTestSupport.tempDir("worker-run-badurl-wt-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        RunTestSupport.register(r, RUN_ROOT, BASE_REPO, WORKTREES);
        r.add("orange.mcp.worker-url", () -> "http://127.0.0.1:9/elsewhere");
    }

    @Autowired WorkerRunner runner;
    @Autowired RunRepository runs;

    @Test
    void anMcpUrlThatCannotBeDerivedFailsTheRunAsStartFailed() throws Exception {
        RunResult result = runner.runDirect(RunKind.CHAT, "chat", Files.createTempDirectory("chat-badurl-"), "hi",
                Duration.ofMinutes(1), JSONB.valueOf("{}"), e -> { });

        assertThat(result.status()).isEqualTo(RunStatus.FAILED);
        assertThat(result.reason()).isEqualTo("start_failed");
        assertThat(runs.findById(result.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
    }
}
