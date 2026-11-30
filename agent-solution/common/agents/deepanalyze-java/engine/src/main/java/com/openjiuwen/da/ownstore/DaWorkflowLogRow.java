/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

/**
 * workflow_logs 事件行（FEAT-069 §5.2 chunk→事件映射的载体）。
 *
 * @param id 行 id（null 则插入时生成）
 * @param workflowId 所属 workflows 行 id
 * @param agentId 成员/Agent 标识（单 Agent 路径为主 Agent）
 * @param role 角色（可空）
 * @param turn 轮次（可空）
 * @param eventType 事件类型（chunk.type 原值）
 * @param toolName 工具名（tool_call/tool_result 类；可空）
 * @param contentJson 载荷 JSON 文本（JSONB 列；上游已消毒）
 * @param durationMs 时长（可空）
 * @param modelId 模型标识（可空）
 * @param tokensIn 入 token（可空）
 * @param tokensOut 出 token（可空)
 */
public record DaWorkflowLogRow(String id, String workflowId, String agentId, String role,
        Integer turn, String eventType, String toolName, String contentJson,
        Integer durationMs, String modelId, Integer tokensIn, Integer tokensOut) {

    /**
     * 便捷构造（常用面：事件类型＋载荷＋轮次）。
     *
     * @param workflowId 所属行 id
     * @param agentId 行作者标识（TS 013 NOT NULL）
     * @param eventType 事件类型
     * @param contentJson 载荷 JSON 文本
     * @param turn 轮次（可空）
     * @return 事件行
     */
    public static DaWorkflowLogRow of(final String workflowId, final String agentId,
            final String eventType, final String contentJson, final Integer turn) {
        return new DaWorkflowLogRow(java.util.UUID.randomUUID().toString(), workflowId, agentId,
                null, turn, eventType, null, contentJson, null, null, null, null);
    }
}
