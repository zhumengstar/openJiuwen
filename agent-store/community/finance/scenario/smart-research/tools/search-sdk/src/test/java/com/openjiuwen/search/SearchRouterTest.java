/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SearchRouter 路由逻辑单测（不触发真实 HTTP——FakeClient 直接返回固定结果）。
 *
 * <p>覆盖：多源路由 / 默认源回落 / 未配 key 源跳过 / 单选兼容 / 全未配空路由。
 * 通过 mock ApplicationContext + 反射注入字段，绕开 Spring context，只测路由决策本身。
 */
class SearchRouterTest {
    /** 可控的 SearchClient 假实现（不走 HTTP）。 */
    static class FakeClient implements SearchClient {
        final String name;
        final boolean isConfigured;
        final boolean isEnabled;
        final String result;

        FakeClient(String name, boolean isConfigured, String result) {
            this(name, isConfigured, true, result);
        }

        FakeClient(String name, boolean isConfigured, boolean isEnabled, String result) {
            this.name = name;
            this.isConfigured = isConfigured;
            this.isEnabled = isEnabled;
            this.result = result;
        }

        @Override
        public String search(String keyword) {
            return result;
        }
        @Override
        public String providerName() {
            return name;
        }
        @Override
        public boolean isConfigured() {
            return isConfigured;
        }
        @Override
        public boolean isEnabled() {
            return isEnabled;
        }
    }

    private SearchRouter build(Map<String, SearchClient> beans, String defaultProvider) throws Exception {
        SearchRouter router = new SearchRouter();
        ApplicationContext ctx = mock(ApplicationContext.class);
        when(ctx.getBeansOfType(SearchClient.class)).thenReturn(beans);
        java.lang.reflect.Field f = SearchRouter.class.getDeclaredField("ctx");
        f.setAccessible(true);
        f.set(router, ctx);
        java.lang.reflect.Field d = SearchRouter.class.getDeclaredField("defaultProviderCfg");
        d.setAccessible(true);
        d.set(router, defaultProvider);
        router.init();
        return router;
    }

    @Test
    void multiProviders_selectByProvider_unknownFallsBackDefault() throws Exception {
        FakeClient petal = new FakeClient("petal", true, "PETAL");
        FakeClient bocha = new FakeClient("bochaai", true, "BOCHA");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);
        beans.put("bochaai", bocha);

        SearchRouter router = build(beans, "petal");

        // 路由表 + 默认源
        assertEquals(java.util.Set.of("petal", "bochaai"), router.getProviders().keySet());
        assertEquals("petal", router.getDefaultProvider());
        // 按 provider 选源
        assertEquals("PETAL", router.search("kw", "petal"));
        assertEquals("BOCHA", router.search("kw", "bochaai"));
        // 未知 provider 回落默认源
        assertEquals("PETAL", router.search("kw", "unknown"));
        // 默认 search() 走默认源
        assertEquals("PETAL", router.search("kw"));
        // resolve 返回正确 client
        assertEquals("bochaai", router.resolve("bochaai").orElseThrow().providerName());
    }

    @Test
    void defaultProviderNotWired_fallsBackToFirstInRouteTable() throws Exception {
        FakeClient petal = new FakeClient("petal", true, "PETAL");
        FakeClient bocha = new FakeClient("bochaai", true, "BOCHA");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);
        beans.put("bochaai", bocha);

        // 配置默认源 bochaai 但未装配（未配 key），回落第一个（petal）
        SearchRouter router = build(beans, "bochaai");
        // 这里 bochaai 已装配，故默认仍取 bochaai——换用「bochaai 未配 key」场景验证回落
        assertEquals("bochaai", router.getDefaultProvider());

        // bochaai 未配 key（isConfigured=false）→ 路由表仅 petal，默认回落 petal
        FakeClient bochaUnconfigured = new FakeClient("bochaai", false, "BOCHA");
        beans.put("bochaai", bochaUnconfigured);
        SearchRouter r2 = build(beans, "bochaai");
        assertEquals(java.util.Set.of("petal"), r2.getProviders().keySet());
        assertEquals("petal", r2.getDefaultProvider());
        assertEquals("PETAL", r2.search("kw", "bochaai")); // 未配源回落默认
    }

    @Test
    void sourceWithoutKey_excludedFromRouteTable() throws Exception {
        FakeClient petal = new FakeClient("petal", true, "PETAL");
        FakeClient bocha = new FakeClient("bochaai", false, "BOCHA");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);
        beans.put("bochaai", bocha);

        SearchRouter router = build(beans, "petal");
        assertEquals(java.util.Set.of("petal"), router.getProviders().keySet());
        assertTrue(!router.getProviders().containsKey("bochaai"));
    }

    @Test
    void keyConfiguredButDisabled_excluded_explicitFallsBackDefault() throws Exception {
        // 启用维度（2026-09-21）：key 已配 ≠ 启用——mock/占位 key 治理，enabled=false 不进路由表
        FakeClient petal = new FakeClient("petal", true, "PETAL");
        FakeClient mockBocha = new FakeClient("bochaai", true, false, "MOCK");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);
        beans.put("bochaai", mockBocha);

        SearchRouter router = build(beans, "petal");
        assertEquals(java.util.Set.of("petal"), router.getProviders().keySet());
        assertTrue(!router.getProviders().containsKey("bochaai"));
        // 显式指定被禁用源 → 回落默认源（与未配 key 同语义）
        assertEquals("PETAL", router.search("kw", "bochaai"));
    }

    @Test
    void allSourcesDisabled_emptyRoute_returnsEmpty() throws Exception {
        FakeClient disabled = new FakeClient("petal", true, false, "PETAL");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", disabled);

        SearchRouter router = build(beans, "petal");
        assertTrue(router.getProviders().isEmpty());
        assertNull(router.getDefaultProvider());
        assertEquals("", router.search("kw"));
    }

    @Test
    void singleSelectCompat_onlyDefaultSourceWired() throws Exception {
        // 模拟旧单选配置：search.provider=petal + 仅 petal key
        FakeClient petal = new FakeClient("petal", true, "PETAL");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);

        SearchRouter router = build(beans, "petal");
        assertEquals("petal", router.getDefaultProvider());
        assertEquals("PETAL", router.search("kw"));
        assertEquals("PETAL", router.search("kw", "bochaai")); // 未知回落默认
        assertEquals("petal", router.resolve("bochaai").orElseThrow().providerName()); // 未装配源回落默认
    }

    @Test
    void allKeysMissing_emptyRoute_returnsEmpty() throws Exception {
        FakeClient petal = new FakeClient("petal", false, "PETAL");
        Map<String, SearchClient> beans = new HashMap<>();
        beans.put("petal", petal);

        SearchRouter router = build(beans, "petal");
        assertTrue(router.getProviders().isEmpty());
        assertNull(router.getDefaultProvider());
        assertEquals("", router.search("kw"));
        assertTrue(router.resolve("petal").isEmpty());
    }
}
