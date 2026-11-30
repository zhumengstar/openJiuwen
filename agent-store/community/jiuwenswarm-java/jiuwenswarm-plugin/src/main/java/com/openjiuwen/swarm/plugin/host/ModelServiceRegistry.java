/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.swarm.plugin.spi.ModelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;

/**
 * Process-singleton holder for the active {@link ModelService}.
 *
 * <p>The Cordis plugin host installs a {@link ModelService} implementation
 * at startup and tears it down at shutdown. Code paths that cannot be
 * constructor-injected (notably the static
 * {@code SwarmAgentFactory.buildModel} method) read the service through
 * this registry.
 *
 * <p>When no host is installed the registry returns an empty Optional;
 * callers fall back to the historical static registration path
 * (plan §4.6 compatibility fallback). This keeps the static call site
 * working in tests and in environments that haven't yet wired up the
 * plugin host.
 *
 * @since 0.2.5
 */
public final class ModelServiceRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(ModelServiceRegistry.class);

    private static volatile ModelService current;

    private ModelServiceRegistry() {
    }

    /**
     * Install the active {@link ModelService}. Replaces any prior
     * instance. Thread-safe; intended to be called exactly once per JVM
     * lifetime by {@link PluginHost#start}.
     */
    public static void install(ModelService service) {
        Objects.requireNonNull(service, "service");
        ModelService previous = current;
        current = service;
        if (previous != null && previous != service) {
            LOG.warn("Replacing an existing ModelService; check that the previous PluginHost.stop() was called");
        }
    }

    /**
     * Clear the active {@link ModelService}. Called by
     * {@link PluginHost#stop}; no-op when nothing is installed.
     */
    public static void clear() {
        current = null;
    }

    /**
     * Returns the installed service wrapped in an {@link Optional}, or
     * empty when no host has been started.
     */
    public static Optional<ModelService> current() {
        return Optional.ofNullable(current);
    }

    /**
     * Returns the installed service or {@code null}. Useful for the
     * static {@code SwarmAgentFactory.buildModel} fallback path.
     */
    public static ModelService currentOrNull() {
        return current;
    }
}