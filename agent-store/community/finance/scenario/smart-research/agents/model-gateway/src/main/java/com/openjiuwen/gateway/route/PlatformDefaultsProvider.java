/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

/**
 * 平台默认模型提供者（bootstrap 兜底）：MvpConfig llm*（yaml/env 初始加载，决议3 永久保留
 * 作独立形态兜底）。standalone-mvp 注入（GatewayRouteWiring），gateway 不反向依赖。
 * 
 * <p>运行期"平台默认"的活数据源是 {@link RouteLookup#platformDefault()}（model_config 表默认行，
 * 管理面改表即生效）；本提供者只在表无 active 行时兜底（env/yaml bootstrap）。
 * （conversation yaml 分流段已退役 2026-09-08——曾硬编码对话轮模型绕过 model_config 表。）
 *
 * @since v1.0.0
 */
public interface PlatformDefaultsProvider {
    /**
     * 平台默认 llm*（bootstrap：provider/apiKey/apiBase/model + 采样三参）。 
     *
     * @return 返回LLM默认的结果。
     */
    Route llmDefault();
}
