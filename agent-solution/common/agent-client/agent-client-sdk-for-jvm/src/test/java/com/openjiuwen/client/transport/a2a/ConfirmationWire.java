/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.transport.a2a;

/**
 * 护栏确认的线上报文样例，形态取自 EDPAgent 实测输出。
 *
 * @since 2026-09-17
 */
final class ConfirmationWire {
    private ConfirmationWire() {
    }

    /**
     * 单条护栏确认中断。
     *
     * @param toolCallId 工具调用标识
     * @param risk 风险等级线上值
     * @return {@code _interrupt} JSON
     */
    static String edpaInterrupt(String toolCallId, String risk) {
        String context = "{\"tool_name\":\"bash\",\"_interrupt_kind\":\"tool_permission_ask\","
                + "\"guardrail_ask\":{\"command_summary\":\"sudo rm -rf /tmp/x\","
                + "\"matched_rules\":[{\"id\":\"shell_privilege_escalation\",\"source\":\"builtin\","
                + "\"raw\":\"tiered_policy:builtin:builtin[shell_privilege_escalation]\"}],"
                + "\"file_guard_hits\":[{\"path\":\"/etc/hosts\",\"match\":\"prefix\","
                + "\"raw\":\"file_guard:prefix:/etc/hosts\"}],"
                + "\"decision\":\"ask\",\"risk_hint\":\"" + risk + "\","
                + "\"actions\":[\"allow\",\"reject\",\"cancel\"]}}";
        return "{\"type\":\"__interaction__\",\"index\":0,"
                + "\"payload\":{\"id\":\"" + toolCallId + "\",\"value\":{\"toolCallId\":\"" + toolCallId + "\","
                + "\"toolName\":\"bash\",\"message\":\"工具 bash 请求确认\",\"context\":" + context + "}},"
                + "\"message\":\"工具 bash 请求确认\",\"context\":" + context + ","
                + "\"toolCallId\":\"" + toolCallId + "\",\"toolName\":\"bash\"}";
    }

    /**
     * 带确认中断的流式状态帧。
     *
     * @param taskId 任务标识
     * @param contextId 会话标识
     * @param interrupt {@code _interrupt} JSON
     * @return JSON-RPC 帧
     */
    static String inputRequiredFrame(String taskId, String contextId, String interrupt) {
        return "{\"jsonrpc\":\"2.0\",\"result\":{\"statusUpdate\":{\"taskId\":\"" + taskId + "\","
                + "\"contextId\":\"" + contextId + "\",\"status\":{\"state\":\"TASK_STATE_INPUT_REQUIRED\","
                + "\"message\":{\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"工具 bash 请求确认\"}],"
                + "\"metadata\":{\"_interrupt\":" + interrupt + "}}}}}}";
    }

    /**
     * 不带消息的流式状态帧。
     *
     * @param taskId 任务标识
     * @param contextId 会话标识
     * @param state 状态线上值
     * @return JSON-RPC 帧
     */
    static String statusFrame(String taskId, String contextId, String state) {
        return "{\"jsonrpc\":\"2.0\",\"result\":{\"statusUpdate\":{\"taskId\":\"" + taskId + "\","
                + "\"contextId\":\"" + contextId + "\",\"status\":{\"state\":\"" + state + "\"}}}}";
    }

    /**
     * 带确认中断的 Task 快照（GetTask 响应）。
     *
     * @param taskId 任务标识
     * @param contextId 会话标识
     * @param interrupt {@code _interrupt} JSON
     * @return JSON-RPC 响应
     */
    static String inputRequiredTask(String taskId, String contextId, String interrupt) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"q\",\"result\":{\"id\":\"" + taskId + "\","
                + "\"contextId\":\"" + contextId + "\",\"status\":{\"state\":\"TASK_STATE_INPUT_REQUIRED\","
                + "\"message\":{\"metadata\":{\"_interrupt\":" + interrupt + "}}}}}";
    }
}
