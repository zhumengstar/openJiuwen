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
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.A2aErrorMetadata;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * LLD Feat-Func-028 §5/§6: gateway caller tests — outbound envelope split,
 * token/userid headers, ephemeral card, and inbound SSE chunk gating plus
 * terminal convergence (WireMock-backed).
 */
class EdpaA2aGatewayRemoteAgentCallerTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private EdpaA2aGatewayProperties props;
    private EdpaA2aGatewayCardResolver resolver;
    private EdpaA2aGatewayMessageBuilder messageBuilder;
    private EdpaA2aChunkClassifier chunkClassifier;

    @BeforeEach
    void setUp() {
        props = new EdpaA2aGatewayProperties();
        props.setEnabled(true);
        props.setBaseUrl("https://gateway.example.com");
        props.setToken("tok-abc");
        // target 已配置（intent-mapping 非空）走 {agentCard} 替换路径；
        // target 未配置的 session-start 路径由 callOutcomeWithoutTargetMapping* 用例单独覆盖
        props.getTarget().getIntentMapping().put("wealth_recommendation", "wealth-workflow");
        resolver = new EdpaA2aGatewayCardResolver(props);
        messageBuilder = new EdpaA2aGatewayMessageBuilder();
        chunkClassifier = new EdpaA2aChunkClassifier();
    }

    private EdpaA2aGatewayRemoteAgentCaller caller() {
        return new EdpaA2aGatewayRemoteAgentCaller(props, resolver, messageBuilder, chunkClassifier);
    }

    /**
     * 一个 SSE 帧：event:jsonrpc + data:&lt;JSON-RPC 响应&gt;，即流式 A2A 网关每块响应的线格式。
     *
     * @param event the streaming event kind carried by the frame
     * @return the SSE frame wire text
     * @throws Exception when JSON serialization fails
     */
    private static String sseFrame(StreamingEventKind event) throws Exception {
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
    }

    private static Artifact artifact(String artifactId, String text) {
        return new Artifact(artifactId, null, null, List.of(new TextPart(text)), Map.of(), List.of());
    }

    private static Artifact emptyArtifact(String artifactId) {
        return new Artifact(artifactId, null, null, List.of(new TextPart("")), Map.of(), List.of());
    }

    private static TaskStatus status(TaskState state, String text) {
        return new TaskStatus(state, text == null ? null : agentMessage(text), null);
    }

    private static Message agentMessage(String text) {
        return Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart(text))).build();
    }

    private static Task task(String taskId, TaskStatus taskStatus, List<Artifact> artifacts) {
        return Task.builder().id(taskId).contextId("ctx-1").status(taskStatus).artifacts(artifacts).build();
    }

    private static final class CapturingObserver implements EventObserver {
        final List<TaskArtifactUpdateEvent> artifacts = new ArrayList<>();
        final List<TaskStatusUpdateEvent> statuses = new ArrayList<>();

        @Override
        public void onStatus(TaskStatusUpdateEvent event) {
            statuses.add(event);
        }

        @Override
        public void onArtifact(TaskArtifactUpdateEvent event) {
            artifacts.add(event);
        }
    }

    // ── Header / userid / ephemeral card ──

    @Test
    void buildHeadersIncludesTokenAndUserId() {
        assertThat(caller().buildHeaders("u-42")).containsEntry("token", "tok-abc")
                .containsEntry("userid", "u-42").hasSize(2);
    }

    @Test
    void buildHeadersOmitsUserIdWhenBlank() {
        assertThat(caller().buildHeaders("  ")).containsEntry("token", "tok-abc").hasSize(1);
        assertThat(caller().buildHeaders(null)).hasSize(1);
    }

    @Test
    void resolveUserIdReadsUpstreamUseridFromMetadataHeaders() {
        RemoteCall call = new RemoteCall("wealth-workflow", "msg", "c-1", null,
                Map.of("headers", Map.of("userid", "u-42")));
        assertThat(caller().resolveUserId(call)).contains("u-42");
    }

    @Test
    void resolveUserIdMatchesSourceHeaderCaseInsensitiveAndConfiguredName() {
        RemoteCall call = new RemoteCall("w", "m", "c-1", null,
                Map.of("headers", Map.of("UserID", "u-42")));
        assertThat(caller().resolveUserId(call)).contains("u-42");

        props.setUseridSourceHeader("uid");
        RemoteCall custom = new RemoteCall("w", "m", "c-1", null,
                Map.of("headers", Map.of("uid", "u-7")));
        assertThat(caller().resolveUserId(custom)).contains("u-7");
    }

    @Test
    void resolveUserIdEmptyWhenHeadersAbsentOrValueBlank() {
        assertThat(caller().resolveUserId(new RemoteCall("w", "m", "c-1", null, Map.of()))).isEmpty();
        assertThat(caller().resolveUserId(new RemoteCall("w", "m", "c-1", null,
                Map.of("headers", Map.of("userid", "  "))))).isEmpty();
    }

    @Test
    void ephemeralCardUsesUppercaseJsonrpcProtocolBindingAndStreaming() {
        org.a2aproject.sdk.spec.AgentCard ephemeral = caller().buildEphemeralCard(
                "wealth-workflow", "https://gateway.example.com/a2a/wealth-workflow");
        assertThat(ephemeral.supportedInterfaces()).singleElement().satisfies(iface -> {
            assertThat(iface.protocolBinding()).isEqualTo("JSONRPC");
            assertThat(iface.url()).isEqualTo("https://gateway.example.com/a2a/wealth-workflow");
        });
        assertThat(ephemeral.capabilities().streaming()).isTrue();
    }

    // ── 出站：信封拆包 / Header / URL ──

    @Test
    void callOutcomePostsEnvelopePartsToGatewayA2AUrlWithHeaders() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());

            String sseBody = sseFrame(new TaskStatusUpdateEvent("task-1",
                    status(TaskState.TASK_STATE_COMPLETED, "done"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            Map<String, Object> rawAttachment = new java.util.LinkedHashMap<>();
            rawAttachment.put("kind", "raw");
            rawAttachment.put("bytesBase64", "aGVsbG8=");
            rawAttachment.put("filename", "doc.txt");
            rawAttachment.put("mediaType", "text/plain");
            String envelope = OBJECT_MAPPER.writeValueAsString(Map.of(
                    "query", "推荐理财",
                    "structured", Map.of("intent", "wealth_recommendation", "entityId", "L-2026-001"),
                    "parts", List.of(rawAttachment)));
            RemoteCall call = new RemoteCall("wealth-workflow", envelope, "ctx-1", null,
                    Map.of("headers", Map.of("userid", "u-42")));

            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            wireMock.verify(postRequestedFor(urlPathMatching("/a2a/wealth-workflow"))
                    .withHeader("token", equalTo("tok-abc"))
                    .withHeader("userid", equalTo("u-42")));
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("done");

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            // C4: 认证材料只经 HTTP Header 传递，不落 body 全文（源 L2 §3.5）
            assertThat(body).doesNotContain("tok-abc").doesNotContain("u-42");
            JsonNode params = OBJECT_MAPPER.readTree(body).path("params");
            assertThat(params.path("message").path("role").asText()).isEqualTo("ROLE_USER");
            assertThat(params.path("message").path("contextId").asText()).isEqualTo("ctx-1");
            JsonNode parts = params.path("message").path("parts");
            assertThat(parts.get(0).path("text").asText()).isEqualTo("推荐理财");
            assertThat(parts.get(1).has("raw")).isTrue();
            assertThat(parts.get(1).path("raw").asText()).isEqualTo("aGVsbG8=");
            assertThat(parts.get(2).path("data").path("intent").asText()).isEqualTo("wealth_recommendation");
            assertThat(parts.get(2).path("data").path("entityId").asText()).isEqualTo("L-2026-001");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeWithoutTargetMappingPostsToSessionStartPath() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            // target 未配置（intent-mapping 为空）：URL 直接 baseUrl + jsonRpcPath 原样拼接，
            // 不按 agentId 替换占位 —— 网关 session-start 端点
            props.getTarget().getIntentMapping().clear();
            props.setJsonRpcPath("/a2a/SessionStart");
            props.setBaseUrl("http://localhost:" + wireMock.port());

            String sseBody = sseFrame(new TaskStatusUpdateEvent("task-1",
                    status(TaskState.TASK_STATE_COMPLETED, "done"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"推荐理财\",\"structured\":{}}",
                    "ctx-1", null, Map.of("headers", Map.of("userid", "u-42")));

            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            wireMock.verify(postRequestedFor(urlPathMatching("/a2a/SessionStart"))
                    .withHeader("token", equalTo("tok-abc")));
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("done");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeFallsBackToTextPartForNonEnvelopeMessage() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    status(TaskState.TASK_STATE_COMPLETED, "done"), "ctx-1", Map.of())))));

            // 子代理扁平 JSON：无 structured/parts 键 → 非信封，整串 TextPart
            RemoteCall call = new RemoteCall("risk-agent", "{\"query\":\"x\",\"intent\":\"y\"}", "c-1", null, Map.of());
            caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS);

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            JsonNode parts = OBJECT_MAPPER.readTree(body).path("params").path("message").path("parts");
            assertThat(parts.get(0).path("text").asText()).isEqualTo("{\"query\":\"x\",\"intent\":\"y\"}");
            assertThat(parts.size()).isEqualTo(1);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeFailsWhenEnvelopeQueryIsNotPlainString() {
        props.setBaseUrl("http://localhost:1");
        String envelope = "{\"query\":{\"intent\":\"x\"},\"structured\":{\"intent\":\"x\"}}";
        RemoteCall call = new RemoteCall("wealth-workflow", envelope, "c-1", null, Map.of());

        assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver())
                .get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_QUERY_MIXED");
    }

    @Test
    void callOutcomeFailsExplicitlyNotByNpeOnNullPart() {
        props.setBaseUrl("http://localhost:1");
        // parts:[null] 是畸形附件描述：应走失败快速路径（failedFuture + UNSUPPORTED_PART_KIND），
        // 而非同步 NPE 逃逸出 callOutcome（issue #270）
        String envelope = "{\"query\":\"q\",\"structured\":{\"i\":\"x\"},\"parts\":[null]}";
        RemoteCall call = new RemoteCall("wealth-workflow", envelope, "c-1", null, Map.of());

        assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver())
                .get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_UNSUPPORTED_PART_KIND");
    }

    @Test
    void callOutcomeFailsFastWithoutToken() {
        props.setToken(null);
        RemoteCall call = new RemoteCall("w", "m", "c-1", null, Map.of());
        assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("token is not configured");
    }

    // ── 入站 SSE：chunk 归属门控与终态收敛 ──

    @Test
    void callOutcomePrefersStreamedEdpaProcessArtifactOverStatusText() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1",
                    artifact("art-1", "流式业务内容"), "ctx-1", false, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_COMPLETED, "状态文本"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("流式业务内容");
            assertThat(observer.artifacts).hasSize(1);
            assertThat(observer.artifacts.get(0).artifact().parts())
                    .singleElement().asInstanceOf(InstanceOfAssertFactories.type(TextPart.class))
                    .satisfies(tp -> assertThat(tp.text()).isEqualTo("流式业务内容"));
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeAccumulatesAppendedArtifactChunks() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1",
                    artifact("art-1", "第一段"), "ctx-1", false, false, Map.of()))
                    + sseFrame(new TaskArtifactUpdateEvent("task-1",
                            artifact("art-1", "第二段"), "ctx-1", true, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_COMPLETED, "状态文本"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            RemoteCallOutcome outcome = caller().callOutcome(call, new CapturingObserver())
                    .get(10, TimeUnit.SECONDS);

            // append=true 时同 artifactId 追加；终态取最后更新的 artifactId 累计文本
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("第一段第二段");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeBlankArtifactDoesNotWipeStreamedContent() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            // 第二个 artifact 与第一个同 artifactId 但仅含 FilePart：分类 EDPA_PROCESS，extract 为 ""，
            // 不得抹掉先前非空流式内容（LLD §5.2 append 语义）；Task 快照按 artifactId 合并，
            // 同 id 才能让"覆盖即丢"的旧缺陷在终态收敛处暴露。
            Artifact fileOnly = new Artifact("art-1", null, null,
                    List.of(new FilePart(new FileWithUri("application/pdf", "doc.pdf",
                            "https://example.com/doc.pdf"))),
                    Map.of(), List.of());
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1",
                    artifact("art-1", "业务内容"), "ctx-1", false, false, Map.of()))
                    + sseFrame(new TaskArtifactUpdateEvent("task-1", fileOnly, "ctx-1", false, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_COMPLETED, "状态文本"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer)
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("业务内容");
            assertThat(observer.artifacts).hasSize(2);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeIgnoresFrontendOnlyArtifactForResult() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1",
                    emptyArtifact("art-empty"), "ctx-1", false, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_COMPLETED, "状态文本"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            // 全空 chunk 透传前端（observer 收到），但不补写为业务结果
            assertThat(outcome.result()).isEqualTo("状态文本");
            assertThat(observer.artifacts).hasSize(1);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomePrefersTaskSnapshotOverStreamedArtifacts() throws Exception {
        // SDK fork 的 ClientTaskManager 按流单例持有 currentTask：全量 Task 帧只能作为流内首帧，
        // artifact/status 更新之后紧跟 Task 帧会被 saveTaskEvent(Task) 抛 "Task is already set" 拒绝，
        // 因此"流式内容 + 终态快照同时非空"的优先级只能在 completeFinalTaskOutcome 接缝直接验证。
        // 快照 artifact 的 answer 信封（intent_id）必须按原文胜出（LLD §5.1 rule 3/4）。
        String answerEnvelope = "{\"type\":\"answer\",\"intent_id\":\"i-1\",\"content\":\"快照答案\"}";
        EdpaA2aGatewayRemoteAgentCaller.ArtifactTextAccumulator accumulator =
                new EdpaA2aGatewayRemoteAgentCaller.ArtifactTextAccumulator();
        accumulator.update("art-1", "流式进展", false);
        CompletableFuture<RemoteCallOutcome> result = new CompletableFuture<>();
        caller().completeFinalTaskOutcome("task-1",
                status(TaskState.TASK_STATE_COMPLETED, "状态文本"),
                task("task-1", status(TaskState.TASK_STATE_COMPLETED, "状态文本"),
                        List.of(artifact("art-1", answerEnvelope))),
                result, accumulator);

        RemoteCallOutcome outcome = result.get(10, TimeUnit.SECONDS);
        assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        // 终态 Task 快照优先于流式累积内容；answer 信封原样返回（intent_id 保留）
        assertThat(outcome.result()).isEqualTo(answerEnvelope);
    }

    @Test
    void callOutcomeFallsBackToTextPartForStrayPartsKeyWithoutQuery() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    status(TaskState.TASK_STATE_COMPLETED, "done"), "ctx-1", Map.of())))));

            // 子代理业务载荷恰好带 "parts" 键但非数组、无 query：
            // 形状不符 → 非信封 → 整串 TextPart 回退，而非 QUERY_MIXED 硬失败
            String payload = "{\"parts\":\"not-an-array\",\"intent\":\"y\"}";
            RemoteCall call = new RemoteCall("risk-agent", payload, "c-1", null, Map.of());
            caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS);

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            JsonNode parts = OBJECT_MAPPER.readTree(body).path("params").path("message").path("parts");
            assertThat(parts.size()).isEqualTo(1);
            assertThat(parts.get(0).path("text").asText()).isEqualTo(payload);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeFailedPropagatesFailureDescriptorFromStatusMetadata() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            AgentFailureDescriptor descriptor = new AgentFailureDescriptor("EDPA_REMOTE_BUSINESS_FAILURE", 4000, true);
            Message failedMessage = Message.builder(agentMessage("失败原因"))
                    .metadata(Map.of(A2aErrorMetadata.KEY, A2aErrorMetadata.encode(descriptor)))
                    .build();
            String sseBody = sseFrame(new TaskStatusUpdateEvent("task-1",
                    new TaskStatus(TaskState.TASK_STATE_FAILED, failedMessage, null), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            RemoteCallOutcome outcome = caller().callOutcome(call, new CapturingObserver())
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(outcome.result()).isEqualTo("失败原因");
            assertThat(outcome.remoteFailure()).isNotNull();
            assertThat(outcome.remoteFailure().code()).isEqualTo("EDPA_REMOTE_BUSINESS_FAILURE");
            assertThat(outcome.remoteFailure().numericCode()).isEqualTo(4000);
            assertThat(outcome.remoteFailure().isRetryable()).isTrue();
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeFailedPrefersStatusMessageOverPriorArtifact() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1",
                    artifact("art-1", "先前业务内容"), "ctx-1", false, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_FAILED, "失败原因"), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody(sseBody)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            RemoteCallOutcome outcome = caller().callOutcome(call, new CapturingObserver())
                    .get(10, TimeUnit.SECONDS);

            // LLD §5.1 rule 2：FAILED 的 status message 优先于先前 artifact
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(outcome.result()).isEqualTo("失败原因");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeInputRequiredSurfacesPrompt() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    status(TaskState.TASK_STATE_INPUT_REQUIRED, "请补充资料"), "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            RemoteCallOutcome outcome = caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            assertThat(outcome.inputPrompt()).isEqualTo("请补充资料");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeTimesOutWithoutTerminalEvent() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setCallTimeoutSeconds(1L);
            // 用 chunked dribble 保持 SSE 连接打开超过 callTimeoutSeconds，
            // 否则网关正常关流会先触发 completeOnStreamEnd 而不是 orTimeout。
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskArtifactUpdateEvent("task-1",
                                    artifact("art-1", "工作内容"), "ctx-1", false, true, Map.of())))
                            .withChunkedDribbleDelay(2, 4000)));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        } finally {
            wireMock.stop();
        }
    }

    // ── Issue 262: 下游 HTTP 4xx/5xx 必须显式失败而非悬挂至 orTimeout ──

    @Test
    void callOutcomeDownstream4xxFailsExplicitlyNotByTimeout() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setCallTimeoutSeconds(2L);
            // 下游明确拒绝：HTTP 400 + JSON 错误体。SDK 流式路径只对 401/403 调 error 回调，
            // 400 时错误体被当普通 SSE 行吞掉——若不修复，future 悬挂至 callTimeoutSeconds 抛
            // TimeoutException；修复后应快速以 A2AClientException 显式失败。
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withStatus(400)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"error\":{\"code\":-32000,\"message\":\"invalid parameters\"}}")));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasRootCauseInstanceOf(A2AClientException.class)
                    .hasMessageContaining("400");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeDownstream401FailsExplicitly() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setCallTimeoutSeconds(2L);
            // 401/403 是 SDK 原生就显式失败的路径；包装后的 httpClient 必须保持同等快速失败
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withStatus(401)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"error\":{\"code\":-32001,\"message\":\"unauthenticated\"}}")));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasRootCauseInstanceOf(A2AClientException.class)
                    .hasMessageContaining("401");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeDownstream5xxFailsExplicitlyNotByTimeout() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            props.setCallTimeoutSeconds(2L);
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withStatus(500)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"error\":{\"code\":-32603,\"message\":\"internal error\"}}")));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            assertThatThrownBy(() -> caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasRootCauseInstanceOf(A2AClientException.class)
                    .hasMessageContaining("500");
        } finally {
            wireMock.stop();
        }
    }

    // ── Issue 263: AUTH_REQUIRED 是「需要认证/授权」而非「等待用户输入」──

    @Test
    void callOutcomeAuthRequiredIsNotSilentlyMappedToInputRequired() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    status(TaskState.TASK_STATE_AUTH_REQUIRED, "token 已过期，请重新认证"),
                                    "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            RemoteCallOutcome outcome = caller().callOutcome(call, new CapturingObserver()).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_AUTH_REQUIRED);
            // 独立认证类别，绝不折叠为 INPUT_REQUIRED（上层不得据此索要用户输入）
            assertThat(outcome.resultCategory()).isEqualTo("REMOTE_AUTH_REQUIRED");
            // 不套用 input prompt 语义，透出下游认证文案
            assertThat(outcome.inputPrompt()).isNull();
            assertThat(outcome.result()).isEqualTo("token 已过期，请重新认证");
        } finally {
            wireMock.stop();
        }
    }

    // ── E1: WORKING 透传不结束（非终态，observer 收到状态但 future 不完成）──

    @Test
    void callOutcomeWorkingPassesThroughWithoutTerminating() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            // E1: WORKING 是非终态——透传给 observer，但不结束调用；后续 COMPLETED 终态才结束。
            // 用两个完整帧（不能 chunked dribble，否则首帧被拆坏无法解析）。
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                            status(TaskState.TASK_STATE_WORKING, "处理中"), "ctx-1", Map.of()))
                                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                                            status(TaskState.TASK_STATE_COMPLETED, "完成"), "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("wealth-workflow", "{\"query\":\"q\",\"structured\":{\"intent\":\"i\"}}",
                    "c-1", null, Map.of());
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller().callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            // WORKING 被透传（第一个状态），且不因 WORKING 结束——由后续 COMPLETED 终态结束
            assertThat(observer.statuses).hasSize(2);
            assertThat(observer.statuses.get(0).status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        } finally {
            wireMock.stop();
        }
    }
}
