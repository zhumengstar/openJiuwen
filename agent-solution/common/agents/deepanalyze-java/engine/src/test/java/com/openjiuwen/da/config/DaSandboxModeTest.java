/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.tools.DaWorkspaceRouting;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 沙箱开关与地址到执行去处的对应：先看开关，开关打开再看第一个沙箱服务有没有地址。
 */
class DaSandboxModeTest {
    @Test
    void switchOffMeansLocalWhateverTheUrl() {
        assertThat(DaEngineConfiguration.sandboxMode(null)).isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaEngineConfiguration.sandboxMode(properties(false, "http://box:8321")))
                .isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaEngineConfiguration.sandboxMode(properties(false, null)))
                .isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
    }

    @Test
    void switchOnNeedsAnAddress() {
        assertThat(DaEngineConfiguration.sandboxMode(properties(true, "http://box:8321")))
                .isEqualTo(DaWorkspaceRouting.Mode.SANDBOX);
        assertThat(DaEngineConfiguration.sandboxMode(properties(true, "")))
                .isEqualTo(DaWorkspaceRouting.Mode.NOT_CONFIGURED);
        AgentCoreExternalProperties noServer = new AgentCoreExternalProperties();
        noServer.getSandbox().setEnabled(true);
        noServer.getSandbox().setServers(List.of());
        assertThat(DaEngineConfiguration.sandboxMode(noServer)).isEqualTo(DaWorkspaceRouting.Mode.NOT_CONFIGURED);
    }

    @Test
    void sandboxClientFactoryOnlyValidatesWhenAnAddressIsSet() {
        // 开关打开没配地址：不能在装配期就抛（运行时的工厂会校验地址、让引擎起不来），调用时才报未配置
        var unconfigured = DaEngineConfiguration.sandboxClientFactory(properties(true, ""), null);
        org.assertj.core.api.Assertions.assertThatThrownBy(unconfigured::create)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("JIUWENBOX_URL");
        assertThat(DaEngineConfiguration.sandboxClientFactory(properties(false, null), null))
                .isInstanceOf(DaEngineConfiguration.UnconfiguredSandboxClientFactory.class);
        AgentCoreExternalProperties configured = properties(true, "http://box:8321");
        configured.getSandbox().getServers().get(0).setServerId("jiuwenbox");
        configured.getSandbox().getServers().get(0).setSandboxType("jiuwenbox");
        assertThat(DaEngineConfiguration.sandboxClientFactory(configured, null)).isInstanceOf(
                com.openjiuwen.service.adapters.agentcore.external.DefaultAgentCoreSandboxClientFactory.class);
    }

    private static AgentCoreExternalProperties properties(final boolean isEnabled, final String url) {
        AgentCoreExternalProperties properties = new AgentCoreExternalProperties();
        AgentCoreExternalProperties.SandboxServer server = new AgentCoreExternalProperties.SandboxServer();
        server.setServiceUrl(url);
        properties.getSandbox().setEnabled(isEnabled);
        properties.getSandbox().setServers(List.of(server));
        return properties;
    }
}
