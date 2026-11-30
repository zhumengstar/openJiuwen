/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.Optional;

/**
 * 单步结果。
 *
 * @param stepId 步骤 id
 * @param memberId 成员 id
 * @param skipped 是否被跳过（true = 计划内在但按策略未执行）
 * @param output 产物文本（跳过或缺席为空——「无结果」以缺席表达，不双态）
 * @param branchId TraceForest 分支 id（步态审计入口）
 * @since 2026-10
 */
public record StepOutcome(String stepId, String memberId, boolean skipped, String output, String branchId) {

    /**
     * 获取产物文本（缺席以 empty 表达）。
     *
     * @return 产物文本（缺席以 empty 表达）
     */
    public Optional<String> outputText() {
        return output == null || output.isBlank() ? Optional.empty() : Optional.of(output);
    }
}
