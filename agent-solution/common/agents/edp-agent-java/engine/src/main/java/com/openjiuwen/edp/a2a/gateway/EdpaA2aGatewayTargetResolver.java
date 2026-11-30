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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * EDPA A2A gateway target resolver (LLD Feat-Func-028 §3.4/§6.2): maps the
 * {@code call_versatile} {@code query_intent} exactly to the gateway target
 * {@code agentId} via {@code edpa.agent.a2a-gateway.target.intent-mapping}.
 *
 * <p>Only {@code query_intent} participates in resolution; {@code agent_name},
 * business domain and upstream explicit targets never do. Missing mapping,
 * blank intent and blank mapping value all fail fast with
 * {@code EDPA_A2A_GATEWAY_TARGET_MISSING} — there is no fallback resolution
 * strategy (LLD §3.4 rules 1-5).</p>
 *
 * <p>When the mapping is empty (target unconfigured), {@link #resolve(String)}
 * is never invoked: the rail detects the empty mapping via
 * {@link #hasIntentMapping()} and skips resolution, letting the gateway
 * session-start endpoint ({@code baseUrl + jsonRpcPath} verbatim) take over
 * instead of failing fast.</p>
 *
 * @since 0.1.2
 */
public final class EdpaA2aGatewayTargetResolver {
    /** Error code for intent resolution failure (LLD §3.4 rule 6). */
    public static final String ERROR_TARGET_MISSING = "EDPA_A2A_GATEWAY_TARGET_MISSING";

    private final Map<String, String> intentMapping;

    public EdpaA2aGatewayTargetResolver(Map<String, String> intentMapping) {
        this.intentMapping = intentMapping == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(intentMapping);
    }

    /**
     * Resolves {@code queryIntent} to the gateway target {@code agentId}.
     *
     * @param queryIntent the {@code call_versatile} query_intent (trimmed before matching)
     * @return the mapped agentId
     * @throws IllegalArgumentException when intent is blank, unmapped, or the
     *                                  mapping value is blank; message carries
     *                                  {@link #ERROR_TARGET_MISSING}
     */
    public String resolve(String queryIntent) {
        if (queryIntent == null || queryIntent.isBlank()) {
            throw new IllegalArgumentException(
                    ERROR_TARGET_MISSING + ": query_intent is blank");
        }
        String key = queryIntent.trim();
        String agentId = intentMapping.get(key);
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException(
                    ERROR_TARGET_MISSING + ": query_intent '" + key
                            + "' has no target in edpa.agent.a2a-gateway.target.intent-mapping");
        }
        return agentId.trim();
    }

    /**
     * Whether an intent-to-agentId mapping is configured at all.
     *
     * <p>The rail checks this before {@link #resolve(String)}: when it is
     * {@code false} (target unconfigured), resolution is skipped and the
     * gateway session-start URL ({@code baseUrl + jsonRpcPath} verbatim) is
     * used instead of failing with {@link #ERROR_TARGET_MISSING}.</p>
     *
     * @return {@code true} when at least one mapping entry exists
     */
    public boolean hasIntentMapping() {
        return !intentMapping.isEmpty();
    }
}
