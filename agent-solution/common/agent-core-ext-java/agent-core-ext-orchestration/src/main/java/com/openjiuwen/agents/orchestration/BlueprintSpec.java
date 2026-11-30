/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.List;

/**
 * 图纸规格——"按图纸施工"的图纸本体（不可变）。
 *
 * @param id 图纸 id（模板资产名，蓝图内唯一性由装载器保证非空）
 * @param type 图纸类型（四选一）
 * @param members 成员声明列表（声明序即并行层的登记序——parity 判据依赖）
 * @param steps 步骤声明列表（PARALLEL 型为空——由成员推导）
 * @since 2026-10
 */
public record BlueprintSpec(String id, BlueprintType type, List<MemberSpec> members, List<StepSpec> steps) {

    /**
     * 规范化构造：列表固化不可变。
     *
     * @param id 图纸 id
     * @param type 图纸类型
     * @param members 成员声明
     * @param steps 步骤声明
     */
    public BlueprintSpec {
        members = List.copyOf(members);
        steps = List.copyOf(steps);
    }
}
