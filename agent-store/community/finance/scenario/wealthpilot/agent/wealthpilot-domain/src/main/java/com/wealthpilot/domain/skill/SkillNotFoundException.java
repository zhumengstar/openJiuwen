/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

/**
 * 404 语义：技能不存在 / 没有可导出的技能（advice 映射 404 {"detail":...}）
 *
 * @since 0.1.0
 */
public class SkillNotFoundException extends SkillException {
    /**
     * SkillNotFoundException.
     *
     * @param message message
     */
    public SkillNotFoundException(String message) {
        super(message);
    }
}
