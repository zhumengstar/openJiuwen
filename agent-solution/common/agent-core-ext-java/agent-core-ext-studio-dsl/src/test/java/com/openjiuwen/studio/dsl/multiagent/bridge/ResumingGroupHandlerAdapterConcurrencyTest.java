/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.conversation.ConversationHistoryStore;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 并发回归：宿主单例 adapter 的请求路径必须使用请求局部的组引用，不得读写共享字段
 * {@code group}——否则两个会话交错时，A 的流式消费/状态持久化会误用 B 的组。
 *
 * <p>交错由历史存储的阻塞点构造：A 已完成 {@code ensureStarted}（组已选定）后阻塞在
 * {@code historyStore.load}；此间 B 完整跑完并把它的组写入共享字段；放行 A 后，旧实现
 * 的 {@code groupAstream}/{@code saveStateAfterRun} 会读到 B 的组。</p>
 *
 * @since 0.1.3
 */
class ResumingGroupHandlerAdapterConcurrencyTest {
    /** Simple in-memory state store recording the last save per conversation. */
    private static final class RecordingStore implements GroupStateStore {
        private final Map<String, AgentGroupState> states = new ConcurrentHashMap<>();

        @Override
        public void save(String conversationId, AgentGroupState state) {
            states.put(conversationId, state);
        }

        @Override
        public AgentGroupState take(String conversationId) {
            return states.remove(conversationId);
        }

        @Override
        public void remove(String conversationId) {
            states.remove(conversationId);
        }
    }

    /** History store that parks conversation A between group selection and streaming. */
    private static final class BlockingHistoryStore implements ConversationHistoryStore {
        private final CountDownLatch blockedOnA = new CountDownLatch(1);
        private final CountDownLatch releaseA = new CountDownLatch(1);

        @Override
        public List<Map<String, Object>> load(String conversationId) {
            if ("conv-A".equals(conversationId)) {
                blockedOnA.countDown();
                await(releaseA);
            }
            return List.of();
        }

        @Override
        public void save(String conversationId, List<Map<String, Object>> messages) {
            // no-op
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("barrier timed out");
                }
            } catch (InterruptedException e) {
                // 测试屏障被中断即失败；不恢复中断位（G.CON.10：慎用 Thread.interrupt）。
                throw new IllegalStateException("interrupted while waiting for barrier", e);
            }
        }
    }

    private static ExecutorService newPool() {
        // 用线程池默认工厂，避免手工 new Thread（G.CON.08/G.CON.12）；测试在 finally
        // 中 shutdownNow，默认非守护线程不会阻止 JVM 退出。
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1));
    }

    private static HierarchicalAgentGroup mockGroup(AgentGroupState state) {
        HierarchicalAgentGroup group = mock(HierarchicalAgentGroup.class);
        when(group.astream(any(), any(), any())).thenReturn(Collections.emptyIterator());
        when(group.getState()).thenReturn(state);
        when(group.isTaskEnd()).thenReturn(false);
        return group;
    }

    @Test
    void concurrentConversationsKeepTheirOwnGroupState() throws Exception {
        AgentSessionApi sessionA = new AgentSession("conv-A", null, null);
        AgentSessionApi sessionB = new AgentSession("conv-B", null, null);
        AgentGroupState stateA = new AgentGroupState();
        AgentGroupState stateB = new AgentGroupState();
        HierarchicalAgentGroup groupA = mockGroup(stateA);
        HierarchicalAgentGroup groupB = mockGroup(stateB);
        RecordingStore store = new RecordingStore();
        BlockingHistoryStore history = new BlockingHistoryStore();
        ResumingGroupHandlerAdapter adapter = new ResumingGroupHandlerAdapter(
                session -> "conv-A".equals(session.getSessionId()) ? groupA : groupB,
                store, history);

        ExecutorService pool = newPool();
        try {
            Future<?> runA = pool.submit(() -> adapter.invoke(Map.of("query", "A"), sessionA));
            assertThat(history.blockedOnA.await(10, TimeUnit.SECONDS))
                    .as("A selected its group and is parked before streaming").isTrue();

            // B runs to completion while A sits between group selection and stream.
            adapter.invoke(Map.of("query", "B"), sessionB);

            history.releaseA.countDown();
            runA.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.states)
                .as("each conversation must persist its OWN group state")
                .containsEntry("conv-A", stateA)
                .containsEntry("conv-B", stateB);
        verify(groupA).astream(any(), any(), any());
        verify(groupB).astream(any(), any(), any());
    }
}
