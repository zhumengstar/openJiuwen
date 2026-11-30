/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.controller.handoff.ControllerHandoffAgentHandler;
import com.openjiuwen.service.adapters.versatile.controller.handoff.ForwardContextIdRemoteAgentCaller;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayCardResolver;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayRemoteAgentCaller;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.AgentServiceAutoConfiguration;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Field;

/**
 * A2AGatewayAutoConfiguration 条件装配与槽位竞争验收：enabled=true 装配网关
 * caller/resolver 并抢占 {@code RemoteAgentCaller} 槽位（runtime 默认
 * {@code A2ARemoteAgentClient} 退让）；{@code forward.context-id-prefix-target=true}
 * 时网关 caller 被 {@link ForwardContextIdRemoteAgentCaller} 装饰而非裸注册，
 * 且装饰先于 handoff 自动配置注册（同为 before A2AAutoConfiguration 的
 * {@code @ConditionalOnMissingBean} 顺序敏感槽位，顺序由本测试锁定）。
 *
 * @since 0.1.0
 */
class A2AGatewayAutoConfigurationTest {
    private static final String[] GATEWAY_PROPERTIES = {
            "openjiuwen.service.a2a-gateway.enabled=true",
            "openjiuwen.service.a2a-gateway.base-url=http://127.0.0.1:18084",
            "openjiuwen.service.a2a-gateway.token=test"
    };

    private static final String[] HANDOFF_ENABLED_PROPERTIES = {
            "openjiuwen.service.agent-id=agent_card_l1",
            "openjiuwen.service.versatile.url-template=http://127.0.0.1:1/conversations/{conversation_id}",
            "openjiuwen.service.versatile.handoff.enabled=true",
            "openjiuwen.service.versatile.handoff.classify.field-path=/data/node_name",
            "openjiuwen.service.versatile.handoff.classify.field-value=意图返回",
            "openjiuwen.service.versatile.handoff.fields.intent-id=/data/summary"
    };

    private final ApplicationContextRunner gatewayRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AGatewayAutoConfiguration.class));

    private final ApplicationContextRunner fullRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AgentServiceAutoConfiguration.class,
                    A2AAutoConfiguration.class,
                    ControllerHandoffHandlerAutoConfiguration.class,
                    A2AGatewayAutoConfiguration.class));

    @Test
    void gatewayEnabledRegistersGatewayCallerAndResolver() {
        gatewayRunner.withPropertyValues(GATEWAY_PROPERTIES)
                .run(context -> {
                    assertThat(context).hasSingleBean(A2AGatewayRemoteAgentCaller.class);
                    assertThat(context).hasSingleBean(A2AGatewayCardResolver.class);
                    assertThat(context).hasSingleBean(RemoteAgentCaller.class);
                    assertThat(context).hasSingleBean(RemoteAgentCardResolver.class);
                });
    }

    @Test
    void gatewayDisabledByDefaultRegistersNoGatewayBeans() {
        gatewayRunner.run(context -> {
            assertThat(context).doesNotHaveBean(A2AGatewayRemoteAgentCaller.class);
            assertThat(context).doesNotHaveBean(A2AGatewayCardResolver.class);
            assertThat(context).doesNotHaveBean(RemoteAgentCaller.class);
        });
    }

    @Test
    void prefixTargetDecoratesGatewayCaller() {
        gatewayRunner.withPropertyValues(GATEWAY_PROPERTIES)
                .withPropertyValues(
                        "openjiuwen.service.versatile.handoff.forward.context-id-prefix-target=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(RemoteAgentCaller.class);
                    RemoteAgentCaller caller = context.getBean(RemoteAgentCaller.class);
                    assertThat(caller).isInstanceOf(ForwardContextIdRemoteAgentCaller.class);
                    assertThat(delegateOf(caller)).isInstanceOf(A2AGatewayRemoteAgentCaller.class);
                });
    }

    @Test
    void gatewayCallerBeatsHandoffAndRuntimeDefaultsWhenBothEnabled() {
        fullRunner.withPropertyValues(HANDOFF_ENABLED_PROPERTIES)
                .withPropertyValues(GATEWAY_PROPERTIES)
                .withPropertyValues(
                        "openjiuwen.service.versatile.handoff.forward.context-id-prefix-target=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ControllerHandoffAgentHandler.class);
                    assertThat(context).hasSingleBean(RemoteAgentCaller.class);
                    RemoteAgentCaller caller = context.getBean(RemoteAgentCaller.class);
                    assertThat(caller).isInstanceOf(ForwardContextIdRemoteAgentCaller.class);
                    assertThat(delegateOf(caller)).isInstanceOf(A2AGatewayRemoteAgentCaller.class);
                    assertThat(context).doesNotHaveBean(A2ARemoteAgentClient.class);
                });
    }

    @Test
    void handoffForwardCallerStillWrapsRuntimeDefaultWhenGatewayDisabled() {
        fullRunner.withPropertyValues(HANDOFF_ENABLED_PROPERTIES)
                .withPropertyValues(
                        "openjiuwen.service.versatile.handoff.forward.context-id-prefix-target=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RemoteAgentCaller.class);
                    RemoteAgentCaller caller = context.getBean(RemoteAgentCaller.class);
                    assertThat(caller).isInstanceOf(ForwardContextIdRemoteAgentCaller.class);
                    assertThat(delegateOf(caller)).isInstanceOf(A2ARemoteAgentClient.class);
                });
    }

    private static RemoteAgentCaller delegateOf(RemoteAgentCaller caller) {
        try {
            Field field = ForwardContextIdRemoteAgentCaller.class.getDeclaredField("delegate");
            field.setAccessible(true);
            Object value = field.get(caller);
            if (value instanceof RemoteAgentCaller delegate) {
                return delegate;
            }
            throw new IllegalStateException(
                    "unexpected ForwardContextIdRemoteAgentCaller.delegate: " + value);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("failed to read ForwardContextIdRemoteAgentCaller.delegate", ex);
        }
    }
}
