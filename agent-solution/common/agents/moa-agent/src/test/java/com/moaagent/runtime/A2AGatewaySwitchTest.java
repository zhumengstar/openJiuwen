/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.A2AGatewayAutoConfiguration;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.A2AGatewayProperties;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayCardResolver;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayRemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * a2a-gateway 配置开关（openjiuwen.service.a2a-gateway.enabled=true 激活）：
 * 激活时 RemoteAgentCaller/RemoteAgentCardResolver 槽位被 A2AGateway* 覆盖
 * （A2AGatewayAutoConfiguration @AutoConfiguration(before=A2AAutoConfiguration)
 * + @ConditionalOnMissingBean，早于运行时核心模块的 Default* bean 注册），
 * L1→L2 转发改走网关（base-url + /a2a/{agentName} 拼接 + token/userid header）；
 * 属性缺省时本自动配置不注册任何 bean，维持 remote-agents 直连默认实现。
 *
 * @since 0.1.0
 */
class A2AGatewaySwitchTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AGatewayAutoConfiguration.class));

    @Test
    void gatewayModeReplacesRemoteCallerBeansWhenEnabled() {
        context.withPropertyValues(
                "openjiuwen.service.a2a-gateway.enabled=true",
                "openjiuwen.service.a2a-gateway.base-url=http://a2a-gateway.example.com:8080",
                "openjiuwen.service.a2a-gateway.token=secret-token").run(current -> {
            assertThat(current).hasNotFailed().hasSingleBean(RemoteAgentCaller.class);
            assertThat(current.getBean(RemoteAgentCaller.class))
                    .isInstanceOf(A2AGatewayRemoteAgentCaller.class);
            assertThat(current).hasNotFailed().hasSingleBean(RemoteAgentCardResolver.class);
            assertThat(current.getBean(RemoteAgentCardResolver.class))
                    .isInstanceOf(A2AGatewayCardResolver.class);
        });
    }

    @Test
    void gatewayModeRegistersNothingWhenDisabled() {
        // 缺省 enabled=false：自动配置整体跳过，默认 A2ARemoteAgentClient 槽位不受干扰
        context.run(current -> {
            assertThat(current).hasNotFailed();
            assertThat(current).doesNotHaveBean(RemoteAgentCaller.class);
            assertThat(current).doesNotHaveBean(RemoteAgentCardResolver.class);
        });
    }

    @Test
    void propertiesDefaultToGatewayConvention() {
        A2AGatewayProperties properties = new A2AGatewayProperties();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.getJsonRpcPath()).isEqualTo("/a2a/{agentCard}");
        assertThat(properties.getUseridSourceHeader()).isEqualTo("userid");
        assertThat(properties.getCallTimeoutSeconds()).isEqualTo(300L);
    }
}
