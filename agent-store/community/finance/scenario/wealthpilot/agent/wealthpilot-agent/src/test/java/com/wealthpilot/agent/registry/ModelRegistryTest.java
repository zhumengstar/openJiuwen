/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.llm.Model;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.repository.ModelConfigRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ModelRegistry 单测（mock repo）：main/impression 选取、enabled 过滤、
 * properties 回落链、impression 缺失复用 main、行内空值/0 回落默认（Python `or` 语义）。
 * ModelFactory 用 spy + 假 Model，避免真建 SDK client。
 */
class ModelRegistryTest {
    private ModelConfigRepository repository;
    private WealthpilotProperties properties;
    private ModelFactory factory;
    private ModelRegistry registry;

    @BeforeEach
    void setUp() {
        repository = mock(ModelConfigRepository.class);
        properties = new WealthpilotProperties();
        factory = spy(new ModelFactory(properties));

        // 每次 build 返回一个新的假 Model 实例，便于断言 main/impression 复用关系
        doAnswer(invocation -> mock(Model.class))
                .when(factory).build(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
        registry = new ModelRegistry(repository, properties, factory);
    }

    private static ModelConfig row(int id, String role, boolean enabled,
                                   String baseUrl, String token, String modelName,
                                   Integer thinkingBudget, Integer maxTokens) {
        ModelConfig row = new ModelConfig();
        row.setId(id);
        row.setName("row-" + id);
        row.setRole(role);
        row.setEnabled(enabled);
        row.setBaseUrl(baseUrl);
        row.setToken(token);
        row.setModel(modelName);
        row.setThinkingBudget(thinkingBudget);
        row.setMaxTokens(maxTokens);
        return row;
    }

    @Test
    void picksFirstEnabledMainAndImpressionRowsByIdOrder() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "standby", true, "https://s", "ts", "standby-m", 1024, 8192),
                row(2, "main", true, "https://main", "t2", "glm-5.3", 2048, 4096),
                row(3, "main", true, "https://main2", "t3", "second-main", 1024, 8192),
                row(4, "impression", true, "https://imp", "t4", "deepseek-v4-flash", 512, 1024),
                row(5, "impression", false, "https://imp2", "t5", "disabled-imp", 512, 1024)));

        registry.reload();

        // Python runtime.py _load_models：next((r for r in rows if role==… and enabled), None)
        verify(factory).build(eq("https://main"), eq("t2"), eq("glm-5.3"), eq(2048), eq(4096), eq(true));
        verify(factory).build(eq("https://imp"), eq("t4"), eq("deepseek-v4-flash"), eq(512), eq(1024), eq(false));
        verify(factory, times(2)).build(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
        assertNotSame(registry.main(), registry.impression());
    }

    @Test
    void missingImpressionRowReusesMainInstance() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "main", true, "https://main", "t1", "glm-5.3", 1024, 8192)));

        registry.reload();

        verify(factory, times(1)).build(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
        assertSame(registry.main(), registry.impression(), "Python：未配置初印象模型 → 复用主模型实例");
    }

    @Test
    void emptyTableFallsBackToProperties() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of());
        properties.getLlm().setBaseUrl("https://env-gw");
        properties.getLlm().setToken("env-token");
        properties.getLlm().setModel("env-main");
        properties.getLlm().setImpressionModel("env-imp");
        properties.getLlm().setThinkingBudget(777);
        properties.getLlm().setMaxTokens(3000);

        registry.reload();

        verify(factory).build(eq("https://env-gw"), eq("env-token"), eq("env-main"), eq(777), eq(3000), eq(true));
        verify(factory).build(eq("https://env-gw"), eq("env-token"), eq("env-imp"), eq(777), eq(3000), eq(false));
    }

    @Test
    void disabledMainRowFallsBackToPropertiesEvenWithImpressionRow() {
        // Python：main_row 为 None → 整个走 Settings 回落（impression 行同样被忽略）
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "main", false, "https://main", "t1", "glm-5.3", 1024, 8192),
                row(2, "impression", true, "https://imp", "t2", "deepseek-v4-flash", 512, 1024)));

        registry.reload();

        verify(factory).build(eq(""), eq(""), eq("glm-5.3"), eq(1024), eq(8192), eq(true));
        verify(factory).build(eq(""), eq(""), eq("deepseek-v4-flash"), eq(1024), eq(8192), eq(false));
        verify(factory, times(2)).build(any(), any(), any(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void nullOrZeroRowValuesFallBackToPythonOrDefaults() {
        // Python _row_settings：int(row["thinking_budget"] or 1024) / int(row["max_tokens"] or 8192)
        when(repository.findByOrderByIdAsc()).thenReturn(List.of(
                row(1, "main", true, "https://main", "t1", "glm-5.3", null, 0)));

        registry.reload();

        verify(factory).build(eq("https://main"), eq("t1"), eq("glm-5.3"), eq(1024), eq(8192), eq(true));
    }

    @Test
    void snapshotIsLazilyLoadedOnceAndRebuiltOnReload() {
        when(repository.findByOrderByIdAsc()).thenReturn(List.of());

        registry.main();
        registry.impression();
        verify(repository, times(1)).findByOrderByIdAsc();

        registry.reload();
        verify(repository, times(2)).findByOrderByIdAsc();
    }
}
