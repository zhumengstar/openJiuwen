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

import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayCardResolver;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayMessageBuilder;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayRemoteAgentCaller;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;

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

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * SSE 终态收敛交叉验证（E 族）：COMPLETED 收敛、FAILED 状态消息优先、SSE 无终态
 * 不伪造完成。与 {@link EdpaA2aGatewayOutboundFailureTest}（下游错误面）互补，
 * 多面验证「终态/无终态」契约是否成立、是否藏 bug。
 */
class EdpaA2aGatewaySseConvergenceTest {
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

    private static RemoteCall envelopeCall() {
        return new RemoteCall("wealth-workflow",
                "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                "ctx-1", "task-77", Map.of());
    }

    private static Message agentMessage(String text) {
        return Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart(text))).build();
    }

    private static String sseFrame(StreamingEventKind event) throws Exception {
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
    }

    @Test
    void completedConvergesStatusCodeAndMessage() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-77",
                                    new TaskStatus(TaskState.TASK_STATE_COMPLETED, agentMessage("完成"), null),
                                    "ctx-1", Map.of())))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("完成");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void failedStatusMessageTakesPrecedence() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-77",
                                    new TaskStatus(TaskState.TASK_STATE_FAILED, agentMessage("下游业务失败"), null),
                                    "ctx-1", Map.of())))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(outcome.result()).isEqualTo("下游业务失败");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void emptyStreamWithoutTerminalDoesNotFakeCompletion() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            // 200 + 空 SSE：流立即结束，无任何终态事件
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream").withBody("")));

            EdpaA2aGatewayRemoteAgentCaller caller = newCaller(propsPointingTo(wireMock));
            assertThatThrownBy(() -> caller.callOutcome(envelopeCall(), NOOP_OBSERVER)
                    .get(10, TimeUnit.SECONDS))
                    .satisfies(ex -> {
                        Throwable cause = rootCause(ex);
                        assertThat(cause).isNotInstanceOf(TimeoutException.class);
                    });
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void nonTerminalThenStreamEndDoesNotFakeCompletion() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            String working = sseFrame(new TaskStatusUpdateEvent("task-77",
                    new TaskStatus(TaskState.TASK_STATE_WORKING, null, null), "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(working)));

            EdpaA2aGatewayRemoteAgentCaller caller = newCaller(propsPointingTo(wireMock));
            assertThatThrownBy(() -> caller.callOutcome(envelopeCall(), NOOP_OBSERVER)
                    .get(10, TimeUnit.SECONDS))
                    .satisfies(ex -> {
                        Throwable cause = rootCause(ex);
                        assertThat(cause).isNotInstanceOf(TimeoutException.class);
                    });
        } finally {
            wireMock.stop();
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cursor = t;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor;
    }
}