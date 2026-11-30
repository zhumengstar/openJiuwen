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

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * LLD Feat-Func-028 §3.3: gateway card resolver builds the JSON-RPC URL from
 * base-url + json-rpc-path, substituting the {agentCard} placeholder, when
 * resolve-json-rpc-url-from-remote-agents=false; when true (the default) the
 * URL resolves from the A2AProperties remote-agents configuration (the
 * original remote-agents resolution) with splice fallback.
 */
class EdpaA2aGatewayCardResolverTest {
    private EdpaA2aGatewayProperties props;
    private EdpaA2aGatewayCardResolver resolver;

    @BeforeEach
    void setUp() {
        props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://127.0.0.1");
        // 拼接模式用例显式关掉 remote-agents 解析（新默认值为 true）
        props.setResolveJsonRpcUrlFromRemoteAgents(false);
        resolver = new EdpaA2aGatewayCardResolver(props);
    }

    @Test
    void substitutesAgentCardPlaceholder() {
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        assertThat(resolver.resolveJsonRpcUrl("wealth-workflow"))
                .isEqualTo("http://127.0.0.1/a2a/wealth-workflow");
    }

    @Test
    void stripsTrailingSlashFromBaseUrl() {
        props.getTarget().getIntentMapping().put("risk_recommendation", "risk-workflow");
        props.setBaseUrl("http://127.0.0.1/");
        assertThat(resolver.resolveJsonRpcUrl("risk-workflow"))
                .isEqualTo("http://127.0.0.1/a2a/risk-workflow");
    }

    @Test
    void rejectsBlankAgentIdOrBaseUrl() {
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        props.setBaseUrl(null);
        assertThat(resolver.resolveJsonRpcUrl("any")).isEmpty();
        props.setBaseUrl("http://127.0.0.1");
        assertThat(resolver.resolveJsonRpcUrl(" ")).isEmpty();
        assertThat(resolver.resolveJsonRpcUrl(null)).isEmpty();
    }

    @Test
    void emptyIntentMappingUsesJsonRpcPathVerbatimWithoutAgentId() {
        // target 未配置（intent-mapping 为空）：URL 直接 baseUrl + jsonRpcPath 原样拼接，
        // 不替换 {agentCard}、与 agentId 无关 —— 网关 session-start 端点
        // 部署方把 json-rpc-path 配成 session-start 具体路径时原样使用
        props.setJsonRpcPath("/a2a/SessionStart");
        assertThat(resolver.resolveJsonRpcUrl("any-agent"))
                .isEqualTo("http://127.0.0.1/a2a/SessionStart");
        assertThat(resolver.resolveJsonRpcUrl("")).isEqualTo("http://127.0.0.1/a2a/SessionStart");
        // target 显式置空（setTarget(null)）同样视为未配置
        props.setTarget(null);
        assertThat(resolver.resolveJsonRpcUrl("any-agent"))
                .isEqualTo("http://127.0.0.1/a2a/SessionStart");
    }

    @Test
    void emptyIntentMappingWithDefaultPlaceholderTemplateFailsClean() {
        // 默认模板 /a2a/{agentCard} + 未配置组合：verbatim 后仍含占位，SDK 的
        // URI.create 拒绝花括号 URL —— 返回空串走调用方快速失败，而非异常深埋 SDK
        assertThat(resolver.resolveJsonRpcUrl("wealth-workflow")).isEmpty();
    }

    @Test
    void emptyIntentMappingStillRejectsBlankBaseUrlOrPath() {
        props.setBaseUrl(null);
        assertThat(resolver.resolveJsonRpcUrl("any")).isEmpty();
        props.setBaseUrl("http://127.0.0.1");
        props.setJsonRpcPath(null);
        assertThat(resolver.resolveJsonRpcUrl("any")).isEmpty();
    }

    @Test
    void supportedRequiresAgentIdAndBaseUrl() {
        assertThat(resolver.supported("wealth-workflow")).isTrue();
        assertThat(resolver.supported("")).isFalse();
        props.setBaseUrl(null);
        assertThat(resolver.supported("wealth-workflow")).isFalse();
    }

    @Test
    void neverResolvesRealCardUrl() {
        assertThat(resolver.resolveCardUrl("wealth-workflow")).isEmpty();
    }

    @Test
    void remoteAgentsModeResolvesFromA2AProperties() {
        // resolve-json-rpc-url-from-remote-agents=true：URL 取 A2AProperties 的
        // remote-agents 配置中 name 匹配 agentId 的条目 url（remote-agents 原解析方式）
        props.setResolveJsonRpcUrlFromRemoteAgents(true);
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        A2AProperties a2aProps = new A2AProperties();
        a2aProps.setRemoteAgents(List.of(remoteAgent("wealth-workflow", "https://remote-agent.example.com/jsonrpc")));
        resolver = new EdpaA2aGatewayCardResolver(props, a2aProps);
        assertThat(resolver.resolveJsonRpcUrl("wealth-workflow"))
                .isEqualTo("https://remote-agent.example.com/jsonrpc");
    }

    @Test
    void remoteAgentsModeFallsBackToSpliceWhenAgentUnknown() {
        // remote-agents 配置存在但未收录该 agent：回退 baseUrl + jsonRpcPath 拼接
        props.setResolveJsonRpcUrlFromRemoteAgents(true);
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        A2AProperties a2aProps = new A2AProperties();
        a2aProps.setRemoteAgents(List.of(remoteAgent("other-agent", "https://other.example.com/jsonrpc")));
        resolver = new EdpaA2aGatewayCardResolver(props, a2aProps);
        assertThat(resolver.resolveJsonRpcUrl("wealth-workflow"))
                .isEqualTo("http://127.0.0.1/a2a/wealth-workflow");
    }

    @Test
    void remoteAgentsModeFallsBackToSpliceWhenA2APropertiesAbsent() {
        // 无 A2AProperties（如纯网关上下文）：拼接兜底，行为与默认一致
        props.setResolveJsonRpcUrlFromRemoteAgents(true);
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        assertThat(resolver.resolveJsonRpcUrl("wealth-workflow"))
                .isEqualTo("http://127.0.0.1/a2a/wealth-workflow");
    }

    private static RemoteAgentProperties remoteAgent(String name, String url) {
        RemoteAgentProperties remote = new RemoteAgentProperties();
        remote.setName(name);
        remote.setUrl(url);
        return remote;
    }
}
