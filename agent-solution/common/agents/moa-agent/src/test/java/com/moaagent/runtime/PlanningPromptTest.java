/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.runtime.orchestration.MoaProperties;

import org.junit.jupiter.api.Test;

/**
 * 验证 PlanningPrompt 的行为及回归场景。
 *
 * @since 0.1.0
 */
class PlanningPromptTest {
    @Test
    void describesGenericOrchestrationNoIndustrySpecificAssumptions() {
        String prompt = new MoaProperties(null).prompt("orchestration");
        assertThat(prompt).contains("不预设行业", "能力契约", "按用户目标和能力边界拆分", "替代选项",
                "执行对象、输入参数、作用范围、输出要求和限制条件", "共同约束", "下游服务负责")
                .doesNotContain("分配工时", "接收人", "工作区", "时长", "参与凭证", "库存", "仓库");
    }

    @Test
    void retainsDecompositionConfirmationAndConditionSafeguards() {
        String prompt = new MoaProperties(null).prompt("orchestration");
        assertThat(prompt).contains("不得把完整复合请求复制到多个子任务", "不能代替 query 的拆分",
                "单任务必须保留本次用户原文", "修正各任务 query 后重新提交", "不得凭空补充",
                "depends_on", "when", "condition", "不需要能力预先声明输出结构", "不能改成无条件执行",
                "plan_confirmation",
                "不得替用户生成确认答复", "不得调用任何其他工具绕过闸门", "挂起任务仅作只读提示");
    }
}
