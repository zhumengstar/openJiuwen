/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finmcp;

import com.openjiuwen.search.SearchRouter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * fin-mcp-server 装配冒烟：完整 context（spring-ai MCP server + search-sdk autoconfig）加载成功，
 * 两源 key 已配时 SearchRouter 路由表含 petal + bochaai，默认源=search.provider 指定值。
 */
@SpringBootTest(properties = {
        "search.provider=petal",
        "petal.search.api-key=__YOUR_PETAL_SEARCH_API_KEY__",
        "bocha.api-key=__YOUR_BOCHA_API_KEY__",
})
class FinMcpContextTest {
    @Autowired
    SearchRouter router;

    @Test
    void twoSourcesWired_defaultProviderPetal() {
        assertTrue(router.getProviders().containsKey("petal"));
        assertTrue(router.getProviders().containsKey("bochaai"));
        assertEquals("petal", router.getDefaultProvider());
    }
}
