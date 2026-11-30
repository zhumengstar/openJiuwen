/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.launcher;

import com.openjiuwen.agents.sandbox.registry.ConnectorFactoryRegistry;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxStatus;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;

import java.util.concurrent.CompletableFuture;

/**
 * Launcher that only connects to an already-running sandbox; it never creates, pauses, resumes or deletes one.
 *
 * <p>Core instantiates launchers reflectively on every call, so this class is stateless. {@link #launch} performs
 * no network call and always returns an already completed future, which keeps repeated or concurrent first
 * calls side-effect free. Real sandbox state is checked by the connector when it is used.</p>
 *
 * @since 0.1.3
 */
public final class ConnectLauncher extends SandboxLauncher {
    /** Launcher type under which this class is registered. */
    public static final String LAUNCHER_TYPE = "connect";

    private static final String SESSION_KEY_PREFIX = "session_";

    @Override
    public CompletableFuture<LaunchedSandbox> launch(SandboxLauncherConfig config, int timeoutSeconds,
            String isolationKey) {
        try {
            return CompletableFuture.completedFuture(connect(config, timeoutSeconds, isolationKey));
        } catch (SandboxConnectorException | IllegalArgumentException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Override
    public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
        return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
    }

    private static LaunchedSandbox connect(SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
        if (config == null) {
            throw new IllegalArgumentException("launcher_type=connect requires launcher_config");
        }
        if (isolationKey != null && isolationKey.startsWith(SESSION_KEY_PREFIX)) {
            throw new IllegalArgumentException("launcher_type=connect does not support SESSION isolation "
                    + "(isolation key " + isolationKey + "); set isolation.container_scope to system or custom "
                    + "and give the sandbox in launcher_config.extra_params.sandbox_id");
        }
        ConnectSpec spec = ConnectSpec.fromLauncher(config, timeoutSeconds);
        if (spec.sandboxId().isBlank()) {
            throw new IllegalArgumentException("launcher_type=connect requires launcher_config.extra_params."
                    + ConnectSpec.SANDBOX_ID);
        }
        SandboxConnectorFactory factory = ConnectorFactoryRegistry.require(config.getSandboxType());
        factory.validate(spec);
        return new LaunchedSandbox(factory.baseUrl(spec), spec.sandboxId());
    }
}
