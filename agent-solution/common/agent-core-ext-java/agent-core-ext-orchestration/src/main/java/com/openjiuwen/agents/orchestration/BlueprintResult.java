/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/**
 * 蓝图执行结果。
 *
 * @param blueprintId 图纸 id
 * @param outcomes 步骤结果（登记序 = 执行层序 × 层内声明序——parity 判据）
 * @param finalOutput 蓝图产物：最后一个有产出的执行层的产物（该层多个步骤有产出时按声明序以“## 步骤 id”分节拼接）
 * @since 2026-10
 */
public record BlueprintResult(String blueprintId, LinkedHashMap<String, StepOutcome> outcomes,
        String finalOutput) {

    /**
     * 获取蓝图最终产物文本。
     *
     * @return 蓝图产物（缺席以 empty 表达）
     */
    public Optional<String> finalOutputText() {
        return finalOutput == null || finalOutput.isBlank() ? Optional.empty() : Optional.of(finalOutput);
    }

    /**
     * 获取步骤结果的只读视图列表。
     *
     * @return 步骤结果只读视图
     */
    public List<StepOutcome> stepOutcomes() {
        return List.copyOf(outcomes.values());
    }
}
