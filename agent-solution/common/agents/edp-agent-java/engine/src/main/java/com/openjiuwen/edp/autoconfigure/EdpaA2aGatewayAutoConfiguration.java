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

import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayCardResolver;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayMessageBuilder;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayRemoteAgentCaller;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayTargetResolver;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration activating the EDPA A2A gateway routing mode when
 * {@code edpa.agent.a2a-gateway.enabled=true} (LLD Feat-Func-028 §3.1):
 * outbound {@code call_versatile} delegation routes through the A2A gateway
 * ({@code POST /a2a/{agentId}}) instead of the runtime's direct routing.
 * The JSON-RPC URL resolves from the {@code openjiuwen.service.a2a.remote-agents}
 * configuration (the original {@code remote-agents} way) by default; set
 * {@code resolve-json-rpc-url-from-remote-agents=false} to use the
 * {@code base-url + json-rpc-path} splice.
 *
 * <p>Declared to load <em>before</em> {@link A2AAutoConfiguration} so the
 * gateway beans win the {@code @ConditionalOnMissingBean} slots over the
 * runtime's default caller / card resolver (LLD §3.4). When the property is
 * {@code false} (the default) no gateway-specific bean is registered and the
 * existing delegation path is untouched. In gateway mode, leftover
 * {@code remote-agents} configuration affects URL resolution only when the
 * flag is left at its default {@code true}: the entry whose {@code name}
 * matches the target agentId overrides the spliced URL.</p>
 *
 * @since 0.1.2
 */
@AutoConfiguration(before = A2AAutoConfiguration.class)
@ConditionalOnProperty(prefix = "edpa.agent.a2a-gateway", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(EdpaA2aGatewayProperties.class)
public class EdpaA2aGatewayAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaA2aGatewayAutoConfiguration.class);

    /**
     * Gateway card resolver bean: resolves the JSON-RPC URL from the
     * {@link A2AProperties} {@code remote-agents} configuration by default (the
     * original {@code remote-agents} resolution, flag default {@code true});
     * when {@code resolve-json-rpc-url-from-remote-agents=false}, builds it
     * from {@code base-url + json-rpc-path} with the {@code {agentCard}}
     * placeholder substituted by the target agentId. The splice also remains
     * the fallback when the A2A properties are absent or the agent entry is
     * missing.
     *
     * @param properties     the gateway properties
     * @param a2aProperties  the A2A runtime properties (optional; absent in
     *                       bare gateway contexts)
     * @return the gateway card resolver
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCardResolver.class)
    public EdpaA2aGatewayCardResolver edpaA2aGatewayCardResolver(EdpaA2aGatewayProperties properties,
            ObjectProvider<A2AProperties> a2aProperties) {
        return new EdpaA2aGatewayCardResolver(properties, a2aProperties.getIfAvailable());
    }

    /**
     * Gateway caller bean claiming the {@link RemoteAgentCaller} slot: routes
     * {@code call_versatile} delegation through the A2A gateway in streaming
     * mode (LLD Feat-Func-028 §3.1).
     *
     * @param properties      the gateway properties
     * @param cardResolver    the gateway card resolver
     * @param messageBuilder  the envelope-to-parts message builder
     * @param chunkClassifier the artifact chunk classifier
     * @return the gateway remote agent caller
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCaller.class)
    public RemoteAgentCaller edpaA2aGatewayRemoteAgentCaller(EdpaA2aGatewayProperties properties,
            RemoteAgentCardResolver cardResolver, EdpaA2aGatewayMessageBuilder messageBuilder,
            EdpaA2aChunkClassifier chunkClassifier) {
        LOGGER.info("[EDPA-A2A-GATEWAY] gateway routing mode enabled, baseUrl={}, path={}",
                properties.getBaseUrl(), properties.getJsonRpcPath());
        return new EdpaA2aGatewayRemoteAgentCaller(properties, cardResolver, messageBuilder, chunkClassifier);
    }

    /**
     * Gateway target resolver bean: maps {@code query_intent} to the target
     * agentId (intent-mapping), used by the rail before delegating.
     *
     * @param properties the gateway properties
     * @return the gateway target resolver
     */
    @Bean
    public EdpaA2aGatewayTargetResolver edpaA2aGatewayTargetResolver(EdpaA2aGatewayProperties properties) {
        return new EdpaA2aGatewayTargetResolver(properties.getTarget().getIntentMapping());
    }

    /**
     * Gateway message builder bean: converts the EDPA internal envelope into
     * standard A2A parts (LLD Feat-Func-028 §4.2).
     *
     * @return the gateway message builder
     */
    @Bean
    public EdpaA2aGatewayMessageBuilder edpaA2aGatewayMessageBuilder() {
        return new EdpaA2aGatewayMessageBuilder();
    }

    /**
     * Gateway chunk classifier bean: gates which streamed artifacts may become
     * the business result (LLD Feat-Func-028 §5.2).
     *
     * @return the gateway chunk classifier
     */
    @Bean
    public EdpaA2aChunkClassifier edpaA2aChunkClassifier() {
        return new EdpaA2aChunkClassifier();
    }
}
