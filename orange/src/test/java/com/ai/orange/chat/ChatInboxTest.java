package com.ai.orange.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** How a chat says where its item was resolved, and which kinds open a chat. */
class ChatInboxTest {

    static final UUID CHAT = UUID.randomUUID();

    @Test
    void fromItsOwnChatSaysNothing() {
        assertThat(ChatInbox.closing("user:chat:" + CHAT, "drop", CHAT)).isNull();
    }

    @Test
    void elsewhereSaysWhere() {
        assertThat(ChatInbox.closing("user", "approve", CHAT)).isEqualTo("resolved from the terminal or REST: approve");
        assertThat(ChatInbox.closing("user:chat:" + UUID.randomUUID(), "drop", CHAT))
                .isEqualTo("resolved from another chat: drop");
        for (String orange : new String[] {"system", "closed", "stopped", "user_prompt", "resumed", "session_ended"}) {
            assertThat(ChatInbox.closing(orange, "cancelled", CHAT)).as(orange).isEqualTo("resolved by orange: cancelled");
        }
        assertThat(ChatInbox.closing("operator", "reopened", CHAT)).isEqualTo("resolved by operator: reopened");
        assertThat(ChatInbox.closing(null, null, CHAT)).isEqualTo("resolved by orange");
        assertThat(ChatInbox.closing("user", "  ", CHAT)).isEqualTo("resolved from the terminal or REST");
    }

    @Test
    void onlyOrangesOwnKindsOpenChats() {
        assertThat(ChatInbox.KINDS).containsExactlyInAnyOrder("plan_approval", "plan_failed", "task_needs_human",
                "evidence_missing", "project_proposed", "repo_not_on_github", "brief_urgent");
        assertThat(ChatInbox.KINDS).noneMatch(k -> k.startsWith("session_"));
    }

    @Test
    void orangesDecisionNamesItsReason() {
        assertThat(ChatInbox.closing("orange", "approve", "small and covered by tests", CHAT))
                .isEqualTo("orange decided: approve. Why: small and covered by tests");
        assertThat(ChatInbox.closing("orange", "stale: its task is gone", null, CHAT))
                .isEqualTo("resolved by orange: stale: its task is gone");
    }
}
