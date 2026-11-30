/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.extensions;

import java.nio.file.Path;
import java.util.Map;

/**
 * Harness-package management surface the gateway's web handlers call.
 *
 * <p>Mirrors the subset of Python's {@code jiuwenswarm.agents.harness.common.auto_harness.service.AutoHarnessService}
 * that the gateway invokes. Concrete implementation lives in the {@code jiuwenswarm-agents} module. Streaming
 * methods ({@code activate_only}/{@code implement_only}/{@code run}/{@code update_agent_instance} and the scheduler
 * methods) are not surfaced — those are only called from the server module.
 *
 * <p>Construction in Python is {@code AutoHarnessService(rail=None, agent=None)}; the gateway always passes both
 * positionally as {@code (rail, agent)}. The Java side mirrors this with a two-argument factory.
 *
 * @since 0.2.0
 */
public interface AutoHarnessService {

    /**
     * Construct a service bound to the given rail and agent.
     *
     * @param rail rail (opaque — the gateway treats it as {@code Any})
     * @param agent agent (opaque, nullable)
     * @return a new service
     * @since 0.2.0
     */
    AutoHarnessService create(Object rail, Object agent);

    /**
     * Scan the runtime for installed rail extensions.
     *
     * @return a map of extension-id → extension-info
     * @since 0.2.0
     */
    Map<String, Object> scanRuntimeExtensions();

    /**
     * Persist the packages snapshot.
     *
     * <p>Mirrors Python {@code @staticmethod save_packages(data)}. The gateway calls it on an instance, which is valid
     * in Python; Java surfaces it as a static method on the interface via {@code static}.
     *
     * @param data packages snapshot
     * @since 0.2.0
     */
    static void savePackages(Map<String, Object> data) {
        throw new UnsupportedOperationException("AutoHarnessService.savePackages not yet implemented");
    }

    /**
     * Delete a package by id.
     *
     * @param packageId package id
     * @return result map
     * @since 0.2.0
     */
    Map<String, Object> deletePackage(String packageId);

    /**
     * Export a package to a zip file.
     *
     * @param packageId package id
     * @return path to the exported zip (the gateway reads {@link Path#toFile()} bytes and {@link Path#getFileName()})
     * @since 0.2.0
     */
    Path exportPackage(String packageId);

    /**
     * Import a package from a zip file.
     *
     * @param zipPath path to the uploaded zip
     * @return result map
     * @since 0.2.0
     */
    Map<String, Object> importPackage(Path zipPath);
}
