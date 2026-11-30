/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SandboxOperationFactory} isolation card mapping.
 *
 * @since 2026-10-30
 */
class SandboxOperationFactoryTest {
    private static final String SERVER = "http://sandbox:8321";

    @Test
    void customScopeUsesTenantAsCustomId() {
        SysOperationCard card = SandboxOperationFactory.card(settings("", ContainerScope.CUSTOM), "tenant-a");
        SandboxGatewayConfig config = card.getGatewayConfig();

        assertThat(card.getMode()).isEqualTo(OperationMode.SANDBOX);
        assertThat(config.getIsolation().getContainerScope()).isEqualTo(ContainerScope.CUSTOM);
        assertThat(config.getIsolation().getCustomId()).isEqualTo("tenant-a");
        assertThat(config.getIsolation().getPrefix()).isEqualTo("studio_dsl");
        assertThat(config.getLauncherConfig().getLauncherType()).isEqualTo("pre_deploy");
        assertThat(config.getLauncherConfig().getBaseUrl()).isEqualTo(SERVER);
        assertThat(config.getLauncherConfig().getSandboxType()).isEqualTo("aio");
        assertThat(config.getTimeoutSeconds()).isEqualTo(300);
    }

    @Test
    void blankTenantFallsBackToSystem() {
        SysOperationCard card = SandboxOperationFactory.card(settings("", ContainerScope.CUSTOM), "");

        assertThat(card.getGatewayConfig().getIsolation().getContainerScope())
                .isEqualTo(ContainerScope.SYSTEM);
        assertThat(card.getGatewayConfig().getIsolation().getCustomId()).isNull();
    }

    @Test
    void fixedCustomIdOverridesTenant() {
        SysOperationCard card = SandboxOperationFactory.card(settings("fixed", ContainerScope.CUSTOM), "tenant-a");

        assertThat(card.getGatewayConfig().getIsolation().getCustomId()).isEqualTo("fixed");
    }

    @Test
    void identityHonorsFixedCustomIdAndTrimsTenant() {
        assertThat(SandboxOperationFactory.identity(settings("fixed", ContainerScope.CUSTOM), "tenant-a"))
                .isEqualTo("fixed");
        assertThat(SandboxOperationFactory.identity(settings("", ContainerScope.CUSTOM), " tenant-a "))
                .isEqualTo("tenant-a");
        assertThat(SandboxOperationFactory.identity(settings("", ContainerScope.CUSTOM), null)).isEmpty();
    }

    private static SandboxSettings settings(String customId, ContainerScope scope) {
        return SandboxSettings.builder()
                .server(SERVER)
                .containerScope(scope)
                .customId(customId)
                .build();
    }
}
