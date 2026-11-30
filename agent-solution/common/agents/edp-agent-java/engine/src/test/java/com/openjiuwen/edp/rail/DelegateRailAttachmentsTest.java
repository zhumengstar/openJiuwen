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

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.handler.EdpaRequestPartsRegistry;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * EDPA 委托 rail attachments → parts 映射测试。
 *
 * <p>覆盖 VersatileDelegateRail / SubagentDelegateRail 从工具参数 attachments
 * 列表映射中断载荷 parts（kind:url / kind:raw / 结构化 data），以及无 attachments
 * 时 context 不携带 parts 键的兼容行为。</p>
 */
class DelegateRailAttachmentsTest {
        // FEAT-053：query_description 为空时 rail 从透传通道读缓存（经统一接口），
        // 先注入内存测试替身（存储无本地降级，缺失即 fail-fast）
        @BeforeEach
        void installFakeRedisClient() {
                EdpaRedisAccess.install(new EdpaFakeRedisClient());
        }

        @AfterEach
        void tearDown() {
                EdpaRequestPartsRegistry.clear();
                EdpaRedisAccess.uninstall();
        }

        @Test
        @SuppressWarnings("unchecked")
        void versatileRailMapsAttachmentsToInterruptParts() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall(
                                """
                                                {"query_intent":"analyze","query_description":"credit report",
                                                 "attachments":[
                                                   {"kind":"url","url":"https://example.com/report.pdf",
                                                    "filename":"report.pdf","mediaType":"application/pdf"},
                                                   {"kind":"raw","bytesBase64":"aGVsbG8=","filename":"doc.txt",
                                                    "mediaType":"text/plain"},
                                                   {"kind":"data","data":{"amount":100}}]}
                                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                assertThat(request.getExtraFields()).containsEntry("agentName", VersatileDelegateRail.REMOTE_AGENT_NAME)
                                .containsEntry("_interrupt_kind", "a2a_delegate");
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(3);
                assertThat(parts.get(0)).containsEntry("kind", "url")
                                .containsEntry("url", "https://example.com/report.pdf")
                                .containsEntry("filename", "report.pdf").containsEntry("mediaType", "application/pdf");
                assertThat(parts.get(1)).containsEntry("kind", "raw").containsEntry("bytesBase64", "aGVsbG8=")
                                .containsEntry("byteSize", 5).containsEntry("filename", "doc.txt")
                                .containsEntry("mediaType", "text/plain");
                assertThat(parts.get(2)).containsEntry("kind", "data").containsEntry("data", Map.of("amount", 100));
        }

        @Test
        void versatileRailOmitsPartsWhenAttachmentsAbsent() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("{\"query_intent\":\"analyze\",\"query_description\":\"plain\"}");

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                Map<String, Object> context = assertInstanceOf(InterruptResult.class, decision).request()
                                .getExtraFields();
                assertThat(context).doesNotContainKey("parts");
                assertThat(assertInstanceOf(InterruptResult.class, decision).request().getMessage())
                                .contains("plain");
        }

        @Test
        void versatileRailStripsAttachmentsFromDelegationMessage() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","bytesBase64":"aGVsbG8=","filename":"doc.txt"}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                assertThat(assertInstanceOf(InterruptResult.class, decision).request().getMessage())
                                .doesNotContain("attachments").doesNotContain("aGVsbG8=");
        }

        @Test
        @SuppressWarnings("unchecked")
        void subagentRailMapsAttachmentsToInterruptParts() {
                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall(
                                """
                                                {"agent_name":"risk-agent","query_intent":"analyze",
                                                 "attachments":[
                                                   {"kind":"url","url":"https://example.com/contract.pdf",
                                                    "mediaType":"application/pdf"},
                                                   {"kind":"data","data":{"customer":"corp"}}]}
                                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                assertThat(request.getExtraFields()).containsEntry("agentName", "risk-agent")
                                .containsEntry("_interrupt_kind", "a2a_delegate");
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(2);
                assertThat(parts.get(0)).containsEntry("kind", "url")
                                .containsEntry("url", "https://example.com/contract.pdf")
                                .containsEntry("mediaType", "application/pdf");
                assertThat(parts.get(1)).containsEntry("kind", "data").containsEntry("data",
                                Map.of("customer", "corp"));
        }

