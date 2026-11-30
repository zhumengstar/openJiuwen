/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;

/**
 * Compatibility tests for {@link AgentAdapterFactory} and the
 * concrete Deep/Code adapters it returns. Mirrors the
 * {@code resolve_sdk_choice} + {@code create_adapter} behavior of
 * Python's {@code jiuwenswarm/server/runtime/agent_adapter/agent_adapters.py}.
 */
class AgentAdapterFactoryTest {

    @AfterEach
    void clearEnv() {
        // Best-effort: tests should not depend on a leftover JIUWENSWARM_AGENT_SDK
        // from a previous run.
    }

    @Nested
    @DisplayName("constants")
    class Constants {
        @Test
        void sdkEnvVarMatchesPython() {
            assertThat(AgentAdapterFactory.SDK_ENV_VAR).isEqualTo("JIUWENSWARM_AGENT_SDK");
        }

        @Test
        void harnessIsDefault() {
            assertThat(AgentAdapterFactory.DEFAULT_SDK).isEqualTo("harness");
        }

        @Test
        void modeConstants() {
            assertThat(AgentAdapterFactory.MODE_AGENT).isEqualTo("agent");
            assertThat(AgentAdapterFactory.MODE_CODE).isEqualTo("code");
        }
    }

    @Nested
    @DisplayName("createAdapter")
    class CreateAdapter {

        @Test
        void harnessReturnsDeepAdapter() {
            AgentAdapter adapter = AgentAdapterFactory.createAdapter("harness", "agent");
            assertThat(adapter).isNotNull();
            assertThat(adapter.getClass().getSimpleName()).isEqualTo("JiuWenSwarmDeepAdapter");
        }

        @Test
        void codeModeReturnsCodeAdapter() {
            AgentAdapter adapter = AgentAdapterFactory.createAdapter("harness", "code");
            assertThat(adapter).isInstanceOf(JiuwenSwarmCodeAdapter.class);
        }

        @Test
        void piThrowsUnsupportedOperation() {
            assertThatThrownBy(() -> AgentAdapterFactory.createAdapter("pi", "agent"))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("not yet implemented");
        }

        @Test
        void unknownSdkThrowsIllegalState() {
            assertThatThrownBy(() -> AgentAdapterFactory.createAdapter("unknown", "agent"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Unknown SDK");
        }

        @Test
        void nullSdkResolvesFromEnvOrDefault() {
            // No env var set in this test, so the default is harness.
            AgentAdapter adapter = AgentAdapterFactory.createAdapter(null, "agent");
            assertThat(adapter.getClass().getSimpleName()).isEqualTo("JiuWenSwarmDeepAdapter");
        }

        @Test
        void noArgsOverloadWorks() {
            AgentAdapter adapter = AgentAdapterFactory.createAdapter();
            assertThat(adapter).isNotNull();
        }

        @Test
        void harnessShorthandOverloadWorks() {
            AgentAdapter adapter = AgentAdapterFactory.createAdapter("harness");
            assertThat(adapter).isNotNull();
        }
    }

    @Nested
    @DisplayName("JiuWenSwarmDeepAdapter lifecycle")
    class RuntimeBehavior {

        private final AgentAdapter adapter = AgentAdapterFactory.createAdapter("harness", "agent");

        @Test
        void processMessageImplIsNowReal() {
            // An uninitialized local adapter returns a typed wire error; it
            // does not contact a provider or fabricate model output.
            AgentResponse resp = adapter.processMessageImpl(
                    new AgentRequest(), java.util.Map.of("query", "ping")).join();
            assertThat(resp).isNotNull();
        }

        @Test
        void processMessageStreamImplReturnsLazyStream() {
            AgentRequest request = new AgentRequest("req");
            request.setSessionId("session-1");
            Object publisher = adapter.processMessageStreamImpl(
                    request, java.util.Map.of("query", "ping"));
            assertThat(publisher).isInstanceOf(java.util.stream.Stream.class);
            ((java.util.stream.Stream<?>) publisher).close();
        }

        @Test
        void lifecycleMethodsReturnTypedResults() {
            AgentRequest req = new AgentRequest("req");
            req.setSessionId("session-1");
            assertThatThrownBy(() -> adapter.processInterrupt(req).join())
                    .rootCause().isInstanceOf(AgentAdapterException.class);
            assertThat(adapter.handleUserAnswer(req).join().isOk()).isFalse();
            assertThatThrownBy(() -> adapter.handleSwarmflowReply(req).join())
                    .rootCause().isInstanceOf(AgentAdapterException.class);
            assertThat(adapter.handleHeartbeat(req).join().isOk()).isFalse();
        }

        @Test
        void createInstanceIsNowReal() {
            // A non-secret dummy value satisfies local model-client
            // construction; this test performs no query/provider I/O.
            java.util.Map<String, Object> cfg = new java.util.HashMap<>();
            cfg.put("api_key", "test-dummy-key");
            cfg.put("model_name", "gpt-4o-mini");
            adapter.createInstance(cfg, "agent", null).join();
        }

        @Test
        void reloadAgentConfigUsesCurrentConfiguration() {
            java.util.Map<String, Object> cfg = new java.util.HashMap<>();
            cfg.put("api_key", "test-dummy-key");
            cfg.put("model_name", "gpt-4o-mini");
            adapter.createInstance(cfg, "agent", null).join();
            adapter.reloadAgentConfig(null, java.util.Map.of("model_name", "gpt-4o-mini"), null).join();
        }
    }
}
