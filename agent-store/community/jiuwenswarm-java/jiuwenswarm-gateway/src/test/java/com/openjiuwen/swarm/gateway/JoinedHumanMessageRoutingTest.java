/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class JoinedHumanMessageRoutingTest {
    @Test
    void joinedPhysicalUserIsRoutedToHumanTeamRpc() throws Exception {
        MessageHandler handler = new MessageHandler(new UnusedClient());
        RoutingKeys.RoutingKey key = new RoutingKeys.RoutingKey(
                "physical-user", "feishu", "app-one", new RoutingKeys.AgentRef("team", "review"), "session-team");
        RoutingKeys.DeliveryTarget delivery = RoutingKeys.makeDeliveryTarget(
                "feishu", "chat-one", "", "physical-user", "", Map.of());
        handler.getSessionSharingRegistry().register("session-team", "reviewer", key, delivery).get();

        Message inbound = new Message("human-message", "req", "feishu", "physical-chat",
                new LinkedHashMap<>(Map.of("query", "approved")), 1.0D, true);
        inbound.setReqMethod(ReqMethod.CHAT_SEND);
        inbound.setStream(true);
        inbound.setUserId("physical-user");
        inbound.setBotId("app-one");
        inbound.setMetadata(new LinkedHashMap<>(Map.of("im_thread_id", "chat-one")));

        handler.handleMessage(inbound);

        Message routed = handler.consumeUserMessages(1, TimeUnit.SECONDS);
        assertThat(routed.getSessionId()).isEqualTo("session-team");
        assertThat(routed.getReqMethod()).isEqualTo(ReqMethod.TEAM_HUMAN_MESSAGE);
        assertThat(routed.isStream()).isFalse();
        assertThat(routed.getMetadata()).containsEntry("member_name", "reviewer");
        assertThat(routed.getParams()).containsEntry("member_id", "reviewer")
                .containsEntry("target_member_id", "reviewer")
                .containsEntry("body", "approved")
                .containsEntry("mode", "team");
    }

    private static final class UnusedClient implements AgentServerClient {
        @Override public CompletableFuture<Void> connect(String uri) { return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
        @Override public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) { }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            return CompletableFuture.failedFuture(new AssertionError("client must not be called"));
        }
        @Override public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
            throw new AssertionError("client must not be called");
        }
        @Override public void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler) { }
    }
}
