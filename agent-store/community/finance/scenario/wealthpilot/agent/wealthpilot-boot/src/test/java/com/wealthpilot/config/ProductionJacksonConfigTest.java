/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wealthpilot.api.dto.admin.ModelRowDto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 生产 Jackson 序列化配置回归（契约回归承诺：
 * 命名策略 / NON_NULL 漂移『即测试失败』）。
 *
 * <p>各契约测试用自建 SNAKE_CASE mapper，绕开生产 {@link JacksonConfig}——把生产的
 * snakeCaseNamingCustomizer 删掉或有人开启 NON_NULL，那些测试仍全绿。本测试直接注入
 * 由 {@link JacksonAutoConfiguration} + {@link JacksonConfig} 装配的生产 ObjectMapper，
 * 使生产序列化配置漂移可见：</p>
 * <ul>
 * <li>SNAKE_CASE 命名策略生效（camelCase bean 属性 → snake_case 键）；</li>
 * <li>NON_NULL 未被开启（null 值键仍输出——Python FastAPI 会输出 null 键，前端有依赖）；</li>
 * <li>Map key 透传不被命名策略改写（MCP 透传响应如 assetInfo/stats 内 camelCase 原样）。</li>
 * </ul>
 *
 * <p>最小上下文：只加载 Jackson 自动配置 + 生产 JacksonConfig，无 DB / 网关 / SDK 依赖。</p>
 */
@SpringBootTest(classes = ProductionJacksonConfigTest.JacksonOnlyApp.class)
class ProductionJacksonConfigTest {
    @org.springframework.context.annotation.Configuration
    @Import({JacksonAutoConfiguration.class, JacksonConfig.class})
    static class JacksonOnlyApp {
    }

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * camelCase bean 属性 + 一个 null 字段（探测命名策略与 NON_NULL 漂移）
     */
    static class Probe {
        private String customerId = "cust-1";
        private String createdAt = null;

        /**
         * getCustomerId.
         *
         * @return result
         */
        public String getCustomerId() {
            return customerId;
        }

        /**
         * getCreatedAt.
         *
         * @return result
         */
        public String getCreatedAt() {
            return createdAt;
        }
    }

    @Test
    void productionMapperUsesSnakeCaseNaming() throws Exception {
        String json = objectMapper.writeValueAsString(new Probe());
        assertTrue(json.contains("\"customer_id\""),
                "生产 mapper 必须按 SNAKE_CASE 序列化 bean 属性（键 customer_id），实际=" + json);
        assertFalse(json.contains("\"customerId\""),
                "camelCase 键泄漏说明生产 snakeCaseNamingCustomizer 被删/未生效，实际=" + json);
    }

    @Test
    void productionMapperDoesNotEnableNonNull() throws Exception {
        // Python FastAPI 输出 null 键（如 created_at=null），前端有依赖；JacksonConfig 明令禁止 NON_NULL
        String json = objectMapper.writeValueAsString(new Probe());
        assertTrue(json.contains("\"created_at\":null"),
                "null 值键必须仍被输出（未开启 NON_NULL），实际=" + json);
    }

    @Test
    void productionMapperLeavesMapKeysUntouched() throws Exception {
        // 命名策略只作用于 POJO bean 属性，不改写 Map key（MCP 透传响应内 camelCase 原样）
        Map<String, Object> passthrough = new LinkedHashMap<>();
        passthrough.put("assetInfo", Map.of("totalAssets", 1));
        String json = objectMapper.writeValueAsString(passthrough);
        assertTrue(json.contains("\"assetInfo\"") && json.contains("\"totalAssets\""),
                "Map key 必须原样透传（不被 SNAKE_CASE 改写），实际=" + json);
    }

    @Test
    void realContractDtoSerializesToSnakeCaseKeys() throws Exception {
        // 用真实契约 DTO（ModelRowDto）验证生产 mapper 产出前端固定读取的 snake_case 键全集
        ModelRowDto row = new ModelRowDto(1, "主模型", "https://gw/v3", "glm-5.3", "main", "主对话",
                1024, 8192, true, true, "********", "2026-09-01T00:00:00Z", "2026-09-02T00:00:00Z");
        String json = objectMapper.writeValueAsString(row);
        for (String key : new String[]{"base_url", "role_label", "thinking_budget",
                "max_tokens", "token_set", "created_at", "updated_at"}) {
            assertTrue(json.contains("\"" + key + "\""),
                    "契约键 " + key + " 缺失（生产命名策略漂移），实际=" + json);
        }
        assertEquals("主对话", objectMapper.readTree(json).get("role_label").asText());
    }
}
