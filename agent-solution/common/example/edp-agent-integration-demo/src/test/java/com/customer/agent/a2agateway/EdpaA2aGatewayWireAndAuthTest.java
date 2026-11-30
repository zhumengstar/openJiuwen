/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.a2agateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayCardResolver;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayMessageBuilder;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayRemoteAgentCaller;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 出站 wire 格式 + Header/认证隔离交叉验证（D/C 族）：query 只进 TextPart.text、
 * intent 只进 DataPart.data、token/userid 只经 HTTP Header、认证材料不落 body。
 * 与 {@link EdpaA2aGatewayOutboundFailureTest}（错误面）、
 * {@link EdpaA2aGatewaySseConvergenceTest}（终态面）三面交叉。
 */
class EdpaA2aGatewayWireAndAuthTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final EventObserver NOOP_OBSERVER = new EventObserver() {
        @Override
        public void onStatus(TaskStatusUpdateEvent event) {
        }

        @Override
        public void onArtifact(TaskArtifactUpdateEvent event) {
        }
    };

    private static EdpaA2aGatewayRemoteAgentCaller newCaller(EdpaA2aGatewayProperties props) {
        return new EdpaA2aGatewayRemoteAgentCaller(props,
                new EdpaA2aGatewayCardResolver(props), new EdpaA2aGatewayMessageBuilder(),
                new EdpaA2aChunkClassifier());
    }

    private static EdpaA2aGatewayProperties propsPointingTo(WireMockServer wireMock) {
        EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://localhost:" + wireMock.port());
        props.setToken("tok-abc");
        props.setJsonRpcPath("/a2a/SessionStart");
        return props;
    }

    private static String completedSse() throws Exception {
        Message msg = Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart("完成"))).build();
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1",
                new TaskStatusUpdateEvent("task-77",
                        new TaskStatus(TaskState.TASK_STATE_COMPLETED, msg, null), "ctx-1", Map.of())))
                + "\n\n";
    }

    @Test
    void queryGoesToTextPartAndIntentGoesToDataPart() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(completedSse())));

            RemoteCall call = new RemoteCall("wealth-workflow",
                    "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                    "ctx-1", "task-77", Map.of());
            newCaller(propsPointingTo(wireMock)).callOutcome(call, NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            JsonNode parts = OBJECT_MAPPER
                    .readTree(wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString())
                    .path("params").path("message").path("parts");
            assertThat(parts.get(0).path("text").asText()).isEqualTo("推荐理财");
            assertThat(parts.get(parts.size() - 1).path("data").path("intent").asText())
                    .isEqualTo("wealth_recommendation");
            // 禁止把 intent 混拼进 text
            assertThat(parts.get(0).path("text").asText()).doesNotContain("wealth_recommendation");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void tokenAndUseridGoThroughHttpHeadersOnly() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(completedSse())));

            // metadata 里 headers.userid 模拟 ingress 捕获的上游 header（大小写任意源）
            RemoteCall call = new RemoteCall("wealth-workflow",
                    "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                    "ctx-1", "task-77", Map.of("headers", Map.of("UserID", "u12345")));

            newCaller(propsPointingTo(wireMock)).callOutcome(call, NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            var request = wireMock.getAllServeEvents().get(0).getRequest();
            assertThat(request.getHeader("token")).isEqualTo("tok-abc");
            assertThat(request.getHeader("userid")).isEqualTo("u12345");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void authMaterialIsNotLeakedIntoBody() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(completedSse())));

            RemoteCall call = new RemoteCall("wealth-workflow",
                    "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                    "ctx-1", "task-77", Map.of("headers", Map.of("userid", "u12345")));

            newCaller(propsPointingTo(wireMock)).callOutcome(call, NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            String body = wireMock.getAllServeEvents().get(0).getRequest().getBodyAsString();
            assertThat(body).doesNotContain("tok-abc").doesNotContain("u12345");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void missingUseridSourceOmitsHeader() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(completedSse())));

            // metadata 无 headers.userid → 下游不得收到 userid header（C3：源缺失不发送）
            RemoteCall call = new RemoteCall("wealth-workflow",
                    "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                    "ctx-1", "task-77", Map.of());

            newCaller(propsPointingTo(wireMock)).callOutcome(call, NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            var request = wireMock.getAllServeEvents().get(0).getRequest();
            assertThat(request.getHeader("userid")).isNull();
            assertThat(request.getHeader("token")).isEqualTo("tok-abc");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void missingTokenFailsFastBeforeAnyRequest() {
        EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://localhost:1");
        props.setToken("");  // 空 token
        props.setJsonRpcPath("/a2a/SessionStart");

        CompletableFuture<?> future = newCaller(props).callOutcome(
                new RemoteCall("w", "{\"query\":\"x\"}", "c-1", null, Map.of()), NOOP_OBSERVER);

        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .satisfies(ex -> assertThat(ex.getCause()).hasMessageContaining("token is not configured"));
    }
}