        @Test
        void subagentRailOmitsPartsWhenAttachmentsAbsent() {
                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall("{\"agent_name\":\"risk-agent\",\"query_intent\":\"analyze\"}");

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                assertThat(assertInstanceOf(InterruptResult.class, decision).request().getExtraFields())
                                .doesNotContainKey("parts");
        }

        @Test
        void versatileRailRejectsUnknownAttachmentKindInsteadOfDroppingIt() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"unknown","value":"not a valid attachment"}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(RejectResult.class);
                Object rejected = assertInstanceOf(RejectResult.class, decision).toolResult();
                assertThat(rejected.toString()).contains("attachments");
        }

        @Test
        void subagentRailRejectsUnknownAttachmentKindInsteadOfDroppingIt() {
                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall("""
                                {"agent_name":"risk-agent","query_intent":"analyze",
                                 "attachments":[{"kind":"legacy","value":"not a valid attachment"}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(RejectResult.class);
                Object rejected = assertInstanceOf(RejectResult.class, decision).toolResult();
                assertThat(rejected.toString()).contains("attachments");
        }

        @Test
        @SuppressWarnings("unchecked")
        void versatileRailCopiesAttachmentMetadataAndKeepsNonMapData() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall(
                                """
                                                {"query_intent":"analyze","query_description":"credit report",
                                                 "attachments":[
                                                   {"kind":"url","url":"https://example.com/report.pdf",
                                                    "mediaType":"application/pdf",
                                                    "metadata":{"traceId":"t-1"}},
                                                   {"kind":"raw","bytesBase64":"aGVsbG8=",
                                                    "metadata":{"source":"upload"}},
                                                   {"kind":"data","data":["a","b"],
                                                    "metadata":{"format":"list"}},
                                                   {"kind":"data","data":42}]}
                                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(4);
                assertThat(parts.get(0)).containsEntry("kind", "url")
                                .containsEntry("metadata", Map.of("traceId", "t-1"));
                assertThat(parts.get(1)).containsEntry("kind", "raw")
                                .containsEntry("metadata", Map.of("source", "upload"));
                assertThat(parts.get(2)).containsEntry("kind", "data").containsEntry("data", List.of("a", "b"))
                                .containsEntry("metadata", Map.of("format", "list"));
                assertThat(parts.get(3)).containsEntry("kind", "data").containsEntry("data", 42);
        }

        @Test
        @SuppressWarnings("unchecked")
        void subagentRailCopiesAttachmentMetadataAndKeepsNonMapData() {
                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall(
                                """
                                                {"agent_name":"risk-agent","query_intent":"analyze",
                                                 "attachments":[
                                                   {"kind":"url","url":"https://example.com/contract.pdf",
                                                    "metadata":{"traceId":"t-2"}},
                                                   {"kind":"data","data":"plain string payload"}]}
                                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(2);
                assertThat(parts.get(0)).containsEntry("kind", "url")
                                .containsEntry("metadata", Map.of("traceId", "t-2"));
                assertThat(parts.get(1)).containsEntry("kind", "data").containsEntry("data", "plain string payload");
        }

        private static AgentCallbackContext callbackContext() {
                AgentCallbackContext ctx = mock(AgentCallbackContext.class);
                when(ctx.getExtra()).thenReturn(new HashMap<String, Object>());
                return ctx;
        }

        private static AgentCallbackContext callbackContextWithRequestParts(
                        List<Map<String, Object>> requestParts) {
                AgentCallbackContext ctx = callbackContext();
                ctx.getExtra().put("run_context", Map.of("request_parts", requestParts));
                return ctx;
        }

        private static List<Map<String, Object>> sampleRequestParts() {
                Map<String, Object> urlPart = new HashMap<>();
                urlPart.put("kind", "url");
                urlPart.put("url", "https://example.com/spec.md");
                urlPart.put("filename", "spec.md");
                Map<String, Object> rawPart = new HashMap<>();
                rawPart.put("kind", "raw");
                rawPart.put("bytesBase64", "aGVsbG8gd29ybGQ=");
                rawPart.put("byteSize", 12);
                rawPart.put("filename", "contract.pdf");
                rawPart.put("mediaType", "application/pdf");
                Map<String, Object> dataPart = new HashMap<>();
                dataPart.put("kind", "data");
                dataPart.put("data", Map.of("orderId", "A1024"));
                return List.of(urlPart, rawPart, dataPart);
        }

        @Test
        @SuppressWarnings("unchecked")
        void versatileRailResolvesRawAttachmentRefFromRequestParts() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","attachmentRef":2,"filename":"contract.pdf",
                                                 "mediaType":"application/pdf","byteSize":11}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(
                                callbackContextWithRequestParts(sampleRequestParts()), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).containsEntry("kind", "raw")
                                .containsEntry("bytesBase64", "aGVsbG8gd29ybGQ=")
                                .containsEntry("byteSize", 11).containsEntry("filename", "contract.pdf")
                                .containsEntry("mediaType", "application/pdf");
                assertThat(request.getMessage()).doesNotContain("aGVsbG8gd29ybGQ=").doesNotContain("attachmentRef");
        }

        @Test
        @SuppressWarnings("unchecked")
        void subagentRailResolvesRawAttachmentRefFromRequestParts() {
                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall("""
                                {"agent_name":"risk-agent","query_intent":"analyze",
                                 "attachments":[{"kind":"raw","attachmentRef":2,"byteSize":11}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(
                                callbackContextWithRequestParts(sampleRequestParts()), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).containsEntry("kind", "raw")
                                .containsEntry("bytesBase64", "aGVsbG8gd29ybGQ=")
                                .containsEntry("byteSize", 11).containsEntry("filename", "contract.pdf");
        }

        @Test
        void versatileRailRejectsAttachmentRefWithoutRequestParts() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","attachmentRef":2,"byteSize":12}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(callbackContext(), toolCall, null);

                assertThat(decision).isInstanceOf(RejectResult.class);
                assertThat(assertInstanceOf(RejectResult.class, decision).toolResult().toString())
                                .contains("attachments");
        }

        @Test
        void versatileRailRejectsOutOfRangeAttachmentRef() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","attachmentRef":99,"byteSize":11}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(
                                callbackContextWithRequestParts(sampleRequestParts()), toolCall, null);

                assertThat(decision).isInstanceOf(RejectResult.class);
                assertThat(assertInstanceOf(RejectResult.class, decision).toolResult().toString())
                                .contains("attachments");
        }

        @Test
        void versatileRailRejectsAttachmentRefPointingAtNonRawPart() {
                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","attachmentRef":1,"byteSize":12}]}
                                """);

                InterruptDecision decision = rail.resolveInterrupt(
                                callbackContextWithRequestParts(sampleRequestParts()), toolCall, null);

                assertThat(decision).isInstanceOf(RejectResult.class);
                assertThat(assertInstanceOf(RejectResult.class, decision).toolResult().toString())
                                .contains("attachments");
        }

        // --- registry fallback (DeepAgent task-loop path) ---

        @Test
        @SuppressWarnings("unchecked")
        void versatileRailResolvesAttachmentRefViaRegistryFallback() {
                // Simulate DeepAgent path: run_context NOT in callback extra,
                // but registry has the request parts (registered by EdpaExtHandler)
                String convId = "conv-deep-agent-test";
                EdpaRequestPartsRegistry.register(convId, sampleRequestParts());

                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"credit report",
                                 "attachments":[{"kind":"raw","attachmentRef":2,"filename":"contract.pdf",
                                                 "mediaType":"application/pdf","byteSize":11}]}
                                """);

                AgentCallbackContext ctx = callbackContextWithSession(convId);
                InterruptDecision decision = rail.resolveInterrupt(ctx, toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).containsEntry("kind", "raw")
                                .containsEntry("bytesBase64", "aGVsbG8gd29ybGQ=")
                                .containsEntry("filename", "contract.pdf");
        }

        @Test
        @SuppressWarnings("unchecked")
        void subagentRailResolvesAttachmentRefViaRegistryFallback() {
                String convId = "conv-subagent-deep";
                EdpaRequestPartsRegistry.register(convId, sampleRequestParts());

                SubagentDelegateRail rail = new SubagentDelegateRail(null, null, new ToolDataChannel(), null, null,
                                "edp-test", null, null, null);
                ToolCall toolCall = toolCall("""
                                {"agent_name":"risk-agent","query_intent":"analyze",
                                 "attachments":[{"kind":"raw","attachmentRef":2,"byteSize":11}]}
                                """);

                AgentCallbackContext ctx = callbackContextWithSession(convId);
                InterruptDecision decision = rail.resolveInterrupt(ctx, toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).containsEntry("kind", "raw")
                                .containsEntry("bytesBase64", "aGVsbG8gd29ybGQ=")
                                .containsEntry("filename", "contract.pdf");
        }

        @Test
        void versatileRailPrefersRunContextOverRegistry() {
                // When both run_context and registry have data, run_context takes priority
                String convId = "conv-priority";
                List<Map<String, Object>> registryParts = List.of(
                        Map.of("kind", "raw", "bytesBase64", "REGISTRY_DATA"));
                EdpaRequestPartsRegistry.register(convId, registryParts);

                VersatileDelegateRail rail = new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null,
                        "edp-test", null, null, null, null);
                ToolCall toolCall = toolCall("""
                                {"query_intent":"analyze","query_description":"test",
                                 "attachments":[{"kind":"raw","attachmentRef":1}]}
                                """);

                // run_context has different data — should win
                List<Map<String, Object>> rcParts = List.of(
                        Map.of("kind", "raw", "bytesBase64", "RUN_CONTEXT_DATA", "filename", "rc.txt"));
                InterruptDecision decision = rail.resolveInterrupt(
                                callbackContextWithRequestPartsAndSession(rcParts, convId), toolCall, null);

                assertThat(decision).isInstanceOf(InterruptResult.class);
                InterruptRequest request = assertInstanceOf(InterruptResult.class, decision).request();
                List<Map<String, Object>> parts = assertInstanceOf(List.class, request.getExtraFields().get("parts"));
                assertThat(parts.get(0)).containsEntry("bytesBase64", "RUN_CONTEXT_DATA");
        }

        private static AgentCallbackContext callbackContextWithSession(String sessionId) {
                AgentCallbackContext ctx = callbackContext(); // no run_context in extra
                AgentSessionApi session = mock(AgentSessionApi.class);
                when(session.getSessionId()).thenReturn(sessionId);
                when(ctx.getSession()).thenReturn(session);
                return ctx;
        }

        private static AgentCallbackContext callbackContextWithRequestPartsAndSession(
                        List<Map<String, Object>> requestParts, String sessionId) {
                AgentCallbackContext ctx = callbackContextWithRequestParts(requestParts);
                AgentSessionApi session = mock(AgentSessionApi.class);
                when(session.getSessionId()).thenReturn(sessionId);
                when(ctx.getSession()).thenReturn(session);
                return ctx;
        }

        private static ToolCall toolCall(String arguments) {
                ToolCall toolCall = mock(ToolCall.class);
                when(toolCall.getArguments()).thenReturn(arguments);
                return toolCall;
        }
}
