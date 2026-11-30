/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全局 Jackson 定制：Spring MVC 的 ObjectMapper 启用 SNAKE_CASE 命名策略。
 *
 * <p>契约对齐 Python FastAPI（响应键 customer_id/created_at/tool_calls/...）。
 * 命名策略只作用于 POJO bean 属性名，<b>不改写 Map key</b>——因此 MCP 透传响应
 * （LinkedHashMap 原样键，如 summary 的 assetInfo/stats 内 camelCase 四键）不受影响。</p>
 *
 * <p><b>禁止</b>顺手启用 NON_NULL：Python 端会输出 null 键，前端有依赖风险。</p>
 *
 * <p>注意分工：内部 JSON 串（tool_calls 落库等）走 common 模块 JsonUtils 的
 * 独立单例 mapper（默认命名策略），与本定制互不影响。</p>
 *
 * @since 0.1.0
 */
@Configuration
public class JacksonConfig {
    /**
     * snakeCaseNamingCustomizer.
     *
     * @return result
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer snakeCaseNamingCustomizer() {
        return builder -> builder.propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    }
}
