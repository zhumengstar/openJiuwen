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

package com.openjiuwen.edp.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayTargetResolver;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * LLD Feat-Func-028 §3.3/§3.4: with the gateway resolver present (enabled),
 * VersatileDelegateRail resolves query_intent to the gateway agentId and
 * builds the internal envelope; resolution failure rejects with
 * EDPA_A2A_GATEWAY_TARGET_MISSING before any remote call. With an empty
 * intent-mapping (target unconfigured) resolution is skipped entirely — the
 * gateway session-start endpoint takes over. Without the resolver (disabled)
 * the legacy agentName and flat JSON message are kept.
 */
class DelegateRailGatewayPathTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static VersatileDelegateRail rail(EdpaA2aGatewayTargetResolver resolver) {
        return new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                "edp-test", null, null, null, resolver);
    }

    @Test
    @SuppressWarnings("unchecked")
    void gatewayEnabledResolvesAgentIdAndBuildsEnvelope() throws Exception {
        VersatileDelegateRail rail = rail(new EdpaA2aGatewayTargetResolver(
                Map.of("wealth_recommendation", "wealth-workflow")));
        ToolCall toolCall = toolCall("""
                        {"query_intent":"wealth_recommendation","query_description":"推荐理财",
                         "entityId":"L-2026-001",
                         "query_response_analysis_scripts":"analyze.py",
                         "response_template_keys":["success"],
                         "notice_context":"ctx",
                         "attachments":[{"kind":"raw","bytesBase64":"aGVsbG8=","filename":"doc.txt"}]}
                        """);

        InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

        assertThat(decision).isInstanceOf(InterruptResult.class);
        InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
        assertThat(request.getExtraFields()).containsEntry("agentName", "wealth-workflow")
                .containsEntry("_interrupt_kind", "a2a_delegate");

        JsonNode envelope = OBJECT_MAPPER.readTree(request.getMessage());
        assertThat(envelope.get("query").asText()).isEqualTo("推荐理财");
        assertThat(envelope.get("structured").get("intent").asText()).isEqualTo("wealth_recommendation");
        assertThat(envelope.get("structured").get("entityId").asText()).isEqualTo("L-2026-001");
        assertThat(envelope.get("structured").has("query_description")).isFalse();
        assertThat(envelope.get("structured").has("query_intent")).isFalse();
        // LLD §4.1：rail 自身控制参数不得进入 structured（业务参数才下发）
        assertThat(envelope.get("structured").has("query_response_analysis_scripts")).isFalse();
        assertThat(envelope.get("structured").has("response_template_keys")).isFalse();
        assertThat(envelope.get("structured").has("notice_context")).isFalse();
        assertThat(envelope.get("parts").get(0).get("kind").asText()).isEqualTo("raw");
        assertThat(envelope.get("parts").get(0).get("bytesBase64").asText()).isEqualTo("aGVsbG8=");
    }

    @Test
    void gatewayTargetMissingRejectsBeforeRemoteCall() {
        VersatileDelegateRail rail = rail(new EdpaA2aGatewayTargetResolver(
                Map.of("wealth_recommendation", "wealth-workflow")));
        ToolCall toolCall = toolCall("{\"query_intent\":\"unknown_intent\",\"query_description\":\"x\"}");

        InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

        assertThat(decision).isInstanceOf(RejectResult.class);
        Object rejected = assertInstanceOf(RejectResult.class, decision).toolResult();
        assertThat(rejected).isInstanceOf(Map.class);
        Map<?, ?> resultMap = (Map<?, ?>) rejected;
        assertThat(resultMap.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(resultMap.get("error")))
                .contains("EDPA_A2A_GATEWAY_TARGET_MISSING");
    }

    @Test
    void gatewayWithoutTargetMappingSkipsResolutionAndBuildsEnvelope() throws Exception {
        VersatileDelegateRail rail = rail(new EdpaA2aGatewayTargetResolver(Map.of()));
        ToolCall toolCall = toolCall("""
                {"query_intent":"wealth_recommendation","query_description":"推荐理财",
                 "entityId":"L-2026-001"}
                """);

        InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

        // target 未配置（intent-mapping 为空）：不 reject、不做 intent→agentId 解析，
        // agentName 沿用 REMOTE_AGENT_NAME，信封照常构造（网关 session-start 端点接管）
        assertThat(decision).isInstanceOf(InterruptResult.class);
        InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
        assertThat(request.getExtraFields()).containsEntry("agentName", VersatileDelegateRail.REMOTE_AGENT_NAME)
                .containsEntry("_interrupt_kind", "a2a_delegate");
        JsonNode envelope = OBJECT_MAPPER.readTree(request.getMessage());
        assertThat(envelope.get("query").asText()).isEqualTo("推荐理财");
        assertThat(envelope.get("structured").get("intent").asText()).isEqualTo("wealth_recommendation");
    }

    @Test
    void gatewayDisabledKeepsLegacyAgentNameAndFlatMessage() throws Exception {
        VersatileDelegateRail rail = rail(null);
        ToolCall toolCall = toolCall("{\"query_intent\":\"analyze\",\"query_description\":\"credit report\"}");

        InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

        assertThat(decision).isInstanceOf(InterruptResult.class);
        InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
        assertThat(request.getExtraFields()).containsEntry("agentName", VersatileDelegateRail.REMOTE_AGENT_NAME);
        JsonNode flat = OBJECT_MAPPER.readTree(request.getMessage());
        assertThat(flat.get("query").asText()).isEqualTo("credit report");
        assertThat(flat.get("intent").asText()).isEqualTo("analyze");
    }

    private static AgentCallbackContext callbackContext() {
        AgentCallbackContext ctx = mock(AgentCallbackContext.class);
        when(ctx.getExtra()).thenReturn(new HashMap<String, Object>());
        return ctx;
    }

    private static ToolCall toolCall(String arguments) {
        ToolCall toolCall = mock(ToolCall.class);
        when(toolCall.getArguments()).thenReturn(arguments);
        return toolCall;
    }
}
