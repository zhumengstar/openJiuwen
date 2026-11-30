/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.toolkit.ToolMetadataLoader;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 启动校验钩子契约测试——shipped tool-metadata 装载即合法（fail-fast 面的行为锁）。
 */
class ToolContractStartupTest {
    @Test
    void shippedMetadataLoadsThroughStartupPath() throws IOException {
        String yaml;
        try (InputStream in = new DefaultResourceLoader()
                .getResource("classpath:tools/tool-metadata.yaml").getInputStream()) {
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> contracts = ToolMetadataLoader.load(yaml);
        // shipped 契约总数：tool-metadata.yaml 增删工具条目时须同步此数量
        assertThat(contracts).hasSize(59);
        assertThat(contracts.get(0).channel()).isEqualTo("openapi");
        assertThat(contracts.get(0).defaultVisibility()).isEqualTo("conditional");
    }
}
