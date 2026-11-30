/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.sandbox.launcher.ConnectLauncher;
import com.openjiuwen.agents.sandbox.provider.ConnectorCodeProvider;
import com.openjiuwen.agents.sandbox.provider.ConnectorFsProvider;
import com.openjiuwen.agents.sandbox.provider.ConnectorShellProvider;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;
import com.openjiuwen.agents.sandbox.testing.LocalShellConnectorFactory;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

/**
 * Tests for ServiceLoader discovery and registration of external sandbox types.
 *
 * @since 0.1.3
 */
class ExternalSandboxesTest {
    private static final String TEMP_TYPE = "registry-test";

    private static final String LOCAL = LocalShellConnectorFactory.SANDBOX_TYPE;

    @AfterEach
    void tearDown() {
        ExternalSandboxes.unregister(TEMP_TYPE);
        SandboxRegistry.unregisterProvider("foreign", "shell");
    }

    @Test
    void registerAllServiceLoaderRegistersLauncherAndProviders() {
        Set<String> types = ExternalSandboxes.registerAll();

        assertThat(types).contains(LocalShellConnectorFactory.SANDBOX_TYPE);
        assertThat(SandboxRegistry.getLauncherCls(ConnectLauncher.LAUNCHER_TYPE)).isEqualTo(ConnectLauncher.class);
        assertThat(SandboxRegistry.getProviderCls(LOCAL, "shell")).isEqualTo(ConnectorShellProvider.class);
        assertThat(SandboxRegistry.getProviderCls(LOCAL, "fs")).isEqualTo(ConnectorFsProvider.class);
        assertThat(SandboxRegistry.getProviderCls(LOCAL, "code")).isEqualTo(ConnectorCodeProvider.class);
    }

    @Test
    void registerAllCalledTwiceIsIdempotent() {
        Set<String> first = ExternalSandboxes.registerAll();
        Set<String> second = ExternalSandboxes.registerAll();

        assertThat(second).isEqualTo(first);
    }

    @Test
    void registerInvalidOrReservedTypeIsRejected() {
        assertThatThrownBy(() -> ExternalSandboxes.register(factory("Bad_Type")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[a-z0-9-]");
        assertThatThrownBy(() -> ExternalSandboxes.register(factory("jiuwenbox")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("built into");
        assertThat(ConnectorFactoryRegistry.find("Bad_Type")).isEmpty();
    }

    @Test
    void registerDifferentFactoryForSameTypeIsRejected() {
        ExternalSandboxes.register(factory(TEMP_TYPE));

        assertThatThrownBy(() -> ExternalSandboxes.register(new SandboxConnectorFactory() {
            @Override
            public String sandboxType() {
                return TEMP_TYPE;
            }

            @Override
            public SandboxConnector create(ConnectSpec spec) {
                return null;
            }
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("already registered");
    }

    @Test
    void registerTypeOwnedByForeignProviderIsRejected() {
        SandboxRegistry.registerProvider("foreign", "shell", String.class);

        assertThatThrownBy(() -> ExternalSandboxes.register(factory("foreign")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already has a shell provider");
    }

    private static SandboxConnectorFactory factory(String type) {
        return new SandboxConnectorFactory() {
            @Override
            public String sandboxType() {
                return type;
            }

            @Override
            public SandboxConnector create(ConnectSpec spec) {
                return new LocalShellConnectorFactory.LocalShellConnector();
            }
        };
    }
}
