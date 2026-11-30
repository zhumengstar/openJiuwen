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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * LLD Feat-Func-028 §7.2: the wire body posted to the gateway must exactly
 * match the standard A2A Part shape — TextPart, FilePart (url / raw flat
 * keys — no "file" wrapper), DataPart — in order, with ROLE_USER, contextId
 * and taskId preserved.
 */
class EdpaA2aGatewayIntegrationWireMockTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** 空操作 Observer：本测试只关心出站线格式。 */
    private static final EventObserver NOOP_OBSERVER = new EventObserver() {
        @Override
        public void onStatus(TaskStatusUpdateEvent event) {
        }

        @Override
        public void onArtifact(TaskArtifactUpdateEvent event) {
        }
    };

    private static String sseFrame(StreamingEventKind event) throws Exception {
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
    }

    private static Message agentMessage(String text) {
        return Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart(text))).build();
    }

    private static EdpaA2aGatewayRemoteAgentCaller newCaller(EdpaA2aGatewayProperties props) {
        return new EdpaA2aGatewayRemoteAgentCaller(props,
                new EdpaA2aGatewayCardResolver(props), new EdpaA2aGatewayMessageBuilder(),
                new EdpaA2aChunkClassifier());
    }

    private static String envelopeJson() throws Exception {
        Map<String, Object> url = new LinkedHashMap<>();
        url.put("kind", "url");
        url.put("url", "https://example.com/report.pdf");
        url.put("filename", "report.pdf");
        url.put("mediaType", "application/pdf");
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("kind", "raw");
        raw.put("bytesBase64", "aGVsbG8=");
        raw.put("filename", "doc.txt");
        raw.put("mediaType", "text/plain");
        return OBJECT_MAPPER.writeValueAsString(Map.of(
                "query", "推荐理财",
                "structured", Map.of("intent", "wealth_recommendation"),
                "parts", List.of(url, raw)));
    }

    private static void assertExactPartShape(JsonNode parts) {
        assertThat(parts.size()).isEqualTo(4);
        // 1. TextPart(query)
        assertThat(parts.get(0).path("text").asText()).isEqualTo("推荐理财");
        // 2. FilePart(FileWithUri) — 扁平对象 {"url": <uri>, "filename": ..., "mediaType": ...}，
        // 无 "file" 包裹；URI 序列化键为 "url"（非规范 0.3 的 "uri"，Task 8 实测线上报文）
        assertThat(parts.get(1).path("url").asText()).isEqualTo("https://example.com/report.pdf");
        assertThat(parts.get(1).path("filename").asText()).isEqualTo("report.pdf");
        assertThat(parts.get(1).path("mediaType").asText()).isEqualTo("application/pdf");
        // 3. FilePart(FileWithBytes) — 扁平对象 {"raw": base64, "filename": ..., "mediaType": ...}，
        // 无 "file" 包裹、无 "bytes" 键（Task 7 实证 + PartTypeAdapter 字节码核对）
        assertThat(parts.get(2).has("raw")).isTrue();
        assertThat(parts.get(2).path("raw").asText()).isEqualTo("aGVsbG8=");
        assertThat(parts.get(2).path("filename").asText()).isEqualTo("doc.txt");
        assertThat(parts.get(2).path("mediaType").asText()).isEqualTo("text/plain");
        // 4. DataPart(structured) — intent 只进 data
        assertThat(parts.get(3).path("data").path("intent").asText()).isEqualTo("wealth_recommendation");
        // 禁止把 structured 拼进 text
        assertThat(parts.get(0).path("text").asText()).doesNotContain("wealth_recommendation");
    }

    @Test
    void wireBodyCarriesExactPartShapeForEnvelopeWithUrlRawAndStructured() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setToken("tok-abc");
            // target 未配置（intent-mapping 为空）：URL 走 baseUrl + jsonRpcPath 的
            // session-start 端点；必须配置具体路径（默认模板含 {agentCard} 占位，
            // URI.create 拒绝花括号，无法成行）
            props.setJsonRpcPath("/a2a/SessionStart");
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-77",
                                    new TaskStatus(TaskState.TASK_STATE_COMPLETED, agentMessage("完成"), null),
                                    "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("wealth-workflow", envelopeJson(), "ctx-1", "task-77", Map.of());
            RemoteCallOutcome outcome = newCaller(props).callOutcome(call, NOOP_OBSERVER)
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("完成");

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            // D7: 出站 JSON-RPC method 为 SendStreamingMessage（临时 AgentCard 声明 streaming，源 L2 §3.3）
            assertThat(OBJECT_MAPPER.readTree(body).path("method").asText()).isEqualTo("SendStreamingMessage");
            JsonNode message = OBJECT_MAPPER.readTree(body).path("params").path("message");
            // SDK 序列化的是 protobuf 枚举名，不是规范文档里的 "user"（Task 7 实证）
            assertThat(message.path("role").asText()).isEqualTo("ROLE_USER");
            assertThat(message.path("contextId").asText()).isEqualTo("ctx-1");
            assertThat(message.path("taskId").asText()).isEqualTo("task-77");
            assertExactPartShape(message.path("parts"));
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void wireBodyOmitsDataPartWhenStructuredAbsent() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setToken("tok-abc");
            // target 未配置（intent-mapping 为空）：URL 走 baseUrl + jsonRpcPath 的
            // session-start 端点；必须配置具体路径（默认模板含 {agentCard} 占位，
            // URI.create 拒绝花括号，无法成行）
            props.setJsonRpcPath("/a2a/SessionStart");
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    new TaskStatus(TaskState.TASK_STATE_COMPLETED, agentMessage("ok"), null),
                                    "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("w", "{\"query\":\"plain\",\"structured\":{}}", "c-1", null, Map.of());

            newCaller(props).callOutcome(call, NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            JsonNode parts = OBJECT_MAPPER.readTree(body).path("params").path("message").path("parts");
            assertThat(parts.size()).isEqualTo(1);
            assertThat(parts.get(0).path("text").asText()).isEqualTo("plain");
        } finally {
            wireMock.stop();
        }
    }
}
