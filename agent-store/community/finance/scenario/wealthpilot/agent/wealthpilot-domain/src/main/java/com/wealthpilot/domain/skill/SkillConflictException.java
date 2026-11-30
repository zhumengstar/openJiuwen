/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

/**
 * 409 语义：技能已存在（advice 映射 409 {"detail":...}）
 *
 * @since 0.1.0
 */
public class SkillConflictException extends SkillException {
    /**
     * SkillConflictException.
     *
     * @param message message
     */
    public SkillConflictException(String message) {
        super(message);
    }
}
