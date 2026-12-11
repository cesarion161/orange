package com.ai.orange.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.common.McpTransportContext;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SteeringCallerTest {

    @Test
    void absentCallerIsTheUser() {
        assertThat(SteeringCaller.of(McpTransportContext.EMPTY)).isSameAs(SteeringCaller.USER);
        assertThat(SteeringCaller.of(null)).isSameAs(SteeringCaller.USER);
        assertThat(SteeringCaller.USER.by()).isEqualTo("user");
        assertThat(SteeringCaller.USER.isChat()).isFalse();
    }

    @Test
    void aChatRunIsTheUserThroughThatChat() {
        UUID chat = UUID.randomUUID();
        SteeringCaller caller = new SteeringCaller(chat, UUID.randomUUID());
        McpTransportContext ctx = McpTransportContext.create(Map.of(SteeringCaller.KEY, caller));

        assertThat(SteeringCaller.of(ctx)).isEqualTo(caller);
        assertThat(caller.by()).isEqualTo("user:chat:" + chat);
        assertThat(caller.isChat()).isTrue();
    }
}
