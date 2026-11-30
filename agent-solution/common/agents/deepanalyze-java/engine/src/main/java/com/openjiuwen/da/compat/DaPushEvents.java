/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.Map;

/**
 * 推送事件发布器——SSE 统一协议的事件源接入面（领域命名方法）。
 *
 * <p>每个方法对应一类前端可订阅的推送事件，内部委托
 * {@link DaPushEventBus}。事件源（文档处理管线、工作流引擎等）调用
 * 本类发布——不直接持有总线，保证事件名与载荷契约在单一处所定义。</p>
 *
 * <p>事件契约（与前端 useSSE.ts 的 SseServerMessage 类型一一对应）：</p>
 * <ul>
 *   <li>文档处理五件：doc_upload_progress / doc_processing_step /
 *       doc_ready / doc_level_ready / doc_error——订阅键 "doc:{kbId}"</li>
 *   <li>工作流两件（已接线）：workflow_start / workflow_complete——
 *       订阅键 "workflow:{workflowId}"，workflowId 经 workflow_run 出参
 *       外流。逐成员事件（workflow_agent_start / tool_call / tool_result /
 *       chunk / complete）不走本总线：前端拿到 workflowId 之前订阅不了，
 *       成员事件连同起止事件以 workflow_event 写进发起任务自己的 SSE
 *       （{@code DaWorkflowEvents} → {@link DaSessionEventTap}）</li>
 * </ul>
 *
 * @since 0.1.3
 */
public final class DaPushEvents {
    private DaPushEvents() {
    }

    private static void publish(String key, String event, Map<String, Object> data) {
        DaPushEventBus.getInstance().publish(key, event, data);
    }

    // -----------------------------------------------------------------------
    // 文档处理事件（订阅键 "doc:{kbId}"）
    // -----------------------------------------------------------------------

    /**
     * 文档上传进度。
     *
     * @param kbId 知识库 id
     * @param docId 文档 id
     * @param progress 进度百分比
     */
    public static void docUploadProgress(String kbId, String docId, int progress) {
        publish("doc:" + kbId, "doc_upload_progress",
                Map.of("kbId", kbId, "docId", docId, "progress", progress));
    }

    /**
     * 文档处理步骤。
     *
     * @param kbId 知识库 id
     * @param docId 文档 id
     * @param step 当前步骤
     * @param progress 进度百分比
     */
    public static void docProcessingStep(String kbId, String docId, String step, int progress) {
        publish("doc:" + kbId, "doc_processing_step",
                Map.of("kbId", kbId, "docId", docId, "step", step, "progress", progress));
    }

    /**
     * 文档就绪。
     *
     * @param kbId 知识库 id
     * @param docId 文档 id
     * @param filename 文件名
     */
    public static void docReady(String kbId, String docId, String filename) {
        publish("doc:" + kbId, "doc_ready",
                Map.of("kbId", kbId, "docId", docId, "filename", filename));
    }

    /**
     * 文档层级就绪。
     *
     * @param kbId 知识库 id
     * @param docId 文档 id
     * @param level 层级（L0/L1/L2）
     */
    public static void docLevelReady(String kbId, String docId, String level) {
        publish("doc:" + kbId, "doc_level_ready",
                Map.of("kbId", kbId, "docId", docId, "level", level));
    }

    /**
     * 文档处理失败。
     *
     * @param kbId 知识库 id
     * @param docId 文档 id
     * @param error 错误信息
     */
    public static void docError(String kbId, String docId, String error) {
        publish("doc:" + kbId, "doc_error",
                Map.of("kbId", kbId, "docId", docId, "error", error));
    }

    // -----------------------------------------------------------------------
    // 工作流事件（订阅键 "workflow:{workflowId}"）
    // -----------------------------------------------------------------------

    /**
     * 工作流启动。
     *
     * @param workflowId 工作流 id
     * @param teamName 团队名
     * @param mode 模式
     * @param agentCount 成员数
     */
    public static void workflowStart(String workflowId, String teamName, String mode, int agentCount) {
        publish("workflow:" + workflowId, "workflow_start",
                Map.of("workflowId", workflowId, "teamName", teamName,
                        "mode", mode, "agentCount", agentCount));
    }

    /**
     * 工作流完成。
     *
     * @param workflowId 工作流 id
     * @param status 状态
     * @param totalDurationMs 总耗时（毫秒）
     * @param resultCount 结果数
     */
    public static void workflowComplete(String workflowId, String status, long totalDurationMs,
            int resultCount) {
        publish("workflow:" + workflowId, "workflow_complete",
                Map.of("workflowId", workflowId, "status", status,
                        "totalDuration", totalDurationMs, "resultCount", resultCount));
    }
}
