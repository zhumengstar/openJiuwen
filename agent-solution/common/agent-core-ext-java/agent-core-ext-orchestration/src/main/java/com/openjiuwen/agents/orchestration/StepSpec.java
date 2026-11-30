/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.List;

/**
 * 图纸步骤声明。
 *
 * @param id 步骤 id（蓝图内唯一）
 * @param member 成员 id（必须已在 members 声明）
 * @param dependsOn 上游步骤 id 列表（DAG 型声明边；其它型必须为空）
 * @param skipIf 跳过策略（默认 {@link SkipPolicy#NEVER}）
 * @param when 执行条件（null = 无条件；条件引用的步骤须在 dependsOn 里）
 * @since 2026-10
 */
public record StepSpec(String id, String member, List<String> dependsOn, SkipPolicy skipIf, StepCondition when) {

    /**
     * 规范化构造：dependsOn/skipIf 缺省值固化（null → 空列表 / NEVER），整体不可变。
     *
     * @param id 步骤 id
     * @param member 成员 id
     * @param dependsOn 上游步骤 id 列表
     * @param skipIf 跳过策略
     * @param when 执行条件（可为 null）
     */
    public StepSpec {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        skipIf = skipIf == null ? SkipPolicy.NEVER : skipIf;
    }

    /**
     * 无条件步骤。
     *
     * @param id 步骤 id
     * @param member 成员 id
     * @param dependsOn 上游步骤 id 列表
     * @param skipIf 跳过策略
     */
    public StepSpec(String id, String member, List<String> dependsOn, SkipPolicy skipIf) {
        this(id, member, dependsOn, skipIf, null);
    }
}
