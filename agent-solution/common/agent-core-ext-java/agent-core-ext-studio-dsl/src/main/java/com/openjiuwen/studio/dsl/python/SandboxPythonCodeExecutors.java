/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.agents.sandbox.registry.ExternalSandboxes;
import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;

import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Installs the built-in sandbox executor from {@code SECURITY_SANDBOX_*} configuration.
 *
 * <p>Auto-installation runs once on the first {@code exec_env=sandbox} resolution; an explicitly
 * registered {@link PythonCodeRunners#setSandboxExecutor(PythonCodeExecutor)} always wins. A
 * configured but invalid server throws at install time instead of degrading silently.</p>
 *
 * @since 2026-10-30
 */
public final class SandboxPythonCodeExecutors {
    private static final Logger LOG = Logger.getLogger(SandboxPythonCodeExecutors.class.getName());
    private static final Object LOCK = new Object();

    private static volatile PythonCodeExecutor installedByUs;
    private static volatile boolean autoInstall = true;
    private static volatile boolean autoInstallAttempted;

    private SandboxPythonCodeExecutors() {
    }

    /**
     * Installs the built-in executor when a sandbox server is configured.
     *
     * @return true when an executor was installed
     */
    public static boolean installFromEnvironment() {
        SandboxSettings settings = SandboxSettings.fromEnvironment();
        if (settings.server().isBlank()) {
            return false;
        }
        install(settings);
        return true;
    }

    /**
     * Installs the built-in executor with explicit settings.
     *
     * @param settings sandbox settings (server must not be blank)
     */
    public static void install(SandboxSettings settings) {
        Objects.requireNonNull(settings, "settings");
        if (settings.server().isBlank()) {
            throw new IllegalArgumentException("sandbox server must not be blank");
        }
        ExternalSandboxes.registerAll();
        SandboxPythonCodeExecutor executor = new SandboxPythonCodeExecutor(settings);
        PythonCodeRunners.setSandboxExecutor(executor);
        installedByUs = executor;
        autoInstallAttempted = true;
        LOG.log(Level.INFO,
                "studio-dsl sandbox executor installed: server={0}, sandboxType={1}, launcherType={2}, "
                        + "scope={3}, timeoutSeconds={4}, idleTtlSeconds={5}",
                new Object[] {
                    settings.server(),
                    settings.sandboxType(),
                    settings.launcherType(),
                    settings.containerScope().value(),
                    settings.timeoutSeconds(),
                    settings.idleTtlSeconds()
                });
    }

    /**
     * isConfigured.
     *
     * @return true when a sandbox server is configured
     */
    public static boolean isConfigured() {
        return !SandboxSettings.fromEnvironment().server().isBlank();
    }

    /**
     * Disables implicit installation (explicit {@link #install(SandboxSettings)} still works).
     */
    public static void disableAutoInstall() {
        synchronized (LOCK) {
            autoInstall = false;
        }
    }

    /**
     * Enables implicit installation.
     */
    public static void enableAutoInstall() {
        synchronized (LOCK) {
            autoInstall = true;
        }
    }

    /**
     * Clears the executor installed by this class and resets auto-install state (tests).
     */
    public static void reset() {
        synchronized (LOCK) {
            PythonCodeExecutor current = PythonCodeRunners.sandboxExecutor();
            if (installedByUs != null && current == installedByUs) {
                PythonCodeRunners.setSandboxExecutor(null);
            }
            installedByUs = null;
            autoInstallAttempted = false;
            autoInstall = true;
        }
    }

    static void autoInstallIfConfigured() {
        if (!autoInstall) {
            return;
        }
        if (PythonCodeRunners.sandboxExecutor() != null) {
            return;
        }
        synchronized (LOCK) {
            if (!autoInstall || autoInstallAttempted || PythonCodeRunners.sandboxExecutor() != null) {
                return;
            }
            SandboxSettings settings = SandboxSettings.fromEnvironment();
            if (!settings.autoInstall()) {
                return;
            }
            autoInstallAttempted = true;
            if (settings.server().isBlank()) {
                return;
            }
            install(settings);
        }
    }
}
