/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.LocalSysOpFallback;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies once-only initialization and failure protection at Handler entry points.
 *
 * @since 0.1.2
 */
class AgentInstanceCustomizerHandlerTest {
    @Test
    void configuresHostBeforeSkillFallbackAndCapabilityInstallation() {
        ReActAgent agent = mock(ReActAgent.class);
        List<String> calls = new ArrayList<>();
        LocalSysOpFallback fallback = mock(LocalSysOpFallback.class);
        Mockito.doAnswer(invocation -> {
            calls.add("metadata");
            return null;
        }).when(fallback).prepare(agent);
        var handler = new JiuwenCoreAgentExtHandler(agent);
        handler.setSkillSysOpFallback(fallback);
        handler.configureInstanceCustomization("business", List.of(new AgentInstanceCustomizer() {
            @Override
            public void configureHost(String agentId, Object actualAgent) {
                calls.add("host");
            }

            @Override
            public void customize(String agentId, Object actualAgent) {
                calls.add("capabilities");
            }
        }));
        try (var runner = mockStatic(Runner.class)) {
            handler.start();
            assertThat(calls).containsExactly("host", "metadata", "capabilities", "metadata");
            handler.stop();
        } finally {
            handler.stop();
        }
    }

    @Test
    void singletonInitializesOnceAndFreezesConfiguration() {
        ReActAgent agent = mock(ReActAgent.class);
        List<String> calls = new ArrayList<>();
        RecordingHandler handler = new RecordingHandler(agent, calls);
        handler.configureInstanceCustomization("business", List.of((id, actual) -> {
                    assertThat(id).isEqualTo("business");
                    assertThat(actual).isSameAs(agent);
                    calls.add("first");
                }, (id, actual) -> calls.add("second")));
        try (var runner = mockStatic(Runner.class)) {
            assertThatThrownBy(() -> handler.query(request())).isInstanceOf(IllegalStateException.class);
            handler.start();
            handler.start();
            handler.query(request());
            handler.streamQuery(request(), mock(QueryStreamObserver.class));
            assertThat(calls).containsExactly("first", "second", "install", "invoke", "install", "stream");
            assertThatThrownBy(() -> handler.configureInstanceCustomization("other", List.of()))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> handler.setAgentManager(new AgentInstanceManager(mock(AgentFactory.class))))
                    .isInstanceOf(IllegalStateException.class);
            handler.stop();
            runner.verify(Runner::start, times(1));
        } finally {
            handler.stop();
        }
    }

    @Test
    void noCustomizersKeepLazyInitializationAndDoNotRequireId() {
        DeepAgent agent = mock(DeepAgent.class);
        var handler = new JiuwenCoreAgentExtHandler(agent);
        try (var runner = mockStatic(Runner.class)) {
            handler.start();
            verify(agent, never()).ensureInitialized();
            verify(agent, never()).getConfig();
            handler.stop();
        } finally {
            handler.stop();
        }
    }

    @Test
    void deepAgentIsInitializedBeforeCustomizeCallback() {
        var old = RunnerConfig.getRunnerConfig().getCheckpointerConfig();
        RunnerConfig.getRunnerConfig().setCheckpointerConfig(new CheckpointerConfig("redis", Map.of()));
        DeepAgent agent = mock(DeepAgent.class);
        DeepAgentConfig config = new DeepAgentConfig();
        when(agent.getConfig()).thenReturn(config);
        var handler = new JiuwenCoreAgentExtHandler(agent);
        handler.configureInstanceCustomization("business", List.of((id, actual) -> {
            verify(agent).ensureInitialized();
            assertThat(config.getTodoStorageType()).isEqualTo("checkpointer_redis");
        }));
        try (var runner = mockStatic(Runner.class)) {
            handler.start();
            handler.stop();
        } finally {
            handler.stop();
            RunnerConfig.getRunnerConfig().setCheckpointerConfig(old);
        }
    }

    @Test
    void singletonFailureRejectsExecutionAndLeavesShutdownToOwner() {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.isInitialized()).thenReturn(true);
        var failure = new IllegalArgumentException("extension failed");
        AtomicInteger attempted = new AtomicInteger();
        AgentInstanceCustomizer later = mock(AgentInstanceCustomizer.class);
        var handler = new JiuwenCoreAgentExtHandler(agent);
        handler.configureInstanceCustomization("business", List.of((id, actual) -> {
            attempted.incrementAndGet();
            throw failure;
        }, later));
        try (var runner = mockStatic(Runner.class)) {
            try {
                assertThatThrownBy(handler::start).isSameAs(failure);
                assertThatThrownBy(handler::start).hasCauseReference(failure);
                assertThatThrownBy(() -> handler.query(request())).hasCauseReference(failure);
                assertThatThrownBy(() -> handler.streamQuery(request(), mock(QueryStreamObserver.class)))
                        .hasCauseReference(failure);
                assertThatThrownBy(() -> handler.prepareTask(request())).hasCauseReference(failure);
                assertThat(attempted.get()).isEqualTo(1);
                verify(later, never()).customize("business", agent);
                verify(agent, never()).destroy();
                runner.verify(Runner::stop, never());
            } finally {
                handler.stop();
            }
            runner.verify(Runner::stop, times(1));
        }
    }

    @Test
    void taskObjectsAreCustomizedOnceAndReleasedThroughExistingPaths() {
        AgentFactory factory = mock(AgentFactory.class);
        BaseAgent first = mock(BaseAgent.class);
        BaseAgent second = mock(BaseAgent.class);
        when(factory.create()).thenReturn(first, second);
        var manager = new AgentInstanceManager(factory);
        List<Object> customized = new ArrayList<>();
        var handler = new RecordingHandler(new Object(), new ArrayList<>());
        handler.setAgentManager(manager);
        handler.configureInstanceCustomization("business", List.of((id, actual) -> {
            assertThat(id).isEqualTo("business");
            customized.add(actual);
        }));
        try (var runner = mockStatic(Runner.class)) {
            assertThatThrownBy(() -> handler.prepareTask(request())).isInstanceOf(IllegalStateException.class);
            handler.start();
            assertThat(customized).isEmpty();
            var token = handler.prepareTask(request());
            handler.query(request());
            handler.streamQuery(request(), mock(QueryStreamObserver.class));
            // managed 生命周期内不销毁（interrupt/resume 要求资源跨调用保持）；completeTask 恰一次
            verify(factory, never()).destroy(first);
            handler.completeTask(token);
            handler.completeTask(token);
            verify(factory, times(1)).destroy(first);
            handler.query(request());
            verify(factory, times(1)).destroy(second);
            assertThat(customized).containsExactly(first, second);
            handler.stop();
        } finally {
            handler.stop();
        }
    }

    @Test
    void validatesActualTaskProductAndRecoversWithFreshInstance() {
        AgentFactory factory = mock(AgentFactory.class);
        BaseAgent valid = mock(BaseAgent.class);
        when(factory.create()).thenReturn("not-an-instance", valid);
        var manager = new AgentInstanceManager(factory);
        var customizer = mock(AgentInstanceCustomizer.class);
        var handler = new JiuwenCoreAgentExtHandler(mock(BaseAgent.class));
        handler.setAgentManager(manager);
        handler.configureInstanceCustomization("business", List.of(customizer));
        try (var runner = mockStatic(Runner.class)) {
            handler.start();
            assertThatThrownBy(() -> handler.prepareTask(request())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("business").hasMessageContaining("java.lang.String");
            verify(customizer, never()).customize("business", "not-an-instance");
            verify(factory).destroy("not-an-instance");
            assertThat(manager.get("task")).isNull();
            var token = handler.prepareTask(request());
            verify(customizer).customize("business", valid);
            handler.completeTask(token);
            handler.stop();
        } finally {
            handler.stop();
        }
    }

    @Test
    void unsupportedSingletonFailsBeforeCallback() {
        var customizer = mock(AgentInstanceCustomizer.class);
        Object unsupported = new Object();
        var handler = new JiuwenCoreAgentExtHandler(unsupported);
        handler.configureInstanceCustomization("business", List.of(customizer));
        try (var runner = mockStatic(Runner.class)) {
            assertThatThrownBy(handler::start).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("java.lang.Object");
            verify(customizer, never()).customize("business", unsupported);
        } finally {
            handler.stop();
        }
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("task");
        return request;
    }

    private static final class RecordingHandler extends JiuwenCoreAgentExtHandler {
        private final List<String> calls;

        private RecordingHandler(Object agent, List<String> calls) {
            super(agent);
            this.calls = calls;
        }

        @Override
        protected void installBeforeRun(Object agent) {
            calls.add("install");
        }

        @Override
        protected Object executeAgent(Map<String, Object> inputs, Object session) {
            calls.add("invoke");
            return Map.of("content", "done");
        }

        @Override
        protected Iterator<Object> executeAgentStreaming(
                Map<String, Object> inputs, Object session, List<StreamMode> streamModes) {
            calls.add("stream");
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "done"))).iterator();
        }
    }
}
