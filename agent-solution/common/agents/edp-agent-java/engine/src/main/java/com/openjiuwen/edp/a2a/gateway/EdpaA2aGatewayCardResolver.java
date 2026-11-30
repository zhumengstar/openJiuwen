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

package com.openjiuwen.edp.a2a.gateway;

import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import java.util.Optional;

/**
 * EDPA A2A gateway card URL resolver (LLD Feat-Func-028 §3.3/§6.1): resolves
 * the gateway JSON-RPC endpoint URL for the gateway target agentId. The
 * resolution is the {@code openjiuwen.service.a2a.remote-agents} config lookup
 * (the original {@code remote-agents} way — the agent entry's {@code url}) by
 * default, with the {@code baseUrl + jsonRpcPath} splice (substituting the
 * {@code {agentCard}} placeholder) as fallback and as the explicit mode when
 * {@code resolve-json-rpc-url-from-remote-agents=false}.
 *
 * <p>The gateway routing mode does not fetch a real Agent Card — the caller
 * builds an ephemeral card per agentId instead (see
 * {@code EdpaA2aGatewayRemoteAgentCaller.buildEphemeralCard}). Consequently
 * {@link #resolveCardUrl(String)} always returns the empty string.</p>
 *
 * <p>When {@code edpa.agent.a2a-gateway.resolve-json-rpc-url-from-remote-agents}
 * is {@code true}, {@link #resolveJsonRpcUrl(String)} resolves the JSON-RPC
 * URL from the {@link A2AProperties} {@code remote-agents} configuration (the
 * original {@code remote-agents} resolution — the {@code name} matching
 * {@code agentId}, taking its {@code url}), falling back to the
 * {@code baseUrl + jsonRpcPath} splice when the entry is absent.</p>
 *
 * <p>When {@code edpa.agent.a2a-gateway.target.intent-mapping} is empty
 * (target unconfigured), {@link #resolveJsonRpcUrl(String)} returns
 * {@code baseUrl + jsonRpcPath} verbatim — the gateway session-start endpoint —
 * with no {@code {agentCard}} substitution and independent of {@code agentId}
 * (the rail skips intent resolution in that mode).</p>
 *
 * @since 0.1.2
 */
public final class EdpaA2aGatewayCardResolver implements RemoteAgentCardResolver {
    private static final String PLACEHOLDER = "{agentCard}";

    private final EdpaA2aGatewayProperties properties;

    private final A2AProperties a2aProperties;

    /**
     * Creates the resolver with the gateway properties and the optional A2A
     * runtime properties used for the {@code remote-agents} URL resolution.
     *
     * @param properties    the gateway properties
     * @param a2aProperties the A2A runtime properties carrying the
     *                      {@code remote-agents} configuration, or {@code null}
     *                      when absent (e.g. bare gateway context) — the
     *                      {@code remote-agents} resolution then falls back to
     *                      the splice
     */
    public EdpaA2aGatewayCardResolver(EdpaA2aGatewayProperties properties, A2AProperties a2aProperties) {
        this.properties = properties;
        this.a2aProperties = a2aProperties;
    }

    /**
     * Convenience constructor for non-Spring usage: no A2A properties
     * available, the {@code remote-agents} resolution falls back to the
     * splice.
     *
     * @param properties the gateway properties
     */
    public EdpaA2aGatewayCardResolver(EdpaA2aGatewayProperties properties) {
        this(properties, null);
    }

    @Override
    public String resolveCardUrl(String agentId) {
        return "";
    }

    @Override
    public String resolveJsonRpcUrl(String agentId) {
        if (properties.isResolveJsonRpcUrlFromRemoteAgents()) {
            Optional<String> remoteUrl = resolveFromRemoteAgentsConfig(agentId);
            if (remoteUrl.isPresent()) {
                return remoteUrl.get();
            }
        }
        if (isTargetUnconfigured()) {
            // target 未配置（intent-mapping 为空）：无 agentId 可替换，URL 直接
            // baseUrl + jsonRpcPath 原样拼接 —— 网关 session-start 端点。路径仍含
            // {agentCard} 占位（默认模板 + 未配置组合）时生成不了合法 URL（SDK
            // URI.create 拒绝花括号），返回空串走调用方快速失败，而非异常深埋 SDK
            String verbatim = join(properties.getBaseUrl(), properties.getJsonRpcPath());
            return verbatim.contains(PLACEHOLDER) ? "" : verbatim;
        }
        return substitute(agentId, properties.getBaseUrl(), properties.getJsonRpcPath());
    }

    /**
     * Resolves the JSON-RPC URL from the {@code remote-agents} configuration:
     * the first entry whose {@code name} matches {@code agentId} supplies its
     * {@code url}.
     *
     * @param agentId the target agent id
     * @return the matching entry's url, or {@link Optional#empty()} when the
     *         A2A properties are absent or no entry matches
     */
    private Optional<String> resolveFromRemoteAgentsConfig(String agentId) {
        if (a2aProperties == null || agentId == null) {
            return Optional.empty();
        }
        for (RemoteAgentProperties remote : a2aProperties.getRemoteAgents()) {
            if (agentId.equals(remote.getName()) && remote.getUrl() != null
                    && !remote.getUrl().isBlank()) {
                return Optional.of(remote.getUrl());
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean supported(String agentId) {
        return agentId != null && !agentId.isBlank()
                && properties.getBaseUrl() != null && !properties.getBaseUrl().isBlank();
    }

    private boolean isTargetUnconfigured() {
        EdpaA2aGatewayProperties.Target target = properties.getTarget();
        return target == null || target.getIntentMapping() == null || target.getIntentMapping().isEmpty();
    }

    private static String substitute(String agentId, String baseUrl, String pathTemplate) {
        if (agentId == null || agentId.isBlank() || baseUrl == null || baseUrl.isBlank()
                || pathTemplate == null) {
            return "";
        }
        return join(baseUrl, pathTemplate.replace(PLACEHOLDER, agentId));
    }

    private static String join(String baseUrl, String path) {
        if (baseUrl == null || baseUrl.isBlank() || path == null) {
            return "";
        }
        return baseUrl.replaceAll("/$", "") + path;
    }
}
