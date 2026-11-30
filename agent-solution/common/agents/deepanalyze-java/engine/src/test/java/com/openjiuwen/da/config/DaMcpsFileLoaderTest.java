/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * mcps yaml 文件装载器契约测试——工具组 MVP 联调管道的形态锁。
 */
class DaMcpsFileLoaderTest {
    @Test
    void loadsOpenapiAndSseFromTestResource() {
        List<McpServerConfig> configs = DaMcpsFileLoader.load("classpath:mcps/test-mcps.yaml");

        assertThat(configs).hasSize(2);
        assertThat(configs.get(0).getServerId()).isEqualTo("kb-search-openapi");
        assertThat(configs.get(0).getClientType()).isEqualTo("openapi");
        assertThat(configs.get(0).getServerPath()).isEqualTo("classpath:tools/openapi/kb-search.yaml");
        assertThat(configs.get(0).getConnectTimeoutSeconds()).isEqualTo(30.0);
        assertThat(configs.get(1).getClientType()).isEqualTo("sse");
    }

    @Test
    void blankLocationReturnsEmpty() {
        assertThat(DaMcpsFileLoader.load("")).isEmpty();
        assertThat(DaMcpsFileLoader.load(null)).isEmpty();
    }

    @Test
    void missingFileReturnsEmptyNotException() {
        assertThat(DaMcpsFileLoader.load("classpath:mcps/nonexistent.yaml")).isEmpty();
    }

    @Test
    void malformedYamlFailsFast() {
        assertThatThrownBy(() -> DaMcpsFileLoader.load("file:src/test/resources/mcps/bad.yaml"))
                .isInstanceOf(IllegalStateException.class);
    }
}
