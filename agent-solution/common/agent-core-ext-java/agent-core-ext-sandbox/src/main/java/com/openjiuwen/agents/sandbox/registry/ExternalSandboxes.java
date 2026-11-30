/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.registry;

import com.openjiuwen.agents.sandbox.launcher.ConnectLauncher;
import com.openjiuwen.agents.sandbox.provider.ConnectorCodeProvider;
import com.openjiuwen.agents.sandbox.provider.ConnectorFsProvider;
import com.openjiuwen.agents.sandbox.provider.ConnectorShellProvider;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Registers connector factories into the core {@link SandboxRegistry}.
 *
 * <p>Registration adds the {@code connect} launcher once and, for each sandbox type, the three generic
 * providers. It never overrides core built-in registrations, is idempotent and safe to call concurrently.
 * JSON or YAML driven agent configuration does not call it, so applications call {@link #registerAll()} at
 * start-up.</p>
 *
 * @since 0.1.3
 */
public final class ExternalSandboxes {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExternalSandboxes.class);

    private static final Pattern SANDBOX_TYPE = Pattern.compile("[a-z0-9-]{1,64}");

    private static final int MAX_BROKEN_ENTRIES = 64;

    private static final Set<String> RESERVED_TYPES = Set.of("aio", "jiuwenbox");

    private static final Map<String, Class<?>> PROVIDERS = Map.of(
            "shell", ConnectorShellProvider.class,
            "fs", ConnectorFsProvider.class,
            "code", ConnectorCodeProvider.class);

    private ExternalSandboxes() {
    }

    /**
     * Discovers connector factories through {@link ServiceLoader} and registers them. A factory that fails to
     * load is logged and skipped.
     *
     * @return all sandbox types registered so far
     */
    public static synchronized Set<String> registerAll() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        Iterator<SandboxConnectorFactory> factories = ServiceLoader.load(SandboxConnectorFactory.class,
                loader == null ? ExternalSandboxes.class.getClassLoader() : loader).iterator();
        while (hasNextFactory(factories)) {
            try {
                register(factories.next());
            } catch (ServiceConfigurationError ex) {
                LOGGER.warn("Skipping sandbox connector factory that failed to load: {}", ex.getMessage());
            }
        }
        return ConnectorFactoryRegistry.types();
    }

    /**
     * Registers one factory.
     *
     * @param factory connector factory
     * @throws IllegalArgumentException when the sandbox type is invalid or reserved by core
     * @throws IllegalStateException when the type is already served by another factory or provider
     */
    public static synchronized void register(SandboxConnectorFactory factory) {
        Objects.requireNonNull(factory, "factory");
        String sandboxType = validateType(factory.sandboxType());
        SandboxConnectorFactory existing = ConnectorFactoryRegistry.find(sandboxType).orElse(null);
        if (existing != null) {
            if (existing == factory || existing.getClass().equals(factory.getClass())) {
                return;
            }
            throw new IllegalStateException("sandbox_type '" + sandboxType + "' is already registered by "
                    + existing.getClass().getName());
        }
        ensureProvidersFree(sandboxType);
        SandboxRegistry.registerLauncher(ConnectLauncher.LAUNCHER_TYPE, ConnectLauncher.class);
        PROVIDERS.forEach((operation, providerClass) ->
                SandboxRegistry.registerProvider(sandboxType, operation, providerClass));
        ConnectorFactoryRegistry.put(factory);
    }

    static synchronized void unregister(String sandboxType) {
        if (ConnectorFactoryRegistry.find(sandboxType).isEmpty()) {
            return;
        }
        PROVIDERS.keySet().forEach(operation -> SandboxRegistry.unregisterProvider(sandboxType, operation));
        ConnectorFactoryRegistry.remove(sandboxType);
        ConnectorPool.closeType(sandboxType);
    }

    private static boolean hasNextFactory(Iterator<SandboxConnectorFactory> factories) {
        for (int attempt = 0; attempt < MAX_BROKEN_ENTRIES; attempt++) {
            try {
                return factories.hasNext();
            } catch (ServiceConfigurationError ex) {
                LOGGER.warn("Skipping sandbox connector factory entry: {}", ex.getMessage());
            }
        }
        return false;
    }

    private static String validateType(String sandboxType) {
        if (sandboxType == null || !SANDBOX_TYPE.matcher(sandboxType).matches()) {
            throw new IllegalArgumentException("invalid sandbox_type '" + sandboxType
                    + "': only [a-z0-9-] is allowed because isolation keys use '_' as separator");
        }
        if (RESERVED_TYPES.contains(sandboxType)) {
            throw new IllegalArgumentException("sandbox_type '" + sandboxType + "' is built into agent-core-java");
        }
        return sandboxType;
    }

    private static void ensureProvidersFree(String sandboxType) {
        PROVIDERS.forEach((operation, providerClass) -> {
            Class<?> registered = SandboxRegistry.getProviderCls(sandboxType, operation);
            if (registered != null && !registered.equals(providerClass)) {
                throw new IllegalStateException("sandbox_type '" + sandboxType + "' already has a " + operation
                        + " provider: " + registered.getName());
            }
        });
    }
}
