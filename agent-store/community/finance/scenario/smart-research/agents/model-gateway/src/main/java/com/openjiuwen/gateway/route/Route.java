/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import java.util.Map;

/**
 * 一次路由解析结果：单个 LLM 调用点所需的全部模型连接与采样参数。
 * （自 standalone-mvp ModelRouter.Route 随迁，字段语义不变。）
 * 
 * <p>批1（网关参数方案 2026-09-09）：追加采样/思考槽位——temperature/maxTokens/timeout 维持
 * 原槽位不动（存量消费点零改动），topP/thinkingMode/thinkingEffort/thinkingBudget/extraParams
 * 由 RouteService 从 model_config.params 解析带出，ModelRouter 按合并链归并。
 * 旧 7 参构造器保留：存量调用点/单测零改动。
 *
 * @since v1.0.0
 */
public record Route(String provider, String apiKey, String apiBase, String model,
                    Double temperature, Integer maxTokens, Double timeout,
                    Double topP, String thinkingMode, String thinkingEffort,
                    Integer thinkingBudget, Map<String, Object> extraParams) {
    /**
     * 旧 7 参兼容构造（新槽位全 null=未配置）。 
     *
     * @param provider 提供者。
     * @param apiKey API键。
     * @param apiBase API基础。
     * @param model 模型。
     * @param temperature 温度。
     * @param maxTokens 参数 maxTokens。
     * @param timeout 超时。
     */
    public Route(String provider, String apiKey, String apiBase, String model,
                 Double temperature, Integer maxTokens, Double timeout) {
        this(provider, apiKey, apiBase, model, temperature, maxTokens, timeout, null, null, null, null, null);
    }

    /**
     * 采样参数视图（timeout 不进——调用超时非生成参数，仍走独立槽位）。 
     *
     * @return 返回处理结果。
     */
    public LlmParams samplingParams() {
        return new LlmParams(temperature, topP, maxTokens, thinkingMode, thinkingEffort, thinkingBudget, extraParams);
    }

    /**
     * 思考模式覆盖副本（批3 step2 写作链默认 off 用）：仅替换 thinkingMode 槽位，其余 11 槽位原样。
     * 供 ModelRoutes.resolveForWriting 在不改采样链的前提下施加写作默认语义。
     *
     * @param mode 模式。
     * @return 返回处理结果。
     */
    public Route withThinkingMode(String mode) {
        return new Route(provider, apiKey, apiBase, model, temperature, maxTokens, timeout,
                topP, mode, thinkingEffort, thinkingBudget, extraParams);
    }
}
