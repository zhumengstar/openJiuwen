/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.conversation.ConversationHistoryStore;
import com.openjiuwen.studio.dsl.conversation.InMemoryConversationHistoryStore;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 适配器会话历史注入/写回（Python {@code agentBuilder:conversation} 等价物）：请求前按
 * conversationId 注入 {@code conversation_history}，本轮结束把控制器聚合历史（7000 帧）
 * 保存到宿主存储。
 *
 * @since 0.1.3
 */
class ResumingGroupHandlerAdapterHistoryTest {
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
    }

    private static AgentSessionApi session(String conversationId) {
        return new com.openjiuwen.core.session.AgentSession(conversationId, null, null);
    }

    private static HierarchicalAgentGroup groupReturning(List<Object> frames) {
        HierarchicalAgentGroup group = mock(HierarchicalAgentGroup.class);
        when(group.astream(any(), any(), any())).thenReturn(new ArrayList<>(frames).iterator());
        when(group.getState()).thenReturn(new AgentGroupState());
        when(group.isTaskEnd()).thenReturn(true);
        return group;
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> out = new ArrayList<>();
        while (frames.hasNext()) {
            out.add(frames.next());
        }
        return out;
    }

    private static Map<String, Object> entry(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    @Test
    void streamInjectsStoredHistoryIntoGroupInputs() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        historyStore.save("conv-h1", List.of(entry("user", "上一轮提问")));
        HierarchicalAgentGroup group = groupReturning(List.of());

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "本轮提问"), session("conv-h1")));

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(group).astream(captor.capture(), any(), any());
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) captor.getValue();
        assertThat(inputs.get("query")).isEqualTo("本轮提问");
        assertThat(inputs.get("conversation_history")).isEqualTo(List.of(entry("user", "上一轮提问")));
    }

    @Test
    void streamPersistsAggregatedHistoryFromIntermediateFrame() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", List.of(entry("user", "本轮提问"), entry("assistant", "本轮回答")));
        HierarchicalAgentGroup group = groupReturning(List.of(
                new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                        "intermediate message", payload, "exec")));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "本轮提问"), session("conv-h2")));

        assertThat(historyStore.load("conv-h2")).containsExactly(
                entry("user", "本轮提问"), entry("assistant", "本轮回答"));
    }

    @Test
    void streamFallsBackToUserAndAnswerWhenGraphEmitsNoIntermediateFrame() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        Map<String, Object> messageEnd = new LinkedHashMap<>();
        messageEnd.put("type", "message_end");
        messageEnd.put("data", Map.of("answer", "兜底回答"));
        HierarchicalAgentGroup group = groupReturning(List.of(
                new StreamData(0, null, messageEnd, "exec")));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "兜底提问"), session("conv-h3")));

        assertThat(historyStore.load("conv-h3")).containsExactly(
                entry("user", "兜底提问"), entry("assistant", "兜底回答"));
    }

    @Test
    void requestCarriedHistoryWinsOverStore() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        historyStore.save("conv-h4", List.of(entry("user", "存储历史")));
        HierarchicalAgentGroup group = groupReturning(List.of());
        List<Map<String, Object>> requestHistory = List.of(entry("user", "请求历史"));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(
                Map.of("query", "本轮提问", "conversation_history", requestHistory),
                session("conv-h4")));

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(group).astream(captor.capture(), any(), any());
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) captor.getValue();
        assertThat(inputs.get("conversation_history")).isEqualTo(requestHistory);
    }

    @Test
    void malformedIntermediatePayloadDoesNotBreakRecording() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", "not-a-list");
        HierarchicalAgentGroup group = groupReturning(List.of(
                new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                        "intermediate message", payload, "exec")));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "q"), session("conv-h5")));

        // Malformed aggregated payload must not throw; the fallback still records this turn's
        // user query.
        assertThat(historyStore.load("conv-h5")).containsExactly(entry("user", "q"));
    }

    @Test
    void persistedHistoryDropsPerTurnIntentLikePython() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", "本轮提问");
        user.put("intent", List.of("mobile_bank_test"));
        user.put("agent_id", "agent-1");
        user.put("enable_history", false);
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", "本轮回答");
        assistant.put("agent_id", "agent-1");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", List.of(user, assistant));
        HierarchicalAgentGroup group = groupReturning(List.of(
                new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                        "intermediate message", payload, "exec")));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "本轮提问"), session("conv-h8")));

        // Python generate_memory_history_messages persists role/content/agent_id (plus
        // enable_history=false); a stale intent would make the next turn's getMessageByIntent
        // match this old message instead of the current input.
        List<Map<String, Object>> saved = historyStore.load("conv-h8");
        assertThat(saved).hasSize(2);
        assertThat(saved.get(0)).doesNotContainKey("intent");
        assertThat(saved.get(0)).containsEntry("agent_id", "agent-1");
        assertThat(saved.get(0)).containsEntry("enable_history", false);
        assertThat(saved.get(1)).doesNotContainKey("intent");
    }

    @Test
    void streamPersistsQuestionerQuestionAsAssistantMessage() {
        InMemoryConversationHistoryStore historyStore = new InMemoryConversationHistoryStore();
        HierarchicalAgentGroup group = groupReturning(List.of(
                new OutputSchema(Constant.INTERACTION, 0,
                        new InteractionOutput("10aeab5e", "请选择付款卡"))));

        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), historyStore);
        drain(adapter.stream(Map.of("query", "转账"), session("conv-h7")));

        // Python controller 把提问器问题作为 assistant 消息写入会话历史；恢复轮 LLM 需要它
        assertThat(historyStore.load("conv-h7")).containsExactly(
                entry("user", "转账"), entry("assistant", "请选择付款卡"));
    }

    @Test
    void nullStoreKeepsLegacyInputs() {
        HierarchicalAgentGroup group = groupReturning(List.of());
        ConversationHistoryStore missing = null;
        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(s -> group, new NoopStore(), missing);

        drain(adapter.stream(Map.of("query", "legacy"), session("conv-h6")));

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(group).astream(captor.capture(), any(), any());
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) captor.getValue();
        assertThat(inputs).containsExactly(Map.entry("query", "legacy"));
    }
}
