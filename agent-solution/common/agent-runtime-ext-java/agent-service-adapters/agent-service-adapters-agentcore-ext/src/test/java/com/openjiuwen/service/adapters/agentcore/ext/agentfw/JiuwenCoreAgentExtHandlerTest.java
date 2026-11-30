/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ConversationBusyException;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillsNotReadyException;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for {@link JiuwenCoreAgentExtHandler} per-Task Agent lifecycle
 * and quota tracker integration (DFX-002 U-46~U-53). Admission quota release
 * is owned by {@code A2AAgentExecutor} in the runtime module — the handler no
 * longer touches the admission gate.
 *
 * @since 0.1.2
 */
class JiuwenCoreAgentExtHandlerTest {
    @Test
    @SuppressWarnings("unchecked")
    void ordinaryJavaAgentRemainsSupportedForQuery() {
        var agents = mock(AgentInstanceManager.class);
        var actual = new OrdinaryJavaAgent();
        when(agents.acquire("ordinary-query")).thenReturn(actual);
        var handler = new JiuwenCoreAgentExtHandler(actual);
        handler.setAgentManager(agents);

        assertThat((Map<String, Object>) handler.query(request("ordinary-query", "hello")).getResult())
                .containsEntry("content", "ordinary");
        verify(agents).release("ordinary-query", actual);
    }

