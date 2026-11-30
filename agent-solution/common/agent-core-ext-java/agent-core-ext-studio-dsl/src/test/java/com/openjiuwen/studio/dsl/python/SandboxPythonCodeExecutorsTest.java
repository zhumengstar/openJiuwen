/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SandboxPythonCodeExecutors} installation and auto-install behavior.
 *
 * @since 2026-10-30
 */
class SandboxPythonCodeExecutorsTest {
    private static final String PROP_SERVER = "studio.dsl.sandbox.server";

    @BeforeEach
    void resetState() {
        clearState();
        SandboxPythonCodeExecutors.enableAutoInstall();
    }

    @AfterEach
    void clearState() {
        SandboxPythonCodeExecutors.reset();
        PythonCodeRunners.setSandboxExecutor(null);
        System.clearProperty(PROP_SERVER);
        System.clearProperty("studio.dsl.sandbox.auto");
        System.clearProperty("studio.dsl.sandbox.strict");
        System.clearProperty("studio.dsl.allow-local-code-exec");
    }

    @Test
    void installFromEnvironmentWithoutServerReturnsFalse() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");

        assertThat(SandboxPythonCodeExecutors.isConfigured()).isFalse();
        assertThat(SandboxPythonCodeExecutors.installFromEnvironment()).isFalse();
    }

    @Test
    void installFromEnvironmentInstallsExecutor() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");
        System.setProperty(PROP_SERVER, "http://sandbox:8321");

        assertThat(SandboxPythonCodeExecutors.isConfigured()).isTrue();
        assertThat(SandboxPythonCodeExecutors.installFromEnvironment()).isTrue();
        assertThat(PythonCodeRunners.resolve("sandbox", "subprocess", null))
                .isInstanceOf(SandboxPythonCodeExecutor.class);
    }

    @Test
    void explicitExecutorWinsOverAutoInstall() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");
        System.setProperty(PROP_SERVER, "http://sandbox:8321");
        PythonCodeExecutor marker = request -> null;
        PythonCodeRunners.setSandboxExecutor(marker);

        assertThat(PythonCodeRunners.resolve("sandbox", "subprocess", null)).isSameAs(marker);
    }

    @Test
    void disabledAutoInstallKeepsFailClosed() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");
        System.setProperty(PROP_SERVER, "http://sandbox:8321");
        SandboxPythonCodeExecutors.disableAutoInstall();

        assertThatThrownBy(() -> PythonCodeRunners.resolve("sandbox", "subprocess", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SECURITY_SANDBOX_SERVER");
    }

    @Test
    void autoFlagOffDisablesImplicitInstallButNotExplicitInstall() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");
        System.setProperty(PROP_SERVER, "http://sandbox:8321");
        System.setProperty("studio.dsl.sandbox.auto", "false");

        assertThatThrownBy(() -> PythonCodeRunners.resolve("sandbox", "subprocess", null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(SandboxPythonCodeExecutors.installFromEnvironment()).isTrue();
    }

    @Test
    void resetClearsInstalledExecutor() {
        Assumptions.assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would enable auto install");
        System.setProperty(PROP_SERVER, "http://sandbox:8321");
        SandboxPythonCodeExecutors.installFromEnvironment();

        SandboxPythonCodeExecutors.reset();

        assertThat(PythonCodeRunners.sandboxExecutor()).isNull();
    }
}
