/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

/**
 * 解析上下文（v2 子智能体维度）：路由键 + 发起调用的子智能体。
 * 
 * <p>路由表按 {@code (route_key, agent_id)} 匹配：agentId 精确行 → 该用途全局默认行（agent_id
 * NULL/''）→ 回落链。agentId 为 null/空时只匹配全局行（独立形态/无会话上下文的调用点）。
 *
 * @since v1.0.0
 */
public record ResolveContext(String routeKey, String agentId) {
    /**
     * 执行 of 相关逻辑。
     *
     * @param routeKey 路由键。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    public static ResolveContext of(String routeKey, String agentId) {
        return new ResolveContext(routeKey, agentId);
    }
}
