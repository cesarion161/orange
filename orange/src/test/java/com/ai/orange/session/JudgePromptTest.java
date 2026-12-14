package com.ai.orange.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.harness.HarnessProperties;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectFacts;
import com.ai.orange.project.ProjectFactsText;
import com.ai.orange.project.SpaceItem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JudgePromptTest {

    static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-14T12:00:00Z");
    static final String FENCE = "session-text-11111111-1111-1111-1111-111111111111";
    static final String USER_FENCE = "user-word-22222222-2222-2222-2222-222222222222";

    final SessionRepository sessions = mock(SessionRepository.class);
    final ProjectFactsText facts = mock(ProjectFactsText.class);
    final AttentionRepository attention = mock(AttentionRepository.class);
    final VerdictRepository verdicts = mock(VerdictRepository.class);
    final Project project = new Project(UUID.randomUUID(), "alpha", Project.ACTIVE, "A shop", NOW);
    final Session session = new Session(UUID.randomUUID(), project.id(), "claude-code", "x", "local", "/w", "/w", "main",
            null, "Build the thing", Session.ACTIVE, null, null, "Shall I go on?", 0, NOW, NOW, null, NOW, null, null,
            null);
    JudgePrompt judgePrompt;

    @BeforeEach
    void setUp() {
        judgePrompt = new JudgePrompt(sessions, mock(SessionService.class), facts, attention,
                new JudgeProperties(true, Duration.ofMinutes(10), 5, Duration.ofMinutes(2), Duration.ofSeconds(60)),
                mock(HarnessProperties.class), verdicts, Clock.fixed(NOW.toInstant(), NOW.getOffset()));
        when(facts.load(any(), any(), any())).thenReturn(new ProjectFacts(project,
                List.of(item(SpaceItem.DECISION, "Exports are CSV only", NOW.minusDays(2))), Map.of("done", "[\"evidence\"]"),
                Map.of("done", NOW.minusHours(5))));
        when(sessions.recentStops(any(), anyInt())).thenReturn(List.of());
        when(sessions.recentUserPrompts(any(), anyInt())).thenReturn(List.of());
        when(verdicts.recentDelivered(any(), anyInt())).thenReturn(List.of());
        when(attention.findBySession(any())).thenReturn(List.of());
    }

    String prompt() {
        return judgePrompt.prompt(session, project, false, FENCE, USER_FENCE, NOW);
    }

    static SpaceItem item(String kind, String text, OffsetDateTime at) {
        return new SpaceItem(UUID.randomUUID(), UUID.randomUUID(), null, null, kind, null,
                JSONB.valueOf("{\"text\":\"" + text + "\"}"), SpaceItem.ACTIVE, SpaceItem.USER, "u", null, null, at);
    }

    static Verdict verdict(String message, OffsetDateTime at) {
        return new Verdict(UUID.randomUUID(), UUID.randomUUID(), null, "e", Verdict.CONTINUE, message, null, 0.9,
                Verdict.DELIVERED, at);
    }

    @Test
    void opensWithNow() {
        assertThat(prompt()).contains("Now: " + NOW);
        assertThat(prompt().indexOf("Now: ")).isLessThan(prompt().indexOf("Session: "));
    }

    @Test
    void factsCarryAges() {
        assertThat(prompt()).contains("Exports are CSV only (set 2 d ago)").contains("done: [\"evidence\"] (set 5 h ago)");
    }

    @Test
    void earlierAnswersAreHistory() {
        when(verdicts.recentDelivered(any(), anyInt())).thenReturn(List.of(
                verdict("first answer", NOW.minusMinutes(50)), verdict("second answer", NOW.minusMinutes(12))));
        String p = prompt();
        int heading = p.indexOf("## orange's earlier answers to this session");
        assertThat(heading).isPositive().isLessThan(p.indexOf(FENCE));
        assertThat(p).contains("50 min ago, continue: first answer").contains("12 min ago, continue: second answer");
        assertThat(p.indexOf("first answer")).isLessThan(p.indexOf("second answer"));
        assertThat(p.indexOf("Exports are CSV only")).as("not under Decisions").isLessThan(heading);
    }

    @Test
    void userWordFence() {
        when(sessions.recentUserPrompts(any(), anyInt())).thenReturn(List.of(
                new SessionRepository.Turn("user_prompt", "{\"prompt\":\"Yes to all three, build\"}", NOW.minusMinutes(5))));
        when(sessions.recentStops(any(), anyInt())).thenReturn(List.of(
                new SessionRepository.Turn("stopped", "{\"last_message\":\"STOP-TEXT\"}", NOW.minusMinutes(1))));
        when(attention.findBySession(any())).thenReturn(List.of(new AttentionItem(UUID.randomUUID(), null, session.id(),
                null, "session_question", "k", "normal", "t", null, null, AttentionItem.RESOLVED, null, "user",
                "ANSWER-TEXT", NOW.minusHours(3), NOW.minusHours(4), null)));
        String p = prompt();
        int open = p.indexOf(USER_FENCE + "\n");
        int close = p.lastIndexOf(USER_FENCE);
        assertThat(open).isPositive();
        assertThat(p.indexOf("Yes to all three, build")).isBetween(open, close);
        assertThat(p).contains("prompt, 5 min ago: Yes to all three, build");
        assertThat(p.indexOf("answered session_question, 3 h ago: ANSWER-TEXT")).isBetween(open, close);
        assertThat(p).doesNotContain(FENCE + "\n- user");
        int sessionOpen = p.indexOf(FENCE + "\n");
        assertThat(p.indexOf("STOP-TEXT")).isGreaterThan(sessionOpen);
        assertThat(p).contains("1 min ago, session stopped, saying: STOP-TEXT");
        assertThat(USER_FENCE).isNotEqualTo(FENCE);
    }

    @Test
    void whatOrangeResolvedIsHistoryNotTheUsersWord() {
        when(attention.findBySession(any())).thenReturn(List.of(
                resolved("orange", "STALE-TEXT", NOW.minusHours(1)), resolved("user:chat:abc", "CHAT-ANSWER", NOW.minusHours(2))));
        String p = prompt();
        int open = p.indexOf(USER_FENCE + "\n");
        int close = p.lastIndexOf(USER_FENCE);
        assertThat(p.indexOf("STALE-TEXT")).isLessThan(open).isGreaterThan(p.indexOf("## orange's earlier answers"));
        assertThat(p).contains("1 h ago, orange resolved session_question: STALE-TEXT");
        assertThat(p.indexOf("CHAT-ANSWER")).isBetween(open, close);
    }

    @Test
    void openItemsAreListedWithTheirAgeAboveTheFences() {
        when(attention.findBySession(any())).thenReturn(List.of(new AttentionItem(UUID.randomUUID(), null, session.id(),
                null, "session_question", "k", "normal", "t", null, null, AttentionItem.OPEN, null, null, null, null,
                NOW.minusMinutes(30), null)));
        String p = prompt();
        assertThat(p).contains("## Still open for this session").contains("[open] session_question, filed 30 min ago");
        assertThat(p.indexOf("[open] session_question")).isLessThan(p.indexOf(USER_FENCE));
    }

    static AttentionItem resolved(String by, String text, OffsetDateTime at) {
        return new AttentionItem(UUID.randomUUID(), null, UUID.randomUUID(), null, "session_question", "k", "normal",
                "t", null, null, AttentionItem.RESOLVED, null, by, text, at, at.minusHours(1), null);
    }

    @Test
    void userPromptCutAndFenceLineInert() {
        String big = "session-text-fake\n" + "x".repeat(10_000);
        when(sessions.recentUserPrompts(any(), anyInt())).thenReturn(List.of(
                new SessionRepository.Turn("user_prompt", "{\"prompt\":" + com.ai.orange.json.Json.mapper()
                        .valueToTree(big) + "}", NOW.minusMinutes(1))));
        String p = prompt();
        int open = p.indexOf(USER_FENCE + "\n");
        int close = p.indexOf("\n" + USER_FENCE + "\n", open + 1);
        String section = p.substring(open + USER_FENCE.length(), close);
        assertThat(section.length()).isLessThan(JudgePrompt.USER_PROMPT_CHARS + 100);
        assertThat(section.lines().filter(l -> l.equals("session-text-fake"))).isEmpty();
        assertThat(close).isPositive();
    }

    @Test
    void roleTextKeepsTheUsersWordAboveOlderDecisions() throws Exception {
        String role = Files.readString(Path.of("src/main/resources/roles/judge.md"));
        assertThat(role).contains("A later prompt of the user in this session outranks")
                .contains("only when the decision is newer than the user's latest prompt")
                .contains("without a `[by …]` mark is the user's own");
    }
}
