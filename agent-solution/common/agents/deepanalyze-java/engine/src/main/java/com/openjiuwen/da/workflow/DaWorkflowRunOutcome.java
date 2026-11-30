/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.BlueprintResult;

/**
 * 工作流运行回执——workflowId（SSE 订阅键）、蓝图结果、真实耗时与留痕前缀的封装。
 *
 * <p>workflowId 必须随出参外流：前端经 "workflow:{workflowId}" 订阅推送事件，
 * 键不外流则事件发了也无人可订（评审发现的 SSE 断点修复）。</p>
 *
 * <p>runPrefix（#457）：本次运行的留痕前缀（{@code r<n>}）——branch_id 的对外
 * 形态是 {@code r<n>/b-<m>}（与 subagent_transcript 出参/入参同形态）；前缀由
 * RunTranscripts.Run 持有，OutputArchive 拿不到 Run，经回执外流到出参构造点。</p>
 *
 * @param workflowId 工作流 id（前端订阅推送事件的键）
 * @param result 蓝图执行结果（步骤留痕 + 末个实际执行步产物）
 * @param durationMs 真实耗时（毫秒）
 * @param runPrefix 本次运行的留痕前缀（branch_id 对外前缀形态的来源）
 * @since 0.1.3
 */
public record DaWorkflowRunOutcome(String workflowId, BlueprintResult result, long durationMs,
        String runPrefix) {

    /**
     * 三参便利构造（无前缀——前缀缺席时 branch_id 保持裸值，测试旧基线兼容）。
     *
     * @param workflowId 工作流 id
     * @param result 蓝图结果
     * @param durationMs 耗时毫秒
     */
    public DaWorkflowRunOutcome(final String workflowId, final BlueprintResult result, final long durationMs) {
        this(workflowId, result, durationMs, "");
    }
}
