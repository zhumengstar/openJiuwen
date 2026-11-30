/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ChatCommand;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.registry.McpRegistry;
import com.wealthpilot.agent.registry.ModelRegistry;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.Message;
import com.wealthpilot.domain.repository.MessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DeepAgentRuntime 单测（mock AgentStreamFactory，不触碰真实 SDK/网关）：
 * 缓存命中复用 / dropAgent / dropAllAgents / removalListener close 调用 / 并发 get 只建一次，
 * 外加 inputs 形态（query/conversation_id/user_id）、enableTaskLoop 架构前提（spike 第 1 节）、
 * history-injection=always 的 L1 兜底与建 agent 失败传播。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DeepAgentRuntimeTest {
    @Mock
    private ModelRegistry modelRegistry;
    @Mock
    private McpRegistry mcpRegistry;
    @Mock
    private SystemPromptBuilder systemPromptBuilder;
    @Mock
    private MessageRepository messageRepository;
    @Mock
    private AgentStreamFactory agentStreamFactory;

    private WealthpilotProperties properties;
    private DeepAgentRuntime runtime;

    private static final ChatCommand CMD = new ChatCommand("s1", 7, "客户A", "你好");

    @BeforeEach
    void setUp() {
        properties = new WealthpilotProperties();
        runtime = newRuntime();
    }

    private DeepAgentRuntime newRuntime() {
        return new DeepAgentRuntime(modelRegistry, mcpRegistry, systemPromptBuilder,
                new AgentEventMapper(), agentStreamFactory, properties, messageRepository,
                Schedulers.immediate());
    }

    /**
     * 假 DeepAgent：stream 返回单个 llm_output chunk 的迭代器。
     *
     * @return result
     */
    private DeepAgent fakeAgent() {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(null);
        when(agent.stream(anyMap(), any(), anyList())).thenAnswer(inv ->
                List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "好"))).iterator());
        return agent;
    }

    private void stubBuild(DeepAgent agent) {
        when(modelRegistry.main()).thenReturn(mock(Model.class));
        when(mcpRegistry.configs()).thenReturn(List.of());
        when(systemPromptBuilder.build(anyInt(), anyString(), anyString())).thenReturn("PROMPT");
        when(agentStreamFactory.create(any(DeepAgentConfig.class))).thenReturn(agent);
    }

    private List<AgentEvent> chat(String sessionId) {
        return runtime.chat(new ChatCommand(sessionId, 7, "客户A", "你好"))
                .collectList().block();
    }

    // ---------- chat 基本流 ----------

    @Test
    void chat_mapsChunksToEvents() {
        stubBuild(fakeAgent());

        List<AgentEvent> events = runtime.chat(CMD).collectList().block();

        assertThat(events).hasSize(1);
        assertThat(events.get(0))
                .isInstanceOf(TextEvent.class)
                .extracting("text")
                .isEqualTo("好");
    }

    @Test
    void chat_buildsAgentWithTaskLoopAndInputsShape() {
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        runtime.chat(CMD).collectList().block();

        // inputs：query / conversation_id / user_id（Python runtime.stream_chat 同款）
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> inputsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(agent).stream(inputsCaptor.capture(), any(), anyList());
        Map<String, Object> inputs = inputsCaptor.getValue();
        assertThat(inputs).containsEntry("query", "你好")
                .containsEntry("conversation_id", "s1")
                .containsEntry("user_id", "customer-7");

        // config：spike 架构前提 enableTaskLoop(true) + 计划 1.3 的各字段
        ArgumentCaptor<DeepAgentConfig> cfgCaptor = ArgumentCaptor.forClass(DeepAgentConfig.class);
        verify(agentStreamFactory).create(cfgCaptor.capture());
        DeepAgentConfig cfg = cfgCaptor.getValue();
        assertThat(cfg.isTaskLoopEnabled()).as("spike 前提：不开 task-loop stream 是空信封").isTrue();
        assertThat(cfg.getSystemPrompt()).isEqualTo("PROMPT");
        assertThat(cfg.getMaxIterations()).isEqualTo(12);
        assertThat(cfg.getSkillDirectories())
                .containsExactly(properties.getAgent().getSkillsDir());
        assertThat(cfg.getRails()).hasSize(1)
                .allSatisfy(r -> assertThat(r).isInstanceOf(CustomerConsistencyRail.class));

        // 建 agent 前注册 MCP（发现5：已移出缓存/buildLock 临界区，pump 里带熔断的非 force 调用）
        verify(mcpRegistry).ensureRegistered(false);
    }

    // ---------- 缓存 ----------

    @Test
    void cacheHit_reusesAgentAcrossRounds() {
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        chat("s1");
        chat("s1");

        verify(agentStreamFactory, times(1)).create(any(DeepAgentConfig.class));
        verify(mcpRegistry, times(2)).ensureRegistered(false); // 每次 pump 一轮（幂等，已注册即跳过）

        // 每轮 new DeepAgentSession → 两次 stream（Python 语义：Session 流关闭后不可复用）
        verify(agent, times(2)).stream(anyMap(), any(), anyList());
    }

    @Test
    void differentSessions_buildSeparateAgents() {
        stubBuild(fakeAgent());

        chat("s1");
        chat("s2");

        verify(agentStreamFactory, times(2)).create(any(DeepAgentConfig.class));
    }

    @Test
    void dropAgent_closesAndRebuildsOnNextChat() {
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        chat("s1");
        runtime.dropAgent("s1");

        // removalListener 移交 closeExecutor 异步执行（发现4/8：调用线程零阻塞）→ 静默 destroy/close
        verify(agent, timeout(3000)).destroy();
        verify(agent, timeout(3000)).close();

        chat("s1");
        verify(agentStreamFactory, times(2)).create(any(DeepAgentConfig.class));
    }

    @Test
    void dropAgent_unknownSession_noop() {
        stubBuild(fakeAgent());
        runtime.dropAgent("nope");
        runtime.dropAgent(null);
        verify(agentStreamFactory, never()).create(any(DeepAgentConfig.class));
    }

    @Test
    void dropAllAgents_closesEveryCachedAgent() {
        DeepAgent agentA = fakeAgent();
        DeepAgent agentB = fakeAgent();
        when(modelRegistry.main()).thenReturn(mock(Model.class));
        when(mcpRegistry.configs()).thenReturn(List.of());
        when(systemPromptBuilder.build(anyInt(), anyString(), anyString())).thenReturn("PROMPT");
        when(agentStreamFactory.create(any(DeepAgentConfig.class))).thenReturn(agentA, agentB);

        chat("s1");
        chat("s2");
        runtime.dropAllAgents();

        verify(agentA, timeout(3000)).destroy();
        verify(agentA, timeout(3000)).close();
        verify(agentB, timeout(3000)).destroy();
        verify(agentB, timeout(3000)).close();

        chat("s1");
        verify(agentStreamFactory, times(3)).create(any(DeepAgentConfig.class));
    }

    @Test
    void removalListener_swallowsCloseFailures() {
        DeepAgent agent = fakeAgent();
        doThrow(new RuntimeException("boom")).when(agent).destroy();
        doThrow(new RuntimeException("boom")).when(agent).close();
        stubBuild(agent);

        chat("s1");
        runtime.dropAgent("s1");

        // 静默：closeExecutor 线程上吞掉异常，close 仍被尝试（timeout 等异步执行）
        verify(agent, timeout(3000)).destroy();
        verify(agent, timeout(3000)).close();

        chat("s1");
        verify(agentStreamFactory, times(2)).create(any(DeepAgentConfig.class));
    }

    @Test
    void concurrentChat_sameSession_buildsOnce() throws Exception {
        DeepAgent agent = fakeAgent();
        when(modelRegistry.main()).thenReturn(mock(Model.class));
        when(mcpRegistry.configs()).thenReturn(List.of());
        when(systemPromptBuilder.build(anyInt(), anyString(), anyString())).thenReturn("PROMPT");
        when(agentStreamFactory.create(any(DeepAgentConfig.class))).thenAnswer(inv -> {
            Thread.sleep(100); // 放大并发窗口
            return agent;
        });

        int threads = 8;

        // G.CON.12：禁 Executors.newFixedThreadPool——显式 ThreadPoolExecutor 等价构造
        ExecutorService pool = new ThreadPoolExecutor(threads, threads, 0L,
                TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> failures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        List<AgentEvent> events = runtime.chat(CMD).collectList().block();
                        assertThat(events).hasSize(1);
                    } catch (Throwable t) {
                        synchronized (failures) {
                            failures.add(t);
                        }
                    }
                });
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures).isEmpty();

        // Caffeine get(key,fn) 原子单飞：同 sessionId 只建一次
        verify(agentStreamFactory, times(1)).create(any(DeepAgentConfig.class));
    }

    // ---------- history-injection ----------

    @Test
    void historyInjectionAlways_prependsHistoryBlock() {
        properties.getAgent().setHistoryInjection("always");
        runtime = newRuntime();
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        Message m1 = message("user", "旧问题");
        Message m2 = message("assistant", "x".repeat(600));
        Message m3 = message("user", "你好"); // 本轮刚落库的 user 消息 → 排除
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("s1"))
                .thenReturn(List.of(m1, m2, m3));

        runtime.chat(CMD).collectList().block();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(agent).stream(captor.capture(), any(), anyList());
        assertThat(captor.getValue().get("query")).isInstanceOf(String.class);
        String query = String.valueOf(captor.getValue().get("query"));

        assertThat(query).startsWith("[本会话最近对话]\n");
        assertThat(query).contains("user: 旧问题");

        // 每条截 500 字
        assertThat(query).contains("assistant: " + "x".repeat(500));
        assertThat(query).doesNotContain("x".repeat(501));

        // 排除本轮 user 消息，尾部拼接当前消息
        assertThat(query).endsWith("[当前消息]\n你好");
        assertThat(query.split("user: ", -1)).hasSize(2); // 仅历史里的 1 条 user
    }

    @Test
    void historyInjectionAlways_takesLast10Messages() {
        properties.getAgent().setHistoryInjection("always");
        runtime = newRuntime();
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            history.add(message(i % 2 == 0 ? "user" : "assistant", "历史" + i));
        }
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("s1")).thenReturn(history);

        runtime.chat(CMD).collectList().block();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(agent).stream(captor.capture(), any(), anyList());
        assertThat(captor.getValue().get("query")).isInstanceOf(String.class);
        String query = String.valueOf(captor.getValue().get("query"));

        assertThat(query).doesNotContain("历史0").doesNotContain("历史3");
        assertThat(query).contains("历史4").contains("历史13");
    }

    @Test
    void historyInjectionAuto_neverTouchesDb() {
        // auto = spike 结论 never：仅传 conversation_id，不做 DB 历史前置
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        runtime.chat(CMD).collectList().block();

        verify(messageRepository, never()).findBySessionIdOrderByCreatedAtAsc(anyString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(agent).stream(captor.capture(), any(), anyList());
        assertThat(captor.getValue()).containsEntry("query", "你好");
    }

    // ---------- 生命周期与错误 ----------

    @Test
    void warmUp_delegatesToMcpRegistry() {
        runtime.warmUp();
        verify(mcpRegistry).ensureRegistered();
    }

    @Test
    void reloadModel_reloadsAndDropsAgents() {
        DeepAgent agent = fakeAgent();
        stubBuild(agent);
        chat("s1");

        runtime.reloadModel();

        verify(modelRegistry).reload();
        verify(agent, timeout(3000)).destroy();
        verify(agent, timeout(3000)).close();
    }

    @Test
    void reloadMcps_reloadsRegistersAndDropsAgents() {
        DeepAgent agent = fakeAgent();
        stubBuild(agent);
        chat("s1");

        runtime.reloadMcps();

        verify(mcpRegistry).reload();
        verify(mcpRegistry).ensureRegistered(false); // pump 建 agent 一轮（非 force）
        verify(mcpRegistry).ensureRegistered();      // reloadMcps 自身（force，绕过熔断冷却）
        verify(agent, timeout(3000)).destroy();
    }

    @Test
    void chat_nullCommand_errors() {
        assertThatThrownBy(() -> runtime.chat(null).collectList().block())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registrationFailure_propagatesAsFluxError_withoutBuildingAgent() {
        // 发现5：注册（带熔断的首次尝试）失败仍响亮传播；且不触达缓存/构建临界区
        doThrow(new IllegalStateException("MCP server 注册失败: mcp-1-r0123abcd -> timeout"))
                .when(mcpRegistry).ensureRegistered(false);

        assertThatThrownBy(() -> runtime.chat(CMD).collectList().block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MCP server 注册失败");
        verify(agentStreamFactory, never()).create(any(DeepAgentConfig.class));
    }

    @Test
    void buildFailure_propagatesAsFluxError() {        when(modelRegistry.main()).thenReturn(mock(Model.class));
        when(mcpRegistry.configs()).thenReturn(List.of());
        when(systemPromptBuilder.build(anyInt(), anyString(), anyString())).thenReturn("PROMPT");
        when(agentStreamFactory.create(any(DeepAgentConfig.class)))
                .thenThrow(new IllegalStateException("网关不可达"));

        Flux<AgentEvent> flux = runtime.chat(CMD);
        assertThatThrownBy(() -> flux.collectList().block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("网关不可达");

        // 失败不缓存：下一次 chat 重新尝试建 agent
        verify(agentStreamFactory, times(1)).create(any(DeepAgentConfig.class));
    }

    @Test
    void streamFailure_propagatesAsFluxError() {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(null);
        when(agent.stream(anyMap(), any(), anyList()))
                .thenThrow(new RuntimeException("SDK 内部错误"));
        stubBuild(agent);

        assertThatThrownBy(() -> runtime.chat(CMD).collectList().block())
                .isInstanceOf(RuntimeException.class)
                .hasMessage("SDK 内部错误");
    }

    @Test
    void cancel_triggersRequestAbort() throws Exception {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(null);

        // 慢流：两个 chunk 之间阻塞，给取消留窗口
        when(agent.stream(anyMap(), any(), anyList())).thenAnswer(inv -> new Iterator<Object>() {
            private int i = 0;

            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                return i < 50;
            }

            /**
             * next.
             *
             * @return result
             */
            @Override
            public Object next() {
                i++;
                LockSupport.parkNanos(20_000_000L); // 20ms（G.CON.10：Thread.sleep 的中断恢复惯用法被禁，桩无取消语义）
                return new OutputSchema("llm_output", 0, Map.of("content", "片"));
            }
        });
        stubBuild(agent);

        // 取消窗口测试需要异步泵送：本用例单独用 boundedElastic（setUp 的 immediate 会同步跑完）
        DeepAgentRuntime asyncRuntime = newAsyncRuntime();
        reactor.core.Disposable disposable = asyncRuntime.chat(CMD).subscribe();
        Thread.sleep(150); // 消费若干 chunk
        disposable.dispose();

        // onCancel 触发 abort（发现6：onDispose 已移除，正常完成不再误 abort）
        verify(agent, timeout(2000).atLeastOnce()).requestAbort();
    }

    // ---------- 回归：发现4/6/8/10 ----------

    private DeepAgentRuntime newAsyncRuntime() {
        DeepAgentRuntime async = new DeepAgentRuntime(modelRegistry, mcpRegistry,
                systemPromptBuilder, new AgentEventMapper(), agentStreamFactory, properties,
                messageRepository, Schedulers.boundedElastic());
        async.deferredCloseDelayMillis = 200L; // 测试缩短延迟关闭重试间隔
        return async;
    }

    @Test
    void normalCompletion_doesNotRequestAbort() {
        // 回归（发现6）：Reactor BaseSink.complete() → disposeResource(false) 无条件触发
        // onDispose——旧实现对缓存共享 agent 在每轮正常完成时都 requestAbort()，
        // 同会话并发第二轮会被误杀。修复后正常完成不得触碰 abort 标志。
        DeepAgent agent = fakeAgent();
        stubBuild(agent);

        chat("s1"); // 正常完成

        verify(agent, never()).requestAbort();
    }

    @Test
    void eviction_closeRunsOffCallerThread() {
        // 回归（发现4/8）：destroy() 含 awaitTermination(5s)+join（最长 ~10s/agent），
        // removalListener 不得在触发线程（Tomcat/管理/缓存维护）上内联执行
        DeepAgent agent = fakeAgent();
        doAnswer(inv -> {
            Thread.sleep(1500); // 模拟 SDK destroy 的阻塞
            return null;
        }).when(agent).destroy();
        stubBuild(agent);
        chat("s1");

        long start = System.nanoTime();
        runtime.dropAgent("s1"); // DELETE /api/sessions/{id} 的调用线程
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMillis).as("dropAgent 必须立即返回，不得内联 destroy").isLessThan(500);

        // close 仍会异步完成（资源不泄漏）
        verify(agent, timeout(5000)).destroy();
        verify(agent, timeout(5000)).close();
    }

    @Test
    void inFlightStream_closeDeferredUntilStreamEnds() throws Exception {
        // 回归（发现4/8）：Python drop_agent 只解除引用、在途生成器持旧 agent 正常跑完；
        // destroy() 会 interrupt 在跑任务线程 → 在飞流期间不得 destroy/close
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(null);
        when(agent.stream(anyMap(), any(), anyList())).thenAnswer(inv -> new Iterator<Object>() {
            private int i = 0;

            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                return i < 5;
            }

            /**
             * next.
             *
             * @return result
             */
            @Override
            public Object next() {
                i++;
                LockSupport.parkNanos(150_000_000L); // 拉长在飞窗口（~750ms；G.CON.10：Thread.sleep 中断恢复惯用法被禁）
                return new OutputSchema("llm_output", 0, Map.of("content", "片"));
            }
        });
        stubBuild(agent);
        DeepAgentRuntime asyncRuntime = newAsyncRuntime();

        CountDownLatch completed = new CountDownLatch(1);
        asyncRuntime.chat(CMD).subscribe(e -> { }, e -> completed.countDown(), completed::countDown);
        Thread.sleep(250); // 流进行中

        asyncRuntime.dropAgent("s1"); // 流式中删除会话

        // 在飞期间不得 destroy（延迟重试间隔 200ms，观察 400ms 覆盖至少一次重试）
        verify(agent, after(400).never()).destroy();
        assertThat(completed.await(5, TimeUnit.SECONDS)).as("在途流应正常跑完").isTrue();

        // 流结束后延迟关闭落地
        verify(agent, timeout(5000)).destroy();
        verify(agent, timeout(5000)).close();
    }

    @Test
    void cancel_pumpExitsWhenHasNextUnblocksAfterAbort() throws Exception {
        // 回归（发现10）·G.CON.10 改造：不再 interrupt 泵线程——取消语义 = stop 标志 +
        // requestAbort；阻塞在 hasNext() 队列 take() 的泵线程在流解除阻塞后（真实场景：
        // SDK 流完成/模型超时）于轮边界退出并释放池线程；在飞计数归零 → 延迟关闭得以落地。
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(null);
        CountDownLatch abortRequested = new CountDownLatch(1);
        doAnswer(inv -> {
            abortRequested.countDown();
            return null;
        }).when(agent).requestAbort();
        when(agent.stream(anyMap(), any(), anyList())).thenAnswer(inv -> new Iterator<Object>() {
            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                // 模拟静默期阻塞：非中断轮询等待 abort 置位（对应真实场景的流完成/超时解除），
                // 5s 保险防挂死
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (abortRequested.getCount() > 0 && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(2_000_000L);
                }
                return false;
            }

            /**
             * next.
             *
             * @return result
             */
            @Override
            public Object next() {
                throw new NoSuchElementException();
            }
        });
        stubBuild(agent);
        DeepAgentRuntime asyncRuntime = newAsyncRuntime();

        reactor.core.Disposable disposable = asyncRuntime.chat(CMD).subscribe();
        Thread.sleep(200); // 泵线程已进入 hasNext() 阻塞
        disposable.dispose(); // onCancel → abort：stop 标志 + requestAbort

        verify(agent, timeout(2000)).requestAbort();
        asyncRuntime.dropAgent("s1"); // 缓存移除 → 延迟关闭等在飞计数归零（重试间隔 200ms）

        // 泵线程已解除阻塞并退出 → 在飞归零 → destroy/close 落地（证明池线程被释放）
        verify(agent, timeout(5000)).destroy();
        verify(agent, timeout(5000)).close();
    }

    private static Message message(String role, String content) {
        Message m = new Message();
        m.setSessionId("s1");
        m.setRole(role);
        m.setContent(content);
        return m;
    }
}
