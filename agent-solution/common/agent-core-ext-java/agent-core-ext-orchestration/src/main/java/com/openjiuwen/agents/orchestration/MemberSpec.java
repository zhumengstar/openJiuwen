/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * 图纸成员声明——只持声明不持执行体。
 *
 * <p>执行体（core 团队 Agent 的包装，即 {@code SubAgentExecutor}）由宿主按
 * {@code memberId} 绑定注入——图纸因此可资产化为模板（1030 §二.8 模板库）。</p>
 *
 * @param id 成员 id（蓝图内唯一；绑定键）
 * @param instruction 任务指令（作为成员执行的 subGoal 基底）
 * @since 2026-10
 */
public record MemberSpec(String id, String instruction) {
}
