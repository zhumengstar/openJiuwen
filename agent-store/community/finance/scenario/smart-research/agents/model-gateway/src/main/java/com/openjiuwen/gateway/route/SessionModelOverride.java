/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import java.util.Optional;

/**
 * 会话覆盖查询 SPI（M3 用户侧 BYOK，设计「会话覆盖 > 路由表 > 默认链」最优先级；
 * 批2 扩展：同时带出会话级采样/思考参数，落 conversation.params）。
 * 返回该会话绑定的覆盖 model_config_id（用户写作模型卡选择）与会话级 LlmParams
 * （写作模型卡高级参数折叠区），实现由宿主注入（lead = ConversationService::findSessionOverride，
 * 幂等静态接线见 ModelRouter）。
 * 
 * <p>覆盖仅作用于显式传 sessionId 的写作链解析点（{@code ModelRoutes.resolveForSession}），
 * 对话轮不经此点——「写作链生效、对话轮不吃」。
 * 覆盖模型合法性（active 且属主本人 ∨ 平台开放选用）在写入会话时已校验（ConversationService）。
 *
 * @since v1.0.0
 */
@FunctionalInterface
public interface SessionModelOverride {
    /**
     * 会话覆盖：modelConfigId 与 params 任一非空即有覆盖；两者皆空返回 empty（调用方回落原链）。 
     *
     * @param sessionId 会话ID。
     * @return 返回解析的结果。
     */
    Optional<SessionOverride> resolve(String sessionId);

    /** 会话覆盖数据：覆盖 model_config_id（可空=未选写作模型）+ 会话级采样/思考参数（可空）。 */
    record SessionOverride(String modelConfigId, LlmParams params) {}
}
