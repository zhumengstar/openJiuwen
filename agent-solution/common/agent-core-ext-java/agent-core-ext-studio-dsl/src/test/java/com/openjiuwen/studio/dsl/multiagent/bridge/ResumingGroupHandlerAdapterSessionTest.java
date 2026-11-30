/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ResumingGroupHandlerAdapter 会话透传测试（FEAT-031 §5）：session 感知的组工厂按请求收到当前
 * session（不跨请求复用组实例），invoke 驱动组启动。
 *
 * @since 0.1.1
 */
class ResumingGroupHandlerAdapterSessionTest {
    private static final class NoopStore implements GroupStateStore {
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

        private boolean contains(String conversationId) {
            return states.containsKey(conversationId);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumedConversationInjectsLatestIntent() {
        AgentSessionApi session = new com.openjiuwen.core.session.AgentSession("conv-resume", null, null);
        HierarchicalAgentGroup group = mock(HierarchicalAgentGroup.class);
        when(group.astream(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(Collections.emptyIterator());
        when(group.getState()).thenReturn(new AgentGroupState());
        NoopStore store = new NoopStore();
        store.save("conv-resume", new AgentGroupState());

        ResumingGroupHandlerAdapter adapter = new ResumingGroupHandlerAdapter(s -> group, store);
        adapter.invoke(Map.of("query", "hi"), session);

        ArgumentCaptor<Map<String, Object>> kwargs = ArgumentCaptor.forClass(Map.class);
        verify(group).astream(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                kwargs.capture());
        Map<String, Object> runtimeContext =
                (Map<String, Object>) kwargs.getValue().get("runtime_context");
        Map<String, Object> agentWorkflowContext =
                (Map<String, Object>) runtimeContext.get("agent_workflow_context");
        Map<String, Object> requestParams =
                (Map<String, Object>) agentWorkflowContext.get("workflow_req_params");
        assertThat(requestParams)
                .as("Python platform inputs.intent=LATEST on a restored conversation")
                .containsEntry("intent", "LATEST");
    }

    @Test
    void functionFactoryReceivesPerRequestSession() {
        AgentSessionApi session = new com.openjiuwen.core.session.AgentSession("conv-s1", null, null);
        List<AgentSessionApi> received = new ArrayList<>();
        HierarchicalAgentGroup group = mock(HierarchicalAgentGroup.class);
        when(group.astream(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(Collections.emptyIterator());
        when(group.getState()).thenReturn(new AgentGroupState());

        ResumingGroupHandlerAdapter adapter = new ResumingGroupHandlerAdapter(
                s -> {
                    received.add(s);
                    return group;
                },
                new NoopStore());

        adapter.invoke(Map.of("query", "hi"), session);

        // Function 变体把本次请求的 session 原样传给组工厂
        assertThat(received).containsExactly(session);
        verify(group).start(null);
    }

    @Test
    void buildRuntimeContextCarriesConversationHistory() {
        Map<String, Object> rc = ResumingGroupHandlerAdapter.buildRuntimeContext(
                Map.of("query", "hi", "conversation_history",
                        List.of(Map.of("role", "user", "content", "上轮"))),
                new com.openjiuwen.core.session.AgentSession("conv-h", null, null));
        Map<?, ?> awc = (Map<?, ?>) rc.get("agent_workflow_context");
        assertThat(awc.get("workflow_chat_history"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST).hasSize(1);
        assertThat(rc.get("conversation_id")).isEqualTo("conv-h");
    }

    @Test
    void nullSessionDoesNotThrowNpe() {
        HierarchicalAgentGroup group = mock(HierarchicalAgentGroup.class);
        when(group.astream(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(Collections.emptyIterator());
        when(group.getState()).thenReturn(new AgentGroupState());
        NoopStore store = new NoopStore();
        ResumingGroupHandlerAdapter adapter = new ResumingGroupHandlerAdapter(session -> group, store);

        // M-1:现状 groupsByConversation.get(null) → ConcurrentHashMap 拒绝 null 键 → NPE;
        // 修复后 null session 归一 "" 哨兵(oracle ir_converter.py:1549 空 id 直接当状态键)
        // 显式声明类型以在 stream 重载(AgentSessionApi / AgentGroupSession)间选定前者
        AgentSessionApi nullSession = null;
        Iterator<Object> frames = assertDoesNotThrow(
                () -> adapter.stream(Map.of("query", "hi"), nullSession));

        List<Object> drained = new ArrayList<>();
        frames.forEachRemaining(drained::add);
        assertThat(drained).isEmpty();
        assertThat(store.contains("")).isTrue();
    }

    @Test
    void conversationIdOfNormalizesNullSessionAndNullSessionId() {
        assertThat(ResumingGroupHandlerAdapter.conversationIdOf(null)).isEmpty();
        assertThat(ResumingGroupHandlerAdapter.conversationIdOf(mock(AgentSessionApi.class))).isEmpty();
        assertThat(ResumingGroupHandlerAdapter.conversationIdOf(
                        new com.openjiuwen.core.session.AgentSession("conv-x", null, null)))
                .isEqualTo("conv-x");
    }
}
