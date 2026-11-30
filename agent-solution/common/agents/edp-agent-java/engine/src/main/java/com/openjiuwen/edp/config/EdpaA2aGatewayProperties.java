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

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the EDPA A2A gateway routing mode.
 *
 * <p>Bound to {@code edpa.agent.a2a-gateway.*} (LLD Feat-Func-028 §3.1/§6.3).
 * When {@link #isEnabled()} is {@code true}, the EDPA engine registers the
 * {@code EdpaA2a*} gateway beans and routes {@code call_versatile} delegation
 * through {@code baseUrl + jsonRpcPath} ({@code POST /a2a/{agentId}}) instead
 * of the runtime's {@code remote-agents} direct routing. When {@code false}
 * (the default), no gateway-specific bean is registered and the existing
 * delegation path is untouched.</p>
 *
 * <p>When {@link #isResolveJsonRpcUrlFromRemoteAgents()} is {@code true}
 * (the default), the gateway card resolver resolves the JSON-RPC URL by
 * looking up the {@code openjiuwen.service.a2a.remote-agents} configuration:
 * the entry whose {@code name} matches the target agentId supplies its
 * {@code url} (the original {@code remote-agents} resolution, without the
 * AgentCard discovery round-trip); the {@code baseUrl + jsonRpcPath} splice
 * remains the fallback when the A2A properties are absent or the entry is
 * missing. When {@code false}, URL resolution stays on
 * {@code baseUrl + jsonRpcPath}.</p>
 *
 * @since 0.1.2
 */
@ConfigurationProperties(prefix = "edpa.agent.a2a-gateway")
public class EdpaA2aGatewayProperties {
    /** Default JSON-RPC path template matching the gateway's /a2a/{agentId} convention. */
    public static final String DEFAULT_JSONRPC_PATH = "/a2a/{agentCard}";

    /** Default ingress source header for the outbound {@code userid} header. */
    public static final String DEFAULT_USERID_SOURCE_HEADER = "userid";

    private boolean enabled = false;
    private boolean resolveJsonRpcUrlFromRemoteAgents = true;
    private String baseUrl;
    private String jsonRpcPath = DEFAULT_JSONRPC_PATH;
    private long callTimeoutSeconds = 300L;
    private String token;
    private String useridSourceHeader = DEFAULT_USERID_SOURCE_HEADER;
    private Target target = new Target();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isResolveJsonRpcUrlFromRemoteAgents() {
        return resolveJsonRpcUrlFromRemoteAgents;
    }

    public void setResolveJsonRpcUrlFromRemoteAgents(boolean resolveJsonRpcUrlFromRemoteAgents) {
        this.resolveJsonRpcUrlFromRemoteAgents = resolveJsonRpcUrlFromRemoteAgents;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getJsonRpcPath() {
        return jsonRpcPath;
    }

    public void setJsonRpcPath(String jsonRpcPath) {
        this.jsonRpcPath = jsonRpcPath;
    }

    public long getCallTimeoutSeconds() {
        return callTimeoutSeconds;
    }

    public void setCallTimeoutSeconds(long callTimeoutSeconds) {
        this.callTimeoutSeconds = callTimeoutSeconds;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getUseridSourceHeader() {
        return useridSourceHeader;
    }

    public void setUseridSourceHeader(String useridSourceHeader) {
        this.useridSourceHeader = useridSourceHeader;
    }

    public Target getTarget() {
        return target;
    }

    public void setTarget(Target target) {
        this.target = target;
    }

    /** Target resolution settings: exact query_intent to agentId mapping. */
    public static class Target {
        private Map<String, String> intentMapping = new LinkedHashMap<>();

        public Map<String, String> getIntentMapping() {
            return intentMapping;
        }

        public void setIntentMapping(Map<String, String> intentMapping) {
            this.intentMapping = intentMapping == null ? new LinkedHashMap<>() : intentMapping;
        }
    }
}
