/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * 步骤跳过策略——声明式受限子集（不发明谓词语言）。
 *
 * <p>设计裁决（设计稿 §2）：自由谓词表达式一旦发布就是永久兼容面；
 * v0.1 只提供两档，等真实场景出现再扩。</p>
 *
 * @since 2026-10
 */
public enum SkipPolicy {
    /** 从不跳过（默认）。 */
    NEVER,
    /** 声明的全部上游产物缺席（SKIPPED 或空白输出）时跳过本步。 */
    DEPS_INCONCLUSIVE
}
