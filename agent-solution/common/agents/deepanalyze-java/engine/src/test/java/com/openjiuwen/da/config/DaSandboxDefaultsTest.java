/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.List;

/**
 * 引擎远程 Sandbox 默认配置测试。
 *
 * @since 0.1.4
 */
class DaSandboxDefaultsTest {
    @Test
    void remoteSandbox_isDisabledByDefault() throws IOException {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application", new ClassPathResource("application.yml"));

        assertThat(sources).hasSize(1);
        assertThat(sources.get(0).getProperty("openjiuwen.service.external.sandbox.enabled"))
                .isEqualTo(false);
    }
}
