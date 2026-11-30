/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

/**
 * workflows 起任务的写入行（参数对象——门禁方法参数上限纪律）。
 *
 * @param workflowId 行 id（调用侧生成并固化，重试幂等）
 * @param sessionId 会话 id
 * @param a2aTaskId A2A taskId（A2A 路径 runtime.parentTaskId；compat 路径
 *                  da.run.task_id）
 * @param teamName 团队名（单 Agent 路径 null）
 * @param mode 团队模式（单 Agent 路径 null）
 * @param goal 任务目标文本（前端卡片展示；取任务输入，可空）
 * @param agentCount 参与 Agent 数（前端卡片展示；单 Agent 路径 1，可空）
 * @since 0.1.4
 */
public record DaWorkflowStart(String workflowId, String sessionId, String a2aTaskId, String teamName,
        String mode, String goal, Integer agentCount) {
}
