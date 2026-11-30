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

package com.openjiuwen.edp.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * LLD Feat-Func-028 §3.2: {@link EdpaA2aGatewayProperties} defaults match the
 * LLD contract and full gateway configuration binds from Spring properties.
 */
class EdpaA2aGatewayPropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    @Configuration
    @EnableConfigurationProperties(EdpaA2aGatewayProperties.class)
    static class PropertiesConfig {
    }

    @Test
    void defaultsMatchLldContract() {
        context.run(ctx -> {
            EdpaA2aGatewayProperties props = ctx.getBean(EdpaA2aGatewayProperties.class);
            assertThat(props.isEnabled()).isFalse();
            assertThat(props.isResolveJsonRpcUrlFromRemoteAgents()).isTrue();
            assertThat(props.getJsonRpcPath()).isEqualTo("/a2a/{agentCard}");
            assertThat(props.getCallTimeoutSeconds()).isEqualTo(300L);
            assertThat(props.getUseridSourceHeader()).isEqualTo("userid");
            assertThat(props.getToken()).isNull();
            assertThat(props.getTarget().getIntentMapping()).isEmpty();
        });
    }

    @Test
    void bindsFullGatewayConfiguration() {
        context.withPropertyValues(
                "edpa.agent.a2a-gateway.enabled=true",
                "edpa.agent.a2a-gateway.base-url=http://127.0.0.1",
                "edpa.agent.a2a-gateway.json-rpc-path=/a2a/{agentCard}",
                "edpa.agent.a2a-gateway.resolve-json-rpc-url-from-remote-agents=false",
                "edpa.agent.a2a-gateway.token=tok-secret",
                "edpa.agent.a2a-gateway.userid-source-header=uid",
                "edpa.agent.a2a-gateway.call-timeout-seconds=120",
                "edpa.agent.a2a-gateway.target.intent-mapping.wealth_recommendation=wealth-workflow",
                "edpa.agent.a2a-gateway.target.intent-mapping.risk_analysis=risk-workflow")
                .run(ctx -> {
                    EdpaA2aGatewayProperties props = ctx.getBean(EdpaA2aGatewayProperties.class);
                    assertThat(props.isEnabled()).isTrue();
                    assertThat(props.isResolveJsonRpcUrlFromRemoteAgents()).isFalse();
                    assertThat(props.getBaseUrl()).isEqualTo("http://127.0.0.1");
                    assertThat(props.getJsonRpcPath()).isEqualTo("/a2a/{agentCard}");
                    assertThat(props.getToken()).isEqualTo("tok-secret");
                    assertThat(props.getUseridSourceHeader()).isEqualTo("uid");
                    assertThat(props.getCallTimeoutSeconds()).isEqualTo(120L);
                    assertThat(props.getTarget().getIntentMapping())
                            .containsEntry("wealth_recommendation", "wealth-workflow")
                            .containsEntry("risk_analysis", "risk-workflow");
                });
    }
}
