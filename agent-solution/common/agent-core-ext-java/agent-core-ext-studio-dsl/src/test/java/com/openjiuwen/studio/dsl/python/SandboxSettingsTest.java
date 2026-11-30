/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.sysop.config.ContainerScope;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SandboxSettings} environment/property parsing and validation.
 *
 * @since 2026-10-30
 */
class SandboxSettingsTest {
    private static final String ENV_SERVER = "SECURITY_SANDBOX_SERVER";

    @Test
    void defaultsApplyWhenOnlyServerConfigured() {
        SandboxSettings settings = SandboxSettings.from(
                key -> ENV_SERVER.equals(key) ? "http://sandbox:8321" : "",
                key -> "");

        assertThat(settings.server()).isEqualTo("http://sandbox:8321");
        assertThat(settings.sandboxType()).isEqualTo("aio");
        assertThat(settings.launcherType()).isEqualTo("pre_deploy");
        assertThat(settings.containerScope()).isEqualTo(ContainerScope.CUSTOM);
        assertThat(settings.prefix()).isEqualTo("studio_dsl");
        assertThat(settings.timeoutSeconds()).isEqualTo(300);
        assertThat(settings.idleTtlSeconds()).isEqualTo(600);
    }

    @Test
    void environmentWinsOverProperty() {
        SandboxSettings settings = SandboxSettings.from(
                key -> ENV_SERVER.equals(key) ? "http://env:1" : "",
                key -> "studio.dsl.sandbox.server".equals(key) ? "http://prop:2" : "");

        assertThat(settings.server()).isEqualTo("http://env:1");
    }

    @Test
    void sessionScopeIsRejected() {
        assertThatThrownBy(() -> SandboxSettings.from(
                key -> "SECURITY_SANDBOX_SCOPE".equals(key) ? "session" : "",
                key -> ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("session");
    }

    @Test
    void invalidServerSchemeIsRejected() {
        assertThatThrownBy(() -> SandboxSettings.builder().server("ftp://sandbox").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http");
    }

    @Test
    void invalidJsonIsRejected() {
        assertThatThrownBy(() -> SandboxSettings.from(
                key -> "STUDIO_DSL_SANDBOX_EXTRA_PARAMS".equals(key) ? "[1,2]" : "",
                key -> ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("STUDIO_DSL_SANDBOX_EXTRA_PARAMS");
    }

    @Test
    void customIdAndJsonMapsParse() {
        SandboxSettings settings = SandboxSettings.from(
                key -> switch (key) {
                    case ENV_SERVER -> "https://sandbox:8321";
                    case "STUDIO_DSL_SANDBOX_CUSTOM_ID" -> "tenant-fixed";
                    case "STUDIO_DSL_SANDBOX_EXTRA_PARAMS" -> "{\"sandbox_id\":\"sb-1\"}";
                    case "STUDIO_DSL_SANDBOX_AUTH_HEADERS" -> "{\"X-Token\":\"t\"}";
                    default -> "";
                },
                key -> "");

        assertThat(settings.customId()).isEqualTo("tenant-fixed");
        assertThat(settings.extraParams()).containsEntry("sandbox_id", "sb-1");
        assertThat(settings.authHeaders()).containsEntry("X-Token", "t");
    }

    @Test
    void nonPositiveTimeoutIsRejected() {
        assertThatThrownBy(() -> SandboxSettings.builder().timeoutSeconds(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeoutSeconds");
    }

    @Test
    void autoInstallDefaultsTrueAndParsesFalse() {
        assertThat(SandboxSettings.builder().build().autoInstall()).isTrue();

        SandboxSettings disabled = SandboxSettings.from(
                key -> "STUDIO_DSL_SANDBOX_AUTO".equals(key) ? "false" : "",
                key -> "");
        assertThat(disabled.autoInstall()).isFalse();
    }
}
