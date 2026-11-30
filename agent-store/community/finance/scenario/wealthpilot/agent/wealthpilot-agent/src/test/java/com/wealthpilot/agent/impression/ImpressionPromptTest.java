/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ImpressionPrompt 逐字移植守卫（计划 Phase 4：以 Python backend/app/api/customers.py
 * _IMPRESSION_SYSTEM_PROMPT 为准，旧 Java 版多出的「【合规边界】」段必须已删除）。
 */
class ImpressionPromptTest {
    @Test
    void systemPromptMatchesPythonBaselineVerbatim() {
        assertThat(ImpressionPrompt.SYSTEM_PROMPT)
                .startsWith("你是一名专业的银行客户关系分析助手。请基于以下客户信息，为客户经理生成一份客户初印象总结。")
                .contains("【任务要求】", "- 字数限制：200字以内", "【总结应包含的核心要素】", "【输出示例格式】")
                .endsWith("该客户是[客户类型]，具有[主要特征]。财务状况[评价]，风险偏好[倾向]。"
                        + "主要关注[需求方向]，建议重点关注[服务方向和关注点]。");

        // Python 三引号字符串紧贴内容：无前导/尾随换行
        assertThat(ImpressionPrompt.SYSTEM_PROMPT).doesNotStartWith("\n").doesNotEndWith("\n");

        // 计划明确：现 Java 版本多出的合规边界段以 Python 为准删除
        assertThat(ImpressionPrompt.SYSTEM_PROMPT).doesNotContain("合规边界");
    }
}