    @Test
    void coldSkillRequestsRejectBeforeAgentOrDirectoryAdmission() {
        var hub = mock(SkillHubManager.class);
        Mockito.doThrow(
                new SkillsNotReadyException())
                .when(hub).requireSkillsReady();
        var agents = mock(AgentInstanceManager.class);
        var handler = new JiuwenCoreAgentExtHandler(new Object());
        handler.setSkillHubManager(hub);
        handler.setAgentManager(agents);
        handler.setSkillInvocationGuard(
                new SkillInvocationGuard(timeout -> {
            throw new AssertionError("Cold requests must not wait for a directory permit");
        }, Duration.ofSeconds(1)));

        assertThatThrownBy(() -> handler.query(request("cold", "run")))
                .isInstanceOf(
                SkillsNotReadyException.class);
        assertThatThrownBy(() -> handler.streamQuery(request("cold", "run"), collectingObserver(new ArrayList<>())))
                .isInstanceOf(
                SkillsNotReadyException.class);
        verify(agents, never()).acquire(any());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void preparesTodoBeforeInstallUnlessInitialized(boolean streaming, boolean initialized) {
        CheckpointerConfig previous = RunnerConfig.getRunnerConfig().getCheckpointerConfig();
        RunnerConfig.getRunnerConfig().setCheckpointerConfig(new CheckpointerConfig("redis", Map.of()));
        DeepAgentConfig config = new DeepAgentConfig();
        DeepAgent taskAgent = mock(DeepAgent.class);
        when(taskAgent.getConfig()).thenReturn(new DeepAgentConfig());
        when(taskAgent.getAgent()).thenReturn(mock(ReActAgent.class));
        when(taskAgent.getConfig()).thenReturn(config);
        when(taskAgent.isInitialized()).thenReturn(initialized);
        AgentInstanceManager manager = mock(AgentInstanceManager.class);
        when(manager.acquire("todo-task")).thenReturn(taskAgent);
        AtomicReference<Object> installed = new AtomicReference<>();
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new Object()) {
            @Override
            protected void installBeforeRun(Object agent) {
                installed.set(agent);
                assertThat(config.getTodoStorageType()).isEqualTo(initialized ? "file" : "checkpointer_redis");
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                assertThat(currentTaskAgent.get()).isSameAs(taskAgent);
                return Map.of("content", "ready");
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(
                    Map<String, Object> inputs, Object session, List<StreamMode> modes) {
                assertThat(currentTaskAgent.get()).isSameAs(taskAgent);
                return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ready"))).iterator();
            }
        };
        handler.setAgentManager(manager);
        try {
            if (streaming) {
                handler.streamQuery(request("todo-task", "hello"), collectingObserver(new ArrayList<>()));
            } else {
                handler.query(request("todo-task", "hello"));
            }
            assertThat(installed.get()).isSameAs(taskAgent);
            assertThat(config.isTodoStorageTypeExplicit()).isEqualTo(!initialized);
            verify(manager).release("todo-task", taskAgent);
            verify(taskAgent, never()).ensureInitialized();
        } finally {
            RunnerConfig.getRunnerConfig().setCheckpointerConfig(previous);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamQuery_usesPerTaskAgent_notSingleton() {
        IdentityStreamAgent singletonAgent = new IdentityStreamAgent("singleton");
        IdentityStreamAgent perTaskAgent = new IdentityStreamAgent("per-task");

        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-per-task")).thenReturn(perTaskAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(singletonAgent);
        handler.setAgentManager(agentManager);

        List<QueryChunk> chunks = new ArrayList<>();
        handler.streamQuery(request("c-per-task", "hello"), collectingObserver(chunks));

        assertThat(chunks).hasSize(1);
        Map<String, Object> data = (Map<String, Object>) chunks.get(0).getData();
        assertThat(data.get("payload")).isEqualTo(Map.of("content", "per-task"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void query_usesPerTaskAgent_notSingleton() {
        IdentityInvokeAgent singletonAgent = new IdentityInvokeAgent("singleton");
        IdentityInvokeAgent perTaskAgent = new IdentityInvokeAgent("per-task");

        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-per-task-invoke")).thenReturn(perTaskAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(singletonAgent);
        handler.setAgentManager(agentManager);

        QueryResponse response = handler.query(request("c-per-task-invoke", "hello"));

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "per-task");
    }

    @Test
    void streamQuery_exception_finally_releasesAll() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        ThrowingStreamAgent throwingAgent = new ThrowingStreamAgent();
        when(agentManager.acquire("c-except")).thenReturn(throwingAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("unused"));
        handler.setAgentManager(agentManager);

        handler.streamQuery(request("c-except", "fail"), collectingObserver(new ArrayList<>()));

        verify(agentManager).release("c-except", throwingAgent);
    }

    @Test
    void query_exception_finally_releasesAll() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        ThrowingInvokeAgent throwingAgent = new ThrowingInvokeAgent();
        when(agentManager.acquire("c-except-q")).thenReturn(throwingAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("unused"));
        handler.setAgentManager(agentManager);

        catchThrowable(() -> handler.query(request("c-except-q", "fail")));

        verify(agentManager).release("c-except-q", throwingAgent);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamQuery_finally_removesThreadLocal() {
        IdentityStreamAgent firstAgent = new IdentityStreamAgent("first");
        IdentityStreamAgent secondAgent = new IdentityStreamAgent("second");

        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-threadlocal")).thenReturn(firstAgent).thenReturn(secondAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("singleton"));
        handler.setAgentManager(agentManager);

        List<QueryChunk> chunks1 = new ArrayList<>();
        handler.streamQuery(request("c-threadlocal", "hello"), collectingObserver(chunks1));
        assertThat(handler.currentTaskAgent.get()).isNull();
        assertThat(((Map<String, Object>) chunks1.get(0).getData()).get("payload"))
                .isEqualTo(Map.of("content", "first"));

        List<QueryChunk> chunks2 = new ArrayList<>();
        handler.streamQuery(request("c-threadlocal", "hello"), collectingObserver(chunks2));
        assertThat(handler.currentTaskAgent.get()).isNull();
        assertThat(((Map<String, Object>) chunks2.get(0).getData()).get("payload"))
                .isEqualTo(Map.of("content", "second"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void disabledSkillHubUsesCoreRunnerForBaseAgentInvocations() {
        var manager = mock(AgentInstanceManager.class);
        var perTaskAgent = new IdentityInvokeAgent("direct-runner");
        when(manager.acquire("direct-runner")).thenReturn(perTaskAgent);
        var handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("unused"));
        handler.setAgentManager(manager);

        QueryResponse response = handler.query(request("direct-runner", "hello"));

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "direct-runner");
        assertThat(handler.currentSkillStream.get()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void disabledSkillHubUsesCoreRunnerForBaseAgentStreams() {
        var manager = mock(AgentInstanceManager.class);
        var perTaskAgent = new IdentityStreamAgent("direct-runner-stream");
        when(manager.acquire("direct-runner-stream")).thenReturn(perTaskAgent);
        var handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("unused"));
        handler.setAgentManager(manager);

        List<QueryChunk> chunks = new ArrayList<>();
        handler.streamQuery(request("direct-runner-stream", "hello"), collectingObserver(chunks));

        assertThat(chunks).hasSize(1);
        assertThat(((Map<String, Object>) chunks.get(0).getData()).get("payload"))
                .isEqualTo(Map.of("content", "direct-runner-stream"));
        assertThat(handler.currentSkillStream.get()).isNull();
    }

    @Test
    void disabledSkillHubDeepAgentUsesCoreRunner() {
        DeepAgent taskAgent = mock(DeepAgent.class, Mockito.RETURNS_DEEP_STUBS);
        when(taskAgent.getConfig()).thenReturn(new DeepAgentConfig());
        when(taskAgent.getCard()).thenReturn(AgentCard.builder().id("direct-deep").build());
        var manager = mock(AgentInstanceManager.class);
        when(manager.acquire("direct-deep")).thenReturn(taskAgent);
        var handler = new JiuwenCoreAgentExtHandler(new Object());
        handler.setAgentManager(manager);

        handler.query(request("direct-deep", "hello"));

        verify(taskAgent, never()).ensureInitialized();
    }

    @Test
    void enabledSkillHubDeepAgentStillUsesProtectedExecution() {
        var hub = mock(SkillHubManager.class);
        DeepAgent taskAgent = mock(DeepAgent.class, Mockito.RETURNS_DEEP_STUBS);
        when(taskAgent.getConfig()).thenReturn(new DeepAgentConfig());
        when(taskAgent.getCard()).thenReturn(AgentCard.builder().id("protected-deep").build());
        var manager = mock(AgentInstanceManager.class);
        when(manager.acquire("protected-deep")).thenReturn(taskAgent);
        var handler = new JiuwenCoreAgentExtHandler(new Object());
        handler.setSkillHubManager(hub);
        handler.setAgentManager(manager);

        handler.query(request("protected-deep", "hello"));

        verify(taskAgent).ensureInitialized();
    }

    @Test
    void executeAgent_bindingLost_failsLoud() {
        // Issue #154: a lost per-Task binding must fail loudly instead of
        // silently running the shared singleton agent.
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));

        assertThatThrownBy(() -> handler.executeAgent(Map.of(), "session")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Per-Task agent binding lost");
    }

    @Test
    void executeAgentStreaming_bindingLost_failsLoud() {
        // Issue #154: same contract for the streaming template method.
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("singleton"));

        assertThatThrownBy(() -> handler.executeAgentStreaming(Map.of(), "session", List.of(StreamMode.OUTPUT)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Per-Task agent binding lost");
    }

    @Test
    void executeAgent_onDifferentThread_failsLoud_crossThreadRepro() throws Exception {
        // Issue #154 reproduction: the binding set on the entering thread is
        // invisible to another thread (bare ThreadLocal does not propagate),
        // and the cross-thread execution must fail instead of degrading.
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));
        handler.currentTaskAgent.set(new IdentityInvokeAgent("per-task"));

        AtomicReference<Throwable> failure = new AtomicReference<>();
        // A pooled worker is still a different thread than the entering one,
        // so the ThreadLocal invisibility reproduction is preserved.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            pool.submit(() -> {
                try {
                    handler.executeAgent(Map.of(), "session");
                } catch (RuntimeException | Error thrown) {
                    failure.set(thrown);
                }
            }).get(5L, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Per-Task agent binding lost");
        // The entering thread's binding is untouched by the failure.
        assertThat(handler.currentTaskAgent.get()).isNotNull();
        handler.currentTaskAgent.remove();
    }

    @Test
    void streamQuery_conversationBusy_wrapsAsStructuredError() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-busy"))
                .thenThrow(new ConversationBusyException("Conversation" + " already has an active agent: c-busy"));

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("unused"));
        handler.setAgentManager(agentManager);

        assertThatThrownBy(() -> handler.streamQuery(request("c-busy", "hello"), collectingObserver(new ArrayList<>())))
                .isInstanceOfSatisfying(AgentExecutionException.class, ex -> {
                    assertThat(ex.getMessage()).contains("Conversation busy");
                    assertThat(ex.getDescriptor().code()).isEqualTo("CONVERSATION_BUSY");
                    assertThat(ex.getDescriptor().isRetryable()).isTrue();
                    assertThat(ex.getCause()).isInstanceOf(ConversationBusyException.class);
                });
    }

    @Test
    void query_conversationBusy_wrapsAsStructuredError() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-busy-q"))
                .thenThrow(new ConversationBusyException("Conversation" + " already has an active agent: c-busy-q"));

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("unused"));
        handler.setAgentManager(agentManager);

