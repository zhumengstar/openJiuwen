/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.support;

import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 提供应用测试使用的默认运行时和模型配置。
 *
 * @since 0.1.0
 */
public final class ApplicationTestProperties {
    private ApplicationTestProperties() {
    }

    /**
     * 加载测试使用的应用配置环境。
     *
     * @return 加载测试使用的应用配置环境
     */
    public static StandardEnvironment environment() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        try {
            new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                    .forEach(source -> environment.getPropertySources().addLast(source));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return environment;
    }
}
