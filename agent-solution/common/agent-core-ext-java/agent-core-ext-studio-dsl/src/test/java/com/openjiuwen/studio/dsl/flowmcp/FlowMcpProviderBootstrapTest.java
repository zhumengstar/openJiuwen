/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.mcp.McpClientFactory;
import com.openjiuwen.core.foundation.tool.mcp.McpClientProvider;

import io.modelcontextprotocol.json.McpJsonDefaults;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Guard for #443: inside a Spring Boot fat jar, core 0.1.17 graph nodes run on
 * {@code ForkJoinPool.commonPool()} whose JDK 21 worker threads carry the system class
 * loader as TCCL — that loader cannot see the nested {@code agent-core-java} jar's
 * {@code META-INF/services}, so {@link McpClientFactory}'s static ServiceLoader scan
 * freezes an empty registry and {@code create} throws
 * {@code Unsupported mcp type: streamable_http}. {@link FlowMcpEngine#ensureMcpProvider}
 * must recover under exactly that condition.
 *
 * @since 0.1.3
 */
class FlowMcpProviderBootstrapTest {
    @Test
    void providerRecoveredWhenRegistryFrozenEmptyAndTcclBlind() throws Exception {
        Map<String, McpClientProvider> registry = registry();
        Map<String, McpClientProvider> snapshot = new LinkedHashMap<>(registry);
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        // "blind" loader that cannot see any META-INF/services — models the system class
        // loader inside a fat jar (nested jars are invisible to it).
        ClassLoader blind = new URLClassLoader(new URL[0], null);
        try {
            registry.clear(); // frozen-empty registry as after a bad static init
            Thread.currentThread().setContextClassLoader(blind);

            FlowMcpEngine.ensureMcpProvider("streamable_http");
            assertThat(McpClientFactory.hasProvider("streamable_http"))
                    .as("explicit register fallback must recover the frozen registry")
                    .isTrue();
            assertThat(Thread.currentThread().getContextClassLoader())
                    .as("TCCL restored after bootstrap")
                    .isSameAs(blind);
        } finally {
            Thread.currentThread().setContextClassLoader(originalTccl);
            registry.clear();
            registry.putAll(snapshot);
        }
    }

    @Test
    void sseProviderRecoveredUnderModuleClassLoader() throws Exception {
        Map<String, McpClientProvider> registry = registry();
        Map<String, McpClientProvider> snapshot = new LinkedHashMap<>(registry);
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader moduleLoader = FlowMcpEngine.class.getClassLoader();
        try {
            registry.clear();
            Thread.currentThread().setContextClassLoader(moduleLoader);

            FlowMcpEngine.ensureMcpProvider("sse");

            assertThat(McpClientFactory.hasProvider("sse"))
                    .as("sse recovered via the built-in provider fallback")
                    .isTrue();
            assertThat(Thread.currentThread().getContextClassLoader())
                    .as("TCCL restored after bootstrap")
                    .isSameAs(moduleLoader);
        } finally {
            Thread.currentThread().setContextClassLoader(originalTccl);
            registry.clear();
            registry.putAll(snapshot);
        }
    }

    @Test
    void unknownTypeIsLeftToFactoryUnsupportedHandling() {
        // no built-in provider for an unknown type — ensureMcpProvider must not throw; the
        // factory create() path stays the single place mapping to NODE_CONFIG_INVALID.
        FlowMcpEngine.ensureMcpProvider("carrier_pigeon");
        assertThat(McpClientFactory.hasProvider("carrier_pigeon")).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, McpClientProvider> registry() throws Exception {
        Field field = McpClientFactory.class.getDeclaredField("REGISTRY");
        field.setAccessible(true);
        return (Map<String, McpClientProvider>) field.get(null);
    }

    @Test
    void sdkJsonDefaultsPrimedUnderModuleClassLoader() throws Exception {
        // #443 后续：MCP SDK 自身的 McpServiceLoader 首次在 commonPool 线程（盲 TCCL）查找
        // supplier 会抛 ServiceConfigurationError（"No McpJsonMapperSupplier available…"），
        // 节点到不了 tools/call。ensureMcpProvider 须在模块类加载器下预热并缓存。
        Object mapperLoader = jsonDefaultsLoader("mcpMapperServiceLoader");
        Object validatorLoader = jsonDefaultsLoader("mcpValidatorServiceLoader");
        List<Object> mapperState = saveLoaderState(mapperLoader);
        List<Object> validatorState = saveLoaderState(validatorLoader);
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader blind = new URLClassLoader(new URL[0], null);
        try {
            clearLoaderState(mapperLoader);
            clearLoaderState(validatorLoader);
            Thread.currentThread().setContextClassLoader(blind);

            FlowMcpEngine.ensureMcpProvider("sse");

            // 仍在盲 TCCL 线程上：缓存命中，不再依赖 TCCL 可见性
            assertThat(McpJsonDefaults.getMapper()).isNotNull();
            assertThat(McpJsonDefaults.getSchemaValidator()).isNotNull();
        } finally {
            Thread.currentThread().setContextClassLoader(originalTccl);
            restoreLoaderState(mapperLoader, mapperState);
            restoreLoaderState(validatorLoader, validatorState);
        }
    }

    private static Object jsonDefaultsLoader(String fieldName) throws Exception {
        Field field = McpJsonDefaults.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(null);
    }

    private static List<Object> saveLoaderState(Object loader) throws Exception {
        return Arrays.asList(loaderField(loader, "supplier").get(loader),
                loaderField(loader, "supplierResult").get(loader));
    }

    private static void clearLoaderState(Object loader) throws Exception {
        loaderField(loader, "supplier").set(loader, null);
        loaderField(loader, "supplierResult").set(loader, null);
    }

    private static void restoreLoaderState(Object loader, List<Object> state) throws Exception {
        loaderField(loader, "supplier").set(loader, state.get(0));
        loaderField(loader, "supplierResult").set(loader, state.get(1));
    }

    private static Field loaderField(Object loader, String name) throws Exception {
        Field field = loader.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