        assertThatThrownBy(() -> handler.query(request("c-busy-q", "hello")))
                .isInstanceOfSatisfying(AgentExecutionException.class, ex -> {
                    assertThat(ex.getMessage()).contains("Conversation busy");
                    assertThat(ex.getDescriptor().code()).isEqualTo("CONVERSATION_BUSY");
                    assertThat(ex.getDescriptor().isRetryable()).isTrue();
                    assertThat(ex.getCause()).isInstanceOf(ConversationBusyException.class);
                });
    }

    @Test
    void prepareTask_cachesAgent_completeTaskReleasesIt() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        Object agent = new IdentityInvokeAgent("per-task");
        when(agentManager.acquire("c-lifecycle")).thenReturn(agent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));
        handler.setAgentManager(agentManager);

        Optional<Object> token = handler.prepareTask(request("c-lifecycle", "hello"));
        assertThat(token).isPresent();

        QueryResponse response = handler.query(request("c-lifecycle", "hello"));
        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "per-task");
        // no release within the managed lifecycle (before completeTask): the interrupt/resume protocol
        // requires one prepareTask's resources to stay available across handler calls (2026-10-26 review)
        verify(agentManager, never()).release("c-lifecycle", agent);

        handler.completeTask(token);
        verify(agentManager).release("c-lifecycle", agent);
    }

    @Test
    void prepareOnce_resumeMany_sameAgentKeptUntilCompleteTask() throws InterruptedException {
        // Review acceptance criterion (handler-side lock): one prepareTask drives many handler calls
        // (interrupt→resume shape) — the same agent instance throughout (no re-create, no sharing with
        // another task), no release between calls, exactly one release at completeTask
        IdentityStreamAgent shared = new IdentityStreamAgent("resume-agent");
        List<Object> usedAgents = new CopyOnWriteArrayList<>();
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-resume")).thenReturn(shared);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("unused")) {
            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                usedAgents.add(currentTaskAgent.get());
                return List.<Object>of(new OutputSchema("llm_output", 0,
                        Map.of("content", "round"))).iterator();
            }
        };
        handler.setAgentManager(agentManager);

        Optional<Object> token = handler.prepareTask(request("c-resume", "first"));
        assertThat(token).isPresent();

        // three calls simulate interrupt→resume→resume within one task lifecycle
        for (int round = 1; round <= 3; round++) {
            handler.streamQuery(request("c-resume", "round-" + round),
                    collectingObserver(new ArrayList<>()));
        }
        assertThat(usedAgents).hasSize(3);
        assertThat(usedAgents).allSatisfy(used -> assertThat(used).isSameAs(shared));
        verify(agentManager, never()).release("c-resume", shared);

        handler.completeTask(token);
        verify(agentManager, times(1)).release("c-resume", shared);
        // exactly one acquire per lifecycle (no re-create, no cross-task instance sharing)
        verify(agentManager, times(1)).acquire("c-resume");
    }

    @Test
    void mixedEntry_sharedManagedAgent_directCallerKeepsSlotForOwner() throws InterruptedException {
        // Mixed entry (a compat direct call hits an in-flight managed task): the direct caller shares
        // the cached agent and its tail must not release/destroy the owner's slot (containsKey
        // conservative semantics); the slot is released by the owner's completeTask
        IdentityStreamAgent shared = new IdentityStreamAgent("shared");
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        when(agentManager.acquire("c-mixed")).thenReturn(shared);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("unused"));
        handler.setAgentManager(agentManager);

        Optional<Object> ownerToken = handler.prepareTask(request("c-mixed", "owner"));
        assertThat(ownerToken).isPresent();

        // direct caller on another thread (production shape: compat executor thread ≠ A2A orchestrator thread)
        ThreadPoolExecutor directCaller = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            List<QueryChunk> directChunks = new ArrayList<>();
            directCaller.submit(() -> {
                try {
                    handler.streamQuery(request("c-mixed", "direct"),
                            collectingObserver(directChunks));
                } catch (IllegalStateException | IllegalArgumentException ex) {
                    // sharing itself is pre-existing behavior; this test only asserts no release
                }
            }).get(5L, TimeUnit.SECONDS);
            // positive assertion: the direct caller really executed on the shared agent (produced a
            // chunk stream), not a silent exception completion
            assertThat(directChunks).as("direct caller must really execute on the shared cached agent")
                    .isNotEmpty();
        } catch (ExecutionException taskFailure) {
            throw new AssertionError("direct caller task failed", taskFailure);
        } catch (TimeoutException waitingFailure) {
            throw new AssertionError("direct caller did not finish", waitingFailure);
        } catch (InterruptedException waitingFailure) {
            throw new AssertionError("interrupted while waiting direct caller", waitingFailure);
        } finally {
            directCaller.shutdown();
        }
        // the slot survives the direct caller's tail (managed entry present, so the direct call keeps it)
        verify(agentManager, never()).release("c-mixed", shared);

        // the owner's completeTask releases exactly once
        handler.completeTask(ownerToken);
        verify(agentManager, times(1)).release("c-mixed", shared);
    }

    @Test
    void prepareTask_secondTaskWhileCached_throwsConversationBusy() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        Object firstAgent = new IdentityInvokeAgent("first");
        when(agentManager.acquire("c-conflict")).thenReturn(firstAgent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));
        handler.setAgentManager(agentManager);

        Optional<Object> firstToken = handler.prepareTask(request("c-conflict", "hello"));

        // A second task for the same conversation while the first is in flight:
        // must fail with the retryable CONVERSATION_BUSY error, not silently
        // share the first task's agent.
        assertThatThrownBy(() -> handler.prepareTask(request("c-conflict", "second")))
                .isInstanceOfSatisfying(AgentExecutionException.class, ex -> {
                    assertThat(ex.getDescriptor().code()).isEqualTo("CONVERSATION_BUSY");
                    assertThat(ex.getDescriptor().isRetryable()).isTrue();
                });
        // The busy rejection must not have disturbed the first task's agent
        verify(agentManager, never()).release(ArgumentMatchers.eq("c-conflict"), any());

        // P0 regression: the rejected task's finally calls completeTask with an
        // empty Optional (it never acquired anything) — the first task's agent and
        // cache entry must survive untouched.
        handler.completeTask(Optional.empty());
        verify(agentManager, never()).release("c-conflict", firstAgent);

        // The first task still owns its agent and can complete normally
        handler.completeTask(firstToken);
        verify(agentManager).release("c-conflict", firstAgent);
    }

    @Test
    void prepareTask_afterCompleteTask_newTaskCanAcquire() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        Object first = new IdentityInvokeAgent("first");
        Object second = new IdentityInvokeAgent("second");
        when(agentManager.acquire("c-reuse")).thenReturn(first, second);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));
        handler.setAgentManager(agentManager);

        Optional<Object> firstToken = handler.prepareTask(request("c-reuse", "hello"));
        handler.completeTask(firstToken);
        verify(agentManager).release("c-reuse", first);

        Optional<Object> secondToken = handler.prepareTask(request("c-reuse", "hello again"));
        QueryResponse response = handler.query(request("c-reuse", "hello again"));
        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "second");
        handler.completeTask(secondToken);
        verify(agentManager).release("c-reuse", second);
    }

    @Test
    void completeTask_nullOrForeignToken_neverReleasesOwnerAgent() {
        AgentInstanceManager agentManager = mock(AgentInstanceManager.class);
        Object agent = new IdentityInvokeAgent("owner");
        when(agentManager.acquire("c-owner")).thenReturn(agent);

        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("singleton"));
        handler.setAgentManager(agentManager);

        Optional<Object> token = handler.prepareTask(request("c-owner", "hello"));

        // empty Optional: nothing acquired for that caller — must be a no-op
        handler.completeTask(Optional.empty());
        // foreign token: belongs to nobody — must be a no-op
        handler.completeTask(Optional.of(new Object()));
        verify(agentManager, never()).release(ArgumentMatchers.eq("c-owner"), any());

        // the real owner's token still releases exactly once
        handler.completeTask(token);
        verify(agentManager).release("c-owner", agent);

        // a second completeTask with the now-stale token must not re-release
        handler.completeTask(token);
        verify(agentManager).release("c-owner", agent);
        // still exactly once
    }

    @Test
    void streamQuery_guardrailCancel_signalsTheRuntimeAfterTheAnswer() {
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("已取消本次任务。"));

        List<QueryChunk> chunks = new ArrayList<>();
        handler.streamQuery(confirmRequest("c-cancel-stream", "cancel"), collectingObserver(chunks));

        assertThat(chunks).extracting(QueryChunk::getType)
                .containsExactly(QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_CANCEL);
    }

    @Test
    void streamQuery_guardrailAllow_isNotSignalledAsCancel() {
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityStreamAgent("done"));

        List<QueryChunk> chunks = new ArrayList<>();
        handler.streamQuery(confirmRequest("c-allow-stream", "allow"), collectingObserver(chunks));

        assertThat(chunks).extracting(QueryChunk::getType).containsExactly(QueryChunk.TYPE_CHUNK);
    }

    @Test
    void query_guardrailCancel_resultCarriesTheCancelKey() {
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(new IdentityInvokeAgent("已取消本次任务。"));

        QueryResponse response = handler.query(confirmRequest("c-cancel-invoke", "cancel"));

        assertThat(response.getResult()).asInstanceOf(InstanceOfAssertFactories.MAP).containsKey("_cancel")
                .containsEntry("content", "已取消本次任务。");
    }

    private static ServeRequest confirmRequest(String conversationId, String action) {
        Map<String, Object> dataPart = new LinkedHashMap<>();
        dataPart.put("kind", "data");
        dataPart.put("data", Map.of("guardrail_confirm", Map.of("action", action, "tool_call_id", "call-1")));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "");
        message.put("parts", new ArrayList<>(List.of(dataPart)));
        ServeRequest request = request(conversationId, "");
        request.setMessages(new ArrayList<>(List.of(message)));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(
                "_interrupt",
                Map.of("toolCallId", "call-1", "context", Map.of("_interrupt_kind", "tool_permission_ask")));
        request.setMetadata(metadata);
        return request;
    }

    private static ServeRequest request(String conversationId, String content) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        request.setMessages(List.of(Map.of("role", "user", "content", content)));
        request.setUserId("anonymous");
        request.setSpaceId("default");
        return request;
    }

    private static QueryStreamObserver collectingObserver(List<QueryChunk> chunks) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    /**
     * Minimal agent fixture whose handlers return fixed payloads without calling a model.
     *
     * @since 2026-10-23
     */
    public static final class OrdinaryJavaAgent {
        /**
         * Returns a fixed answer payload so handler behaviour can be asserted without calling a
         * model.
         *
         * @param inputs task inputs, unused by the fixture
         * @param session agent session, unused by the fixture
         * @return single answer frame
         */
        public Object invoke(Object inputs, AgentSessionApi session) {
            return Map.of("output", "ordinary", "result_type", "answer");
        }

        /**
         * Returns one output frame so the streaming path can be asserted without calling a model.
         *
         * @param inputs task inputs, unused by the fixture
         * @param session agent session, unused by the fixture
         * @param modes requested stream modes, unused by the fixture
         * @return iterator over a single output frame
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> modes) {
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ordinary"))).iterator();
        }
    }

    /**
     * Base fixture providing an independent agent card and no-op configuration.
     */
    public abstract static class TestAgent extends BaseAgent {
        /**
         * Builds a fixture agent with a unique card identity.
         */
        protected TestAgent() {
            super(AgentCard.builder().id("fixture-" + UUID.randomUUID()).build());
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }
    }

    /**
     * Test agent that returns its identity in a streaming response.
     */
    public static class IdentityStreamAgent extends TestAgent {
        private final String identity;

        IdentityStreamAgent(String identity) {
            this.identity = identity;
        }

        /**
         * Returns a stream containing the agent's identity.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @param streamModes the requested stream modes
         * @return an iterator over the stream output
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", identity))).iterator();
        }
    }

    /**
     * Test agent that returns its identity in a synchronous response.
     */
    public static class IdentityInvokeAgent extends TestAgent {
        private final String identity;

        IdentityInvokeAgent(String identity) {
            this.identity = identity;
        }

        /**
         * Returns a map containing the agent's identity.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @return a map containing the agent identity and result type
         */
        public Object invoke(Object inputs, AgentSessionApi session) {
            return Map.of("output", identity, "result_type", "answer");
        }

        /**
         * Returns a stream containing the agent's identity.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @param streamModes the requested stream modes
         * @return an iterator over the stream output
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", identity))).iterator();
        }
    }

    /**
     * Test agent that always throws on streaming invocation.
     */
    public static class ThrowingStreamAgent extends TestAgent {
        /**
         * Always throws an {@link IllegalStateException}.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @param streamModes the requested stream modes
         * @return never returns normally
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            throw new IllegalStateException("stream failed");
        }
    }

    /**
     * Test agent that always throws on synchronous invocation.
     */
    public static class ThrowingInvokeAgent extends TestAgent {
        /**
         * Always throws an {@link IllegalStateException}.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @return never returns normally
         */
        public Object invoke(Object inputs, AgentSessionApi session) {
            throw new IllegalStateException("invoke failed");
        }

        /**
         * Always throws an {@link IllegalStateException}.
         *
         * @param inputs the invocation inputs
         * @param session the agent session
         * @param streamModes the requested stream modes
         * @return never returns normally
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            throw new IllegalStateException("stream failed");
        }
    }
}
