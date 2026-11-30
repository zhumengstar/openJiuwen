/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Smoke tests for the Java port of Python's
 * {@code JiuWenSwarmDeepAdapter} (12,260 Python lines).
 *
 * <p>The Python class is 200+ methods; Java preserves its public execution
 * contract using Agent Runtime Java rather than copying Python-internal class
 * boundaries. These tests assert:
 * <ol>
 *   <li>The class loads, the constructor initialises state, and the
 *       accessors return expected defaults.</li>
 *   <li>Runtime streaming preserves reasoning, text and terminal events.</li>
 *   <li>The class-level constants match the Python originals.</li>
 * </ol>
 *
 */
class JiuWenSwarmDeepAdapterTest {

    private final JiuWenSwarmDeepAdapter adapter = new JiuWenSwarmDeepAdapter();

    @Nested
    @DisplayName("class-level constants")
    class Constants {

        @Test
        void idleTtlIsTwoHours() {
            assertThat(JiuWenSwarmDeepAdapter.SESSION_ADAPTER_IDLE_TTL_SEC)
                    .isEqualTo(2L * 60L * 60L);
        }

        @Test
        void evictBatchIsThree() {
            assertThat(JiuWenSwarmDeepAdapter.SESSION_ADAPTER_EVICT_BATCH_SIZE)
                    .isEqualTo(3);
        }

        @Test
        void reloadRetryIntervalIsThirtySeconds() {
            assertThat(JiuWenSwarmDeepAdapter.SESSION_ADAPTER_RELOAD_RETRY_INTERVAL_SEC)
                    .isEqualTo(30.0);
        }

        @Test
        void agentCardIdMatchesPython() {
            // The Python source exposes _AGENT_CARD_ID; the Java port
            // uses a public constant for downstream wiring.
            assertThat(JiuWenSwarmDeepAdapter.AGENT_CARD_ID)
                    .isEqualTo("jiuwenswarm.deep.main");
        }
    }

    @Nested
    @DisplayName("default state")
    class DefaultState {

        @Test
        void agentNameDefaultsToMainAgent() {
            assertThat(adapter.getAgentName()).isEqualTo("main_agent");
        }

        @Test
        void workspaceDirStartsAsNull() {
            // Mirrors Python: __init__ sets workspaceDir only if config
            // provides one. Default null until create_instance runs.
            assertThat(adapter.getWorkspaceDir()).isNull();
        }

        @Test
        void projectDirStartsAsNull() {
            assertThat(adapter.getProjectDir()).isNull();
        }

        @Test
        void isCodeAgentDefaultsFalse() {
            assertThat(adapter.isCodeAgent()).isFalse();
        }

        @Test
        void activeSessionCountStartsAtZero() {
            assertThat(adapter.activeSessionCount()).isZero();
        }

        @Test
        void collectionsAreEmptyButNonNull() {
            // The collections must be initialised so callers can mutate
            // them without NPE before create_instance runs.
            assertThat(adapter.configCache).isNotNull().isEmpty();
            assertThat(adapter.sessionAgentTasks).isNotNull().isEmpty();
            assertThat(adapter.sessionAdapters).isNotNull().isEmpty();
            assertThat(adapter.activeSessionIds).isNotNull().isEmpty();
            assertThat(adapter.modelCache).isNotNull().isEmpty();
            assertThat(adapter.modelNameToKeys).isNotNull().isEmpty();
        }
    }

    @Nested
    @DisplayName("Agent Runtime bridge")
    class RuntimeBridge {

        @Test
        void createInstanceIsNowRealAndSucceeds() {
            // Phase 2.7.1 wired createInstance to call
            // SwarmAgentFactory.build(...) via the agent-core SDK.
            // It now succeeds and stores the assembled DeepAgent.
            // The exact DeepAgent class is opaque (Object field); we
            // just check the future completes without throwing and
            // that the `instance` field is populated afterwards.
            assertThat(adapter.instance).isNull();
            java.util.Map<String, Object> cfg = new java.util.HashMap<>();
            cfg.put("api_key", "test-dummy-key");
            cfg.put("model_name", "gpt-4o-mini");
            adapter.createInstance(cfg, "agent", null).join();
            assertThat(adapter.instance).isNotNull();
        }

        @Test
        void unaryExecutionUsesServeOrchestrator() {
            FakeOrchestrator runtime = new FakeOrchestrator();
            JiuWenSwarmDeepAdapter active = new JiuWenSwarmDeepAdapter(runtime);
            AgentResponse response = active.processMessageImpl(request(), Map.of("query", "ping")).join();
            assertThat(response.isOk()).isTrue();
            assertThat(response.getPayload()).containsEntry("content", "pong");
            assertThat(runtime.lastRequest.lastUserQuery()).contains("\"content\":\"ping\"");
            active.close();
        }

