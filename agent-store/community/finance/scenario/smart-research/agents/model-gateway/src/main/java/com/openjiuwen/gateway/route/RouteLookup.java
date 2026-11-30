/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import java.util.Optional;

/**
 * 路由查询口：ModelRouter 解析链的数据源。生产实现 = gateway {@link RouteService}
 * （查 model_route_config / model_config，每次现查即改即生效）；单测注入 fake。
 *
 * @since v1.0.0
 */
public interface RouteLookup {
    /**
     * 查该路由键（+子智能体维度）绑定的模型配置。
     *
     * @param routeKey 路由键（ModelRouter.CONVERSATION / P2_COLLECTOR / P3_WRITER 等）
     * @param agentId  发起调用的子智能体（精确行优先，null/空 = 只查全局默认行）
     * @return 绑定的完整模型配置；未配置该键 / 绑定行不存在或非 active 时 empty（走回落链）
     */
    Optional<Route> routeOverride(String routeKey, String agentId);

    /**
     * 平台默认模型（model_config 默认 active 行，管理面改表即生效——替代 applyModelConfigFromDb
     * 刷单例 hack 的活数据源）。表无 active 行时 empty（回落 bootstrap llm*）。
     *
     * @return 返回处理结果。
     */
    Optional<Route> platformDefault();

    /**
     * 会话覆盖模型（M3 用户侧 BYOK）按 model_config_id 直取 Route——仅认 active 行。
     * 覆盖合法性（属主/开放选用）在写入会话时已校验；模型被删/停用 → empty（回落原链）。
     * default empty：SPI 实现方可选择性支持（gateway RouteService 已实现）。
     *
     * @param modelConfigId 模型配置ID。
     * @return 返回模型配置ID对应的结果。
     */
    default Optional<Route> routeByModelConfigId(String modelConfigId) {
        return Optional.empty();
    }
}
