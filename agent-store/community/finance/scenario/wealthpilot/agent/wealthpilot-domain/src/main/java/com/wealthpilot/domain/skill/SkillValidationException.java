/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

/**
 * 400 语义：slug 不合法 / zip 非法 / zip-slip 路径 / 条目与体积超限（advice 映射 400 {"detail":...}）
 *
 * @since 0.1.0
 */
public class SkillValidationException extends SkillException {
    /**
     * SkillValidationException.
     *
     * @param message message
     */
    public SkillValidationException(String message) {
        super(message);
    }
}