        @Test
        void streamingPreservesReasoningToolsTextAndOneTerminal() {
            FakeOrchestrator runtime = new FakeOrchestrator();
            JiuWenSwarmDeepAdapter active = new JiuWenSwarmDeepAdapter(runtime);
            Object publisher = active.processMessageStreamImpl(request(), Map.of("query", "ping"));
            assertThat(publisher).isInstanceOf(Stream.class);
            @SuppressWarnings("unchecked")
            List<AgentResponseChunk> chunks = ((Stream<AgentResponseChunk>) publisher).toList();
            assertThat(chunks).extracting(chunk -> chunk.getPayload().get("event_type"))
                    .containsExactly("chat.reasoning", "chat.tool_call", "chat.tool_result",
                            "chat.delta", "chat.final");
            assertThat(chunks).filteredOn(AgentResponseChunk::isComplete).hasSize(1);
            assertThat(chunks.get(1).getPayload()).containsEntry("tool_name", "swarm.workspace.echo")
                    .containsEntry("tool_call_id", "call-1");
            assertThat(chunks.get(2).getPayload()).containsEntry("tool_call_id", "call-1")
                    .containsEntry("result", "pong");
            assertThat(chunks.get(4).getPayload()).containsEntry("content", "pong");
            assertThat(runtime.lastRequest.isStream()).isTrue();
            active.close();
        }

        @Test
        void interruptAndResetDelegateBySession() {
            FakeOrchestrator runtime = new FakeOrchestrator();
            JiuWenSwarmDeepAdapter active = new JiuWenSwarmDeepAdapter(runtime);
            assertThat(active.processInterrupt(request()).join().isOk()).isTrue();
            active.reset("session-1").join();
            assertThat(runtime.cancelled).containsExactly("session-1");
            assertThat(runtime.reset).containsExactly("session-1");
            active.close();
        }

        @Test
        void closingLazyStreamCancelsTheOwningRuntimeSession() {
            DeferredOrchestrator runtime = new DeferredOrchestrator();
            JiuWenSwarmDeepAdapter active = new JiuWenSwarmDeepAdapter(runtime);
            @SuppressWarnings("unchecked")
            Stream<AgentResponseChunk> stream = (Stream<AgentResponseChunk>) active
                    .processMessageStreamImpl(request(), Map.of("query", "ping"));
            stream.close();
            assertThat(runtime.cancelled).containsExactly("session-1");
            active.close();
        }
    }

    @Test
    void agentCardAccessorExposesId() {
        // Sanity check: the accessor returns the same value as the
        // constant. Keeps the public surface documented via test.
        assertThat(adapter.getAgentCardId()).isEqualTo(JiuWenSwarmDeepAdapter.AGENT_CARD_ID);
    }

    @Test
    void implementsAgentAdapter() {
        // The Java port implements the AgentAdapter interface so
        // AgentAdapterFactory can return it without cast.
        assertThat(adapter).isInstanceOf(AgentAdapter.class);
    }

    @Test
    void uninitializedAdapterReturnsTypedError() {
        AgentRequest request = request();
        AgentResponse response = adapter.processMessageImpl(request, Map.of("query", "ping")).join();
        assertThat(response.isOk()).isFalse();
        assertThat(response.getMetadata()).containsEntry("code", "ADAPTER_NOT_INITIALIZED");
    }

    @SuppressWarnings("unused")
    private AgentResponse ignored() {
        // Touch the type so the test class can be referenced as
        // AgentResponse even before the response types are filled in.
        return null;
    }

    private static AgentRequest request() {
        AgentRequest request = new AgentRequest("request-1");
        request.setSessionId("session-1");
        request.setChannelId("web");
        request.setUserId("user-1");
        request.setParams(new java.util.LinkedHashMap<>(Map.of("query", "ping", "language", "en")));
        return request;
    }

    private static final class FakeOrchestrator implements ServeOrchestrator {
        private final List<String> cancelled = new ArrayList<>();
        private final List<String> reset = new ArrayList<>();
        private ServeRequest lastRequest;

        @Override
        public QueryResponse query(ServeRequest request) {
            lastRequest = request;
            return new QueryResponse(Map.of("content", "pong"), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            lastRequest = request;
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "llm_reasoning", "content", "think")));
            Map<String, Object> call = Map.of(
                    "index", 0, "id", "call-1", "type", "function",
                    "function", Map.of("name", "swarm.workspace.echo",
                            "arguments", "{\"text\":\"ping\"}"));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "llm_output", "payload", Map.of("tool_calls", List.of(call)))));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "tool_output", "payload", Map.of(
                            "tool_name", "swarm.workspace.echo", "tool_call_id", "call-1",
                            "content", "pong"))));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "pong"));
            observer.onComplete();
        }

        @Override
        public void cancelActive(String conversationId) {
            cancelled.add(conversationId);
        }

        @Override
        public void resetConversation(String conversationId) {
            reset.add(conversationId);
        }
    }

    private static final class DeferredOrchestrator implements ServeOrchestrator {
        private final List<String> cancelled = new ArrayList<>();

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse(Map.of(), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            // Intentionally left open until the consumer closes the lazy stream.
        }

        @Override
        public void cancelActive(String conversationId) {
            cancelled.add(conversationId);
        }

        @Override
        public void resetConversation(String conversationId) {
        }
    }
}
