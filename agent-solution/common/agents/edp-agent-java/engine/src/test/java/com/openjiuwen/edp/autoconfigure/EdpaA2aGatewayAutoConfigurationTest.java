/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayCardResolver;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayMessageBuilder;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayRemoteAgentCaller;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayTargetResolver;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * LLD Feat-Func-028 §3.1/§7.2: disabled by default (no gateway beans at all);
 * when enabled all six gateway beans register and claim the RemoteAgentCaller /
 * RemoteAgentCardResolver slots over the runtime defaults; leftover
 * remote-agents config has no effect on gateway routing.
 */
class EdpaA2aGatewayAutoConfigurationTest {
    private static final String[] ENABLED_PROPS = {
            "edpa.agent.a2a-gateway.enabled=true",
            "edpa.agent.a2a-gateway.base-url=http://127.0.0.1",
            // 默认用例显式关掉 remote-agents 解析：默认 true 需要 A2AProperties Bean
            "edpa.agent.a2a-gateway.resolve-json-rpc-url-from-remote-agents=false",
            "edpa.agent.a2a-gateway.token=tok-abc",
            "edpa.agent.a2a-gateway.target.intent-mapping.wealth_recommendation=wealth-workflow"
    };

    /** 不设置 resolve-json-rpc-url-from-remote-agents（保持默认 true）的启用配置。 */
    private static final String[] ENABLED_PROPS_DEFAULT_FLAG = {
            "edpa.agent.a2a-gateway.enabled=true",
            "edpa.agent.a2a-gateway.base-url=http://127.0.0.1",
            "edpa.agent.a2a-gateway.token=tok-abc",
            "edpa.agent.a2a-gateway.target.intent-mapping.wealth_recommendation=wealth-workflow"
    };

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EdpaA2aGatewayAutoConfiguration.class));

    @Test
    void disabledByDefaultRegistersNoGatewayBeans() {
        context.run(ctx -> {
            assertThat(ctx.getBeansOfType(EdpaA2aGatewayProperties.class)).isEmpty();
            assertThat(ctx.getBeansOfType(EdpaA2aGatewayTargetResolver.class)).isEmpty();
            assertThat(ctx.getBeansOfType(EdpaA2aGatewayCardResolver.class)).isEmpty();
            assertThat(ctx.getBeansOfType(EdpaA2aGatewayMessageBuilder.class)).isEmpty();
            assertThat(ctx.getBeansOfType(EdpaA2aChunkClassifier.class)).isEmpty();
            assertThat(ctx.getBeansOfType(EdpaA2aGatewayRemoteAgentCaller.class)).isEmpty();
            assertThat(ctx.getBeansOfType(RemoteAgentCaller.class)).isEmpty();
        });
    }

    @Test
    void enabledRegistersAllGatewayBeansAndClaimsCallerSlots() {
        context.withPropertyValues(ENABLED_PROPS).run(ctx -> {
            assertThat(ctx).hasSingleBean(EdpaA2aGatewayProperties.class)
                    .hasSingleBean(EdpaA2aGatewayTargetResolver.class)
                    .hasSingleBean(EdpaA2aGatewayMessageBuilder.class)
                    .hasSingleBean(EdpaA2aChunkClassifier.class);
            assertThat(ctx.getBean(RemoteAgentCaller.class))
                    .isInstanceOf(EdpaA2aGatewayRemoteAgentCaller.class);
            assertThat(ctx.getBean(RemoteAgentCardResolver.class))
                    .isInstanceOf(EdpaA2aGatewayCardResolver.class);
        });
    }

    @Test
    void enabledWithLeftoverRemoteAgentsConfigStillRegistersGatewayBeans() {
        // flag 显式关闭（拼接模式）时，残留 remote-agents 对网关 Bean 装配零影响（LLD §3.4 rule 4）
        context.withPropertyValues(ENABLED_PROPS)
                .withPropertyValues("openjiuwen.service.a2a.remote-agents[0].name=versatile-agent",
                        "openjiuwen.service.a2a.remote-agents[0].url=http://localhost:9999")
                .run(ctx -> {
                    assertThat(ctx.getBean(RemoteAgentCaller.class))
                            .isInstanceOf(EdpaA2aGatewayRemoteAgentCaller.class);
                    assertThat(ctx.getBeansOfType(EdpaA2aGatewayTargetResolver.class)).hasSize(1);
                });
    }

    @Test
    void enabledWithDefaultFlagUsesLeftoverRemoteAgentsUrl() {
        // 默认 flag=true（未显式设置）：匹配 name 的 remote-agents 条目 url 覆盖网关
        // 拼接 URL —— 默认模式下遗留 remote-agents 配置对路由生效
        context.withUserConfiguration(RemoteAgentsPropertyConfig.class)
                .withPropertyValues(ENABLED_PROPS_DEFAULT_FLAG)
                .withPropertyValues("openjiuwen.service.a2a.remote-agents[0].name=wealth-workflow",
                        "openjiuwen.service.a2a.remote-agents[0].url=http://127.0.0.1:18080/jsonrpc")
                .run(ctx -> {
                    assertThat(ctx.getBean(RemoteAgentCardResolver.class))
                            .isInstanceOf(EdpaA2aGatewayCardResolver.class);
                    assertThat(ctx.getBean(RemoteAgentCardResolver.class).resolveJsonRpcUrl("wealth-workflow"))
                            .isEqualTo("http://127.0.0.1:18080/jsonrpc");
                });
    }

    @Test
    void enabledWithRemoteAgentsUrlFlagResolvesFromA2AProperties() {
        // resolve-json-rpc-url-from-remote-agents=true：网关解析器直接取 A2AProperties
        // 的 remote-agents 配置中 name 匹配的条目 url（remote-agents 原解析方式）
        context.withUserConfiguration(A2APropertiesConfig.class)
                .withPropertyValues(ENABLED_PROPS)
                .withPropertyValues("edpa.agent.a2a-gateway.resolve-json-rpc-url-from-remote-agents=true")
                .run(ctx -> {
                    assertThat(ctx.getBean(RemoteAgentCardResolver.class))
                            .isInstanceOf(EdpaA2aGatewayCardResolver.class);
                    assertThat(ctx.getBean(RemoteAgentCardResolver.class).resolveJsonRpcUrl("wealth-workflow"))
                            .isEqualTo("http://127.0.0.1:18080/jsonrpc");
                });
    }

    @Test
    void userCallerBacksOffGatewayCallerViaConditionalOnMissingBean() {
        context.withUserConfiguration(UserCallerConfig.class)
                .withPropertyValues(ENABLED_PROPS)
                .run(ctx -> {
                    assertThat(ctx.getBean(RemoteAgentCaller.class)).isSameAs(UserCallerConfig.USER_CALLER);
                    // 网关其余 Bean 不受影响
                    assertThat(ctx.getBeansOfType(EdpaA2aGatewayTargetResolver.class)).hasSize(1);
                });
    }

    @Configuration
    static class UserCallerConfig {
        static final RemoteAgentCaller USER_CALLER = new RemoteAgentCaller() {
            @Override
            public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call,
                    EventObserver eventObserver) {
                return CompletableFuture.completedFuture(null);
            }
        };

        @Bean
        RemoteAgentCaller userCaller() {
            return USER_CALLER;
        }
    }

    @Configuration
    static class A2APropertiesConfig {
        @Bean
        A2AProperties a2AProperties() {
            A2AProperties a2aProps = new A2AProperties();
            RemoteAgentProperties remote = new RemoteAgentProperties();
            remote.setName("wealth-workflow");
            remote.setUrl("http://127.0.0.1:18080/jsonrpc");
            a2aProps.setRemoteAgents(List.of(remote));
            return a2aProps;
        }
    }

    @Configuration
    @EnableConfigurationProperties(A2AProperties.class)
    static class RemoteAgentsPropertyConfig {
    }
}
