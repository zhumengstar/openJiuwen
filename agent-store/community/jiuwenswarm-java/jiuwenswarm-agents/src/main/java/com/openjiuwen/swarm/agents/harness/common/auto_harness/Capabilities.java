/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Capability registry for auto-harness scenario extensions.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.capabilities}.
 *
 * <p>Keeps scenario capabilities out of the core service — scenarios register
 * themselves at startup and the core service dispatches by name.
 */
public final class Capabilities {

    private static final Logger LOG = LoggerFactory.getLogger(Capabilities.class);

    private Capabilities() {
    }

    /**
     * Scenario extension interface for auto-harness capabilities.
     */
    @FunctionalInterface
    public interface AutoHarnessCapability {

        /**
         * Handle an action for this capability.
         *
         * @param action action name
         * @param params action parameters
         * @param model  optional model reference (may be {@code null})
         * @return result map
         */
        Map<String, Object> handle(String action, Map<String, Object> params, Object model);
    }

    /**
     * Registry that keeps scenario capabilities out of the core service.
     */
    public static final class AutoHarnessCapabilityRegistry {

        private final Map<String, AutoHarnessCapability> capabilities = new ConcurrentHashMap<>();

        public void register(String name, AutoHarnessCapability capability) {
            capabilities.put(name, capability);
        }

        public Map<String, Object> handle(String name, String action,
                                          Map<String, Object> params, Object model) {
            AutoHarnessCapability capability = capabilities.get(name);
            if (capability == null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "未知 auto-harness 能力: " + name);
                return err;
            }
            return capability.handle(action, params, model);
        }
    }

    /**
     * Create built-in auto-harness capabilities.
     *
     * <p>Risk decision 9: issue_fix sub-service is stubbed until agent-core-java
     * interfaces are confirmed. The registry is created and ready, but the
     * issue_fix service is wired as a TODO stub.
     *
     * @param dataDir          data directory
     * @param taskStore         task store
     * @param harnessService    harness service (for reverse calls)
     * @param baseConfigGetter  base config getter
     * @param defaultRepoUrl    default repo URL
     * @return registry with built-in capabilities registered
     */
    public static AutoHarnessCapabilityRegistry createDefaultCapabilityRegistry(
            Path dataDir, TaskStore taskStore, Object harnessService,
            java.util.function.Supplier<Object> baseConfigGetter, String defaultRepoUrl) {
        AutoHarnessCapabilityRegistry registry = new AutoHarnessCapabilityRegistry();

        // TODO: Wire issue_fix.IssueFixService once agent-core-java interfaces
        // are confirmed (risk decision 9). The Python creates IssueStateStore,
        // IssueMatrixStore, registers run-log extensions, and IssueFixService.
        // For now, register a stub capability.
        AutoHarnessCapability stub = (action, params, model) -> {
            LOG.warn("[AutoHarness] issue_fix capability stubbed: action={}", action);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("error", "issue_fix capability not yet wired (risk decision 9)");
            return result;
        };
        registry.register("issue", stub);

        return registry;
    }
}
