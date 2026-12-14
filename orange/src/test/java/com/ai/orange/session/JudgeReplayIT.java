package com.ai.orange.session;

import static com.ai.orange.db.jooq.Tables.SESSION_EVENTS;
import static com.ai.orange.db.jooq.Tables.VERDICTS;
import static org.assertj.core.api.Assertions.assertThat;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.events.EventProcessor;
import com.ai.orange.harness.FakeClaude;
import com.ai.orange.json.Json;
import com.ai.orange.project.ProjectService;
import com.ai.orange.run.Run;
import com.ai.orange.run.RunKind;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.RunTestSupport;
import com.ai.orange.run.RunsProperties;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.WorkerRunner;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 2026-12-12 replayed: orange said "don't start the inbox plan", the user then said "Yes to all
 * three, build", and the session stopped asking again. The judge must see the approval as the
 * user's word and the old answer only as history.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "orange.judge.enabled=true")
@Import(TestcontainersConfiguration.class)
class JudgeReplayIT {

    static final Path RUN_ROOT = RunTestSupport.tempDir("judge-replay-");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        FakeClaude.register(r, RUN_ROOT);
    }

    @Value("${local.server.port}") int port;
    @Autowired EventProcessor processor;
    @Autowired SessionRepository sessions;
    @Autowired VerdictRepository verdicts;
    @Autowired ProjectService projects;
    @Autowired RunRepository runs;
    @Autowired RunsProperties runProps;
    @Autowired WorkerRunner runner;
    @Autowired SchedulerPause pause;
    @Autowired DSLContext dsl;
    final HttpClient http = HttpClient.newHttpClient();

    String sessionId = "replay-" + UUID.randomUUID();
    String repoRoot = "/tmp/replay-" + UUID.randomUUID().toString().substring(0, 8);

    String event(String type, String field, String text) throws Exception {
        String eventId = UUID.randomUUID().toString();
        ObjectNode e = Json.mapper().createObjectNode().put("event_id", eventId).put("harness", "claude-code")
                .put("session_id", sessionId).put("type", type).put("cwd", repoRoot).put("repo_root", repoRoot)
                .put("branch", "main");
        e.putObject("payload").put(field, text);
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/sessions/events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(e.toString())).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(202);
        processor.drain();
        return eventId;
    }

    @Test
    void theUsersApprovalOutranksAnOlderAnswer() throws Exception {
        pause.resume();
        projects.addRepo(projects.create(repoRoot.substring("/tmp/".length()), null).id(), "local", repoRoot);
        OffsetDateTime t = OffsetDateTime.now().minusMinutes(10);

        event("user_prompt", "prompt", "Plan the inbox work");
        Session s = sessions.find("claude-code", sessionId).orElseThrow();
        verdicts.insert(s.id(), null, "old-stop", Verdict.CONTINUE, "don't start the inbox plan", "r", 0.9,
                Verdict.DELIVERED);
        dsl.update(VERDICTS).set(VERDICTS.CREATED_AT, t).where(VERDICTS.SESSION_ID.eq(s.id())).execute();
        event("user_prompt", "prompt", "Yes to all three, build");
        dsl.update(SESSION_EVENTS).set(SESSION_EVENTS.RECEIVED_AT, t.plusMinutes(5))
                .where(SESSION_EVENTS.SESSION_ID.eq(s.id()).and(SESSION_EVENTS.PAYLOAD.cast(String.class).contains("Yes to all"))).execute();
        event("stopped", "last_message", "Shall I start the inbox plan now?");

        for (var run = runs.claimNext(RunKind.JUDGE, runProps.workerId(), runProps.leaseTtl()); run.isPresent();
             run = runs.claimNext(RunKind.JUDGE, runProps.workerId(), runProps.leaseTtl())) {
            runner.execute(run.get());
        }
        Run run = runs.findBySession(s.id()).getFirst();
        String prompt = Files.readString(RUN_ROOT.resolve(run.id().toString()).resolve("claude-config").resolve("fake-prompt.txt"));

        int earlier = prompt.indexOf("## orange's earlier answers to this session");
        int word = prompt.indexOf("## The user's word to this session");
        assertThat(prompt.indexOf("don't start the inbox plan")).isBetween(earlier, word);
        assertThat(prompt.indexOf("Yes to all three, build")).isGreaterThan(word);
        assertThat(prompt).contains("prompt, 5 min ago: Yes to all three, build").contains("10 min ago, continue");
        assertThat(prompt).doesNotContain("### Decisions");
    }
}
