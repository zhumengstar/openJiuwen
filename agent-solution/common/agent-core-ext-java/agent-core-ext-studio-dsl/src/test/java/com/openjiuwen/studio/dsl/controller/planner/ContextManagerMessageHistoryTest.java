/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * C-2/C-4/D-14/D-21 parity:ContextManager 历史读取语义。
 */
class ContextManagerMessageHistoryTest {
    @Test
    void messagesCarryControllerAgentIdForPerAgentHistoryFiltering() {
        // Python context_manager.add_*_message: agent_id = agent_config.metadata.id —— 多 Agent
        // 控制层按 agent_id 过滤/替换历史，缺失标签的段会在下一轮被清掉（跨轮历史丢失根因）。
        ControllerConfig config = new ControllerConfig();
        AgentMetadata metadata = new AgentMetadata();
        metadata.setId("agent-1");
        config.setMetadata(metadata);
        ContextManager cm = new ContextManager(config);
        cm.addUserMessage("u", null, true);
        cm.addAssistantMessage("a", null, null);
        cm.addFunctionMessage("tool", null, "t", "call-1");

        assertThat(cm.getMessages()).allSatisfy(message ->
                assertThat(message).containsEntry("agent_id", "agent-1"));
        assertThat(new ContextManager(null).getMessages()).isEmpty();
    }
    private static ContextManager withHistory() {
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("查一下订单", null, true);
        cm.addIntentToLatestUserMessage("查询订单");
        cm.addAssistantMessage("好的", "查询订单", null);
        cm.addUserMessage("再来一次", null, true);
        return cm;
    }

    @Test
    void getMessageByIntentMatchesListAndStringIntent() {
        ContextManager cm = withHistory();
        List<Map<String, Object>> matched = cm.getMessageByIntent("查询订单");
        // user 消息 intent 为 List<String>(addIntentToLatestUserMessage 写入)必须命中,assistant String 相等命中
        assertThat(matched).hasSize(2);
        assertThat(matched.get(0).get("role")).isEqualTo("user");
        assertThat(matched.get(1).get("role")).isEqualTo("assistant");
        assertThat(cm.getMessageByIntent("订单")).isEmpty(); // 非成员不命中
    }

    @Test
    void latestKChatHistoryCountsTurnsNotMessagesAndDropsDisabledHistory() {
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("u1", null, true);
        cm.addAssistantMessage("a1", null, null);
        cm.addFunctionMessage("tool", null, "t1", "call-1");
        cm.addUserMessage("u2", null, true);
        cm.addAssistantMessage("a2", null, null);
        cm.addUserMessage("hidden", null, false); // enable_history=false
        cm.addAssistantMessage("a3", null, null);

        List<Map<String, Object>> oneTurn = cm.getLatestKChatHistory(1);
        // 最近 1 轮 = hidden(被过滤)+ a3 → 只剩 a3;旧实现取 1 条原始消息
        assertThat(oneTurn).hasSize(1);
        assertThat(oneTurn.get(0).get("content")).isEqualTo("a3");

        List<Map<String, Object>> twoTurns = cm.getLatestKChatHistory(2);
        // 2 轮覆盖 u2..a3,hidden 过滤 → u2,a2,a3 共 3 条
        assertThat(twoTurns).extracting(m -> m.get("content")).containsExactly("u2", "a2", "a3");

        List<Map<String, Object>> all = cm.getLatestKChatHistory(20);
        // 全量轮次:hidden 被过滤,tool 消息带 tool_call_id 键
        assertThat(all).extracting(m -> m.get("content")).containsExactly("u1", "a1", "t1", "u2", "a2", "a3");
        assertThat(all.get(2)).containsEntry("tool_call_id", "call-1");
        assertThat(all.get(2)).containsEntry("name", "tool");
    }

    @Test
    void latestKChatHistoryOmitsBlankAgentId() {
        // oracle history.py:66 `if msg.agent_id:` —— metadata 无 id 时 agent_id="" 必须从
        // 意图工作流历史字典中省略（Python 语料历史为 [{'role': 'user', 'content': ...}]）。
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("从储蓄卡转转账200元", null, true);

        List<Map<String, Object>> history = cm.getLatestKChatHistory(1);

        assertThat(history).hasSize(1);
        assertThat(history.get(0)).doesNotContainKey("agent_id");
    }

    @Test
    void latestKChatHistoryKeepsNonBlankAgentId() {
        ControllerConfig config = new ControllerConfig();
        AgentMetadata metadata = new AgentMetadata();
        metadata.setId("agent-1");
        config.setMetadata(metadata);
        ContextManager cm = new ContextManager(config);
        cm.addUserMessage("查一下订单", null, true);

        List<Map<String, Object>> history = cm.getLatestKChatHistory(1);

        assertThat(history).hasSize(1);
        assertThat(history.get(0)).containsEntry("agent_id", "agent-1");
    }

    @Test
    void latestKChatHistoryWritesEmptyToolCallIdForToolMessageWithoutId() {
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("u1", null, true);
        cm.addFunctionMessage("tool", null, "t1", null);

        List<Map<String, Object>> history = cm.getLatestKChatHistory(1);
        // oracle convert_messages_to_chat_history_dict:role == FUNCTION_ROLE("tool") 且 tool_call_id
        // 缺失时补空串(history.py:73-78)
        assertThat(history).hasSize(2);
        assertThat(history.get(1)).containsEntry("role", "tool");
        assertThat(history.get(1)).containsEntry("tool_call_id", "");
    }

    @Test
    void hasIntentInHistoryChecksListMembership() {
        ContextManager cm = withHistory(); // user intent=[查询订单]
        assertThat(cm.hasIntentInHistory("查询订单")).isTrue();
        assertThat(cm.hasIntentInHistory("别的")).isFalse();
        assertThat(cm.hasIntentInHistory(null)).isFalse();
    }

    @Test
    void latestUserMessageKeepsCurrentTurnQueryEvenWhenHistoryDisabled() {
        ContextManager cm = new ContextManager(null);
        cm.addUserMessage("normal", null, true);
        cm.addUserMessage("machine", null, false);
        // D-14 复核修正:oracle get_latest_user_message 已移除 ENABLE_INTENT_WORKFLOW 门(上游 52b7efcea)
        // —— enable_history 只控制消息是否进入后续历史上下文,不影响本轮 query 获取;在此跳过
        // enable_history=false 的 query 会导致意图识别取不到 query(103104)或误用上一轮 query
        assertThat(cm.getLatestUserMessage()).map(m -> m.get("content")).contains("machine");
        assertThat(cm.getLatestUserContent()).isEqualTo("machine");
    }
}
