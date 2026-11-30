/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * 步骤执行条件：按某个上游步骤的输出是否包含一段文本决定本步执行与否（不满足即跳过）。
 *
 * @param step 被检查的上游步骤 id
 * @param text 要查找的文本
 * @param isContains true = 输出包含 text 时执行；false = 不包含时执行
 * @since 2026-10
 */
public record StepCondition(String step, String text, boolean isContains) {

    /**
     * 判定条件是否满足。
     *
     * @param upstreamOutput 上游步骤输出（未执行或跳过时为空串）
     * @return 满足返回 true
     */
    public boolean isSatisfiedBy(final String upstreamOutput) {
        boolean isFound = upstreamOutput != null && text != null && upstreamOutput.contains(text);
        return isContains == isFound;
    }
}
