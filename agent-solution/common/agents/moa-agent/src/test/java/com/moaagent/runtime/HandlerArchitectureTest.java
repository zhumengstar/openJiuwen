/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.controller.modules.EventHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;

import java.nio.file.Path;

/**
 * Enforces native runtime and Core event handling, including indirect subclasses.
 *
 * @since 0.1.0
 */
class HandlerArchitectureTest {
    @Test
    void moaUsesFrameworkHandlersWithoutSubclassesOrProxies() throws Exception {
        var resolver = new PathMatchingResourcePatternResolver();
        var readers = new CachingMetadataReaderFactory(resolver);
        Path productionRoot = Path.of(MoaApplication.class.getProtectionDomain().getCodeSource().getLocation()
                .toURI()).toAbsolutePath().normalize();
        int inspected = 0;
        for (var resource : resolver.getResources("classpath*:com/moaagent/**/*.class")) {
            if (!resource.isFile()
                    || !resource.getFile().toPath().toAbsolutePath().normalize().startsWith(productionRoot)) {
                continue;
            }
            String name = readers.getMetadataReader(resource).getClassMetadata().getClassName();
            Class<?> type = Class.forName(name, false, MoaApplication.class.getClassLoader());
            assertThat(AgentHandler.class.isAssignableFrom(type))
                    .as("%s must not implement or extend AgentHandler; use JiuwenCoreAgentExtHandler directly", name)
                    .isFalse();
            assertThat(EventHandler.class.isAssignableFrom(type))
                    .as("%s must not extend Core EventHandler; use native DeepAgent event handling", name)
                    .isFalse();
            inspected++;
        }
        assertThat(inspected).as("production classes inspected").isPositive();
    }
}
