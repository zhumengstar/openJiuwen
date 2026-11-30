/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

/**
 * 技能域异常基类。domain 模块不依赖 spring-web（无 ResponseStatusException/HttpStatus），
 * 故用自定义异常表达 HTTP 语义，由 api 模块 GlobalExceptionHandler 统一映射为
 * FastAPI 风格错误体 {"detail": message}：
 * <ul>
 * <li>{@link SkillValidationException} → 400（Python admin_skills.py 各 raise HTTPException(400)）</li>
 * <li>{@link SkillNotFoundException} → 404（Python raise HTTPException(404, "技能不存在") 等）</li>
 * <li>{@link SkillConflictException} → 409（Python raise HTTPException(409, "技能已存在：{slug}")）</li>
 * </ul>
 *
 * @since 0.1.0
 */
public abstract class SkillException extends RuntimeException {
    /**
     * SkillException.
     *
     * @param message message
     */
    protected SkillException(String message) {
        super(message);
    }
}
