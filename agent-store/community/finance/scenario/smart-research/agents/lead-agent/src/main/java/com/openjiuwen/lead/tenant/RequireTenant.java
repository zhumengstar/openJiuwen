/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tenant;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * @RequireTenant — 租户访问守卫注解（契约 C11.3，B 档预留）。
 *
 * <p>复用 agent-studio check_user_space 模式（Java AOP 实现）。
 * 标注在 Controller 方法上，AOP 切面校验请求的 tenantId ∈ user.tenantList，不匹配→403。
 *
 * <p>当前单租户：直通（不校验），后续多租户时实现 AOP 切面。
 * system bypass：lead-agent 内部编排走系统用户身份绕过检查（复用 agent-studio system_trigger 模式）。
 *
 * @author lead-agent
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequireTenant {
    /** 是否允许系统用户 bypass（默认 true，lead-agent 内部编排用）。 */
    boolean allowSystemBypass() default true;
}
