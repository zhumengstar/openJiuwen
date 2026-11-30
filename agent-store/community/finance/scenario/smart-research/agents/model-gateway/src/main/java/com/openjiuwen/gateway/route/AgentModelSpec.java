/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

/**
 * agent-def.model 的非敏感快照（v1.6 语义：仅 model 名与采样参数参与解析，
 * apiKey/apiBase/provider 凭证字段不进网关——agent-def 不绑死凭证）。
 * 
 * <p>gateway 不依赖 standalone-mvp（依赖方向：standalone-mvp → gateway），
 * AgentDefinition.ModelConfig 由宿主侧适配为本快照后传入（见 standalone-mvp ModelRoutes.spec）。
 * 
 * <p>批1：追加 topP/thinkingMode/thinkingEffort/thinkingBudget 槽位（agent-def.model 级参数
 * 入口，合并链仅次于请求级）；4 参旧构造器保留，存量适配点零改动。
 *
 * @since v1.0.0
 */
public record AgentModelSpec(String model, Double temperature, Integer maxTokens, Double timeout,
                            Double topP, String thinkingMode, String thinkingEffort, Integer thinkingBudget) {
    /**
     * 为空。
     */
    public static final AgentModelSpec EMPTY =
            new AgentModelSpec(null, null, null, null, null, null, null, null);

    /**
     * 执行 ofModel 相关逻辑。
     *
     * @param model 模型。
     * @return 返回处理结果。
     */
    public static AgentModelSpec ofModel(String model) {
        return new AgentModelSpec(model, null, null, null, null, null, null, null);
    }

    /**
     * 4 参旧构造（存量调用点零改动）。 
     *
     * @param model 模型。
     * @param temperature 温度。
     * @param maxTokens 参数 maxTokens。
     * @param timeout 超时。
     */
    public AgentModelSpec(String model, Double temperature, Integer maxTokens, Double timeout) {
        this(model, temperature, maxTokens, timeout, null, null, null, null);
    }
}
