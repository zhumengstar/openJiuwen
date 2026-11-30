/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.sandbox.registry.ExternalSandboxes;
import com.openjiuwen.agents.sandbox.testing.LocalShellConnectorFactory;
import com.openjiuwen.agents.sandbox.testing.Sandboxes;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Tests for the {@code connect} launcher that attaches to already started sandboxes.
 *
 * @since 0.1.3
 */
class ConnectLauncherTest {
    private final ConnectLauncher launcher = new ConnectLauncher();

    @BeforeAll
    static void register() {
        ExternalSandboxes.registerAll();
    }

    @Test
    void launchValidConfigReturnsCompletedFutureWithConfiguredSandbox() {
        CompletableFuture<LaunchedSandbox> launched = launcher.launch(config(Map.of("sandbox_id", "sbx-1")), 30,
                "custom_connect_local-sh_x");

        assertThat(launched).isCompleted();
        assertThat(launched.join().sandboxId()).isEqualTo("sbx-1");
    }

    @Test
    void launchNullIsolationKeyIsAccepted() {
        assertThat(launcher.launch(config(Map.of("sandbox_id", "sbx-1")), 30, null).join().sandboxId())
                .isEqualTo("sbx-1");
    }

    @Test
    void launchSessionIsolationKeyFailsWithHint() {
        CompletableFuture<LaunchedSandbox> launched = launcher.launch(config(Map.of("sandbox_id", "sbx-1")), 30,
                "session_connect_local-sh_default_trace_id");

        assertThat(launched).isCompletedExceptionally();
        assertThat(launched.handle((value, error) -> error.getMessage()).join())
                .contains("does not support SESSION").contains("system or custom");
    }

    @Test
    void launchMissingSandboxIdOrUnknownTypeFails() {
        SandboxLauncherConfig unknown = SandboxLauncherConfig.builder().launcherType("connect").sandboxType("nope")
                .extraParams(Map.of("sandbox_id", "x")).build();

        assertThat(launcher.launch(config(Map.of()), 30, null)).isCompletedExceptionally();
        assertThat(launcher.launch(unknown, 30, null)).isCompletedExceptionally();
    }

    @Test
    void sessionScopedCardThroughSysOperationFailsWithHint() {
        SandboxGatewayConfig config = Sandboxes.customConfig(LocalShellConnectorFactory.SANDBOX_TYPE, "unused",
                Map.of());
        config.setIsolation(SandboxIsolationConfig.builder().containerScope(ContainerScope.SESSION).build());
        SysOperation sysOperation = new SysOperation(SysOperationCard.builder().id("op-session")
                .mode(OperationMode.SANDBOX).gatewayConfig(config).build());

        // Core reports launcher failures as a gateway error (199007) instead of a result object.
        assertThatThrownBy(() -> sysOperation.shell().executeCmd("echo hi", null, 10, null, null))
                .hasMessageContaining("does not support SESSION").hasMessageContaining("system or custom");
    }

    private static SandboxLauncherConfig config(Map<String, Object> extra) {
        return SandboxLauncherConfig.builder().launcherType(ConnectLauncher.LAUNCHER_TYPE)
                .sandboxType(LocalShellConnectorFactory.SANDBOX_TYPE).extraParams(extra).build();
    }
}
