package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class E2AServeBridgeTest {
    @Test
    void mapsMessagesAndEnvelopeIdentityToServeRequest() {
        E2AEnvelope envelope = envelope(false, Map.<String, Object>ofEntries(
                Map.entry("messages", List.of(Map.of("role", "system", "content", "rules"), "ignored")),
                Map.entry("mode", "code"), Map.entry("sub_mode", "plan"),
                Map.entry("project_id", "project-a"), Map.entry("workspace_dir", "/tmp/project-a"),
                Map.entry("channel_policy_revision", "channel-v2"), Map.entry("model_name", "model-a"),
                Map.entry("model_revision", "profile-v2"), Map.entry("model_tool_revision", "model-v3"),
                Map.entry("skill_revision", "skill-v4"), Map.entry("runtime_revision", "runtime-v5")));
        ServeRequest request = E2AServeBridge.toServeRequest(envelope);

        assertThat(request.getConversationId()).isEqualTo("session-1");
        assertThat(request.getUserId()).isEqualTo("alice");
        assertThat(request.getTenantId()).isEqualTo("alice");
        assertThat(request.isStream()).isFalse();
        assertThat(request.getMessages()).containsExactly(Map.of("role", "system", "content", "rules"));
        assertThat(request.getMetadata()).containsEntry("request_id", "request-1")
                .containsEntry("channel_id", "web")
                .containsEntry("mode", "code")
                .containsEntry("sub_mode", "plan")
                .containsEntry("project_id", "project-a")
                .containsEntry("workspace_dir", "/tmp/project-a")
                .containsEntry("model_name", "model-a")
                .containsEntry("model_revision", "profile-v2")
                .containsEntry("channel_policy_revision", "channel-v2")
                .containsEntry("model_tool_revision", "model-v3")
                .containsEntry("skill_revision", "skill-v4")
                .containsEntry("runtime_revision", "runtime-v5");
    }

    @Test
    void fallsBackFromQueryToContentAndThenToEmptyUserMessage() {
        ServeRequest content = E2AServeBridge.toServeRequest(envelope(true, Map.of("content", "hello")));
        assertThat(content.isStream()).isTrue();
        assertThat(content.getMessages()).singleElement()
                .satisfies(message -> assertThat(message).containsEntry("content", "hello"));

        E2AEnvelope anonymous = envelope(false, Map.of("query", " "));
        anonymous.setUserId(null);
        ServeRequest empty = E2AServeBridge.toServeRequest(anonymous);
        assertThat(empty.getUserId()).isEqualTo("anonymous");
        assertThat(empty.getMessages()).singleElement()
                .satisfies(message -> assertThat(message).containsEntry("content", ""));
    }

    @Test
    void mapsUnaryChunksAndErrorsToCanonicalWireFrames() {
        E2AEnvelope envelope = envelope(true, Map.of("query", "hello"));
        Map<String, Object> unary = E2AServeBridge.toWireUnary(
                new QueryResponse(Map.of("content", "answer"), "session-1"), envelope, "response-1");
        Map<String, Object> chunk = E2AServeBridge.toWireChunk(
                new QueryChunk(QueryChunk.TYPE_CHUNK, "piece"), envelope, "response-1", 2, false);
        Map<String, Object> nullChunk = E2AServeBridge.toWireChunk(
                new QueryChunk(QueryChunk.TYPE_CHUNK, null), envelope, "response-1", 3, true);
        Map<String, Object> error = E2AServeBridge.toWireError(
                envelope, "response-1", "FAILED", "boom");

        assertThat(unary).containsEntry("response_kind", "e2a.complete").containsEntry("request_id", "request-1");
        assertThat(String.valueOf(unary.get("body"))).contains("answer");
        assertThat(chunk).containsEntry("response_kind", "e2a.chunk").containsEntry("sequence", 2);
        assertThat(String.valueOf(chunk.get("body"))).contains("piece");
        assertThat(String.valueOf(nullChunk.get("body"))).contains("{}");
        assertThat(error).containsEntry("status", "failed");
        assertThat(String.valueOf(error.get("body"))).contains("FAILED", "boom");
    }

    private static E2AEnvelope envelope(boolean stream, Map<String, Object> params) {
        E2AEnvelope envelope = new E2AEnvelope();
        envelope.setRequestId("request-1");
        envelope.setChannel("web");
        envelope.setSessionId("session-1");
        envelope.setUserId("alice");
        envelope.setStream(stream);
        envelope.setParams(new java.util.LinkedHashMap<>(params));
        return envelope;
    }
}
