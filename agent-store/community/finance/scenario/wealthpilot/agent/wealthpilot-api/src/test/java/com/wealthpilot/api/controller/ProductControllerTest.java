/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.mcp.McpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ProductController 契约测试（对齐 Python backend/app/api/products.py list_products）：
 * 查询参数键名逐字核实（keyword/type/riskRating/page/pageSize，REST 键名保持前端契约
 * camelCase；MCP 侧参数名为 snake_case，由 WealthMcpClient 转换），
 * 响应 {products:[...]} 直接透传（内层键不受命名策略影响）。
 */
class ProductControllerTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private McpClient mcpClient;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mcpClient = mock(McpClient.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ProductController(mcpClient))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    @Test
    void list_defaultsAndPassThrough() throws Exception {
        Map<String, Object> product = new LinkedHashMap<>();
        product.put("prd_nm", "稳健理财A");   // 内层键原样透传（命名策略不改 Map key）
        product.put("riskRating", "R2");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("products", List.of(product));
        when(mcpClient.listProducts(null, null, null, 1, 50)).thenReturn(Mono.just(data));

        MvcResult result = mockMvc.perform(get("/api/products")).andExpect(status().isOk()).andReturn();

        verify(mcpClient).listProducts(null, null, null, 1, 50);
        Map<String, Object> body = SNAKE_MAPPER.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
        assertThat(body.keySet()).containsExactly("products");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> products = (List<Map<String, Object>>) body.get("products");
        assertThat(products.get(0).keySet()).containsExactly("prd_nm", "riskRating");
    }

    @Test
    void list_forwardsAllQueryParamNames() throws Exception {
        when(mcpClient.listProducts("理财", "fund", "R3", 2, 20)).thenReturn(Mono.just(Map.of("products", List.of())));

        mockMvc.perform(get("/api/products")
                        .param("keyword", "理财")
                        .param("type", "fund")
                        .param("riskRating", "R3")   // Python Query 参数名 camelCase 原文
                        .param("page", "2")
                        .param("pageSize", "20"))
                .andExpect(status().isOk());
        verify(mcpClient).listProducts("理财", "fund", "R3", 2, 20);
    }
}
