/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.A2AGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Unit tests for {@link A2AGatewayRemoteAgentCaller}, covering header
 * propagation, ephemeral card construction, and streaming JSON-RPC
 * {@code SendStreamingMessage} dispatch against a WireMock-hosted A2A
 * gateway.
 *
 * <p>SSE frames are serialized with the A2A SDK's own
 * {@code JsonUtil.toJson(new SendStreamingMessageResponse(...))} (same
 * approach as event-bus's {@code A2aForwardingDeliveryPortMockWebServerTest}),
 * so the bytes the real {@code JSONRPCTransport} parses match a real
 * streaming gateway's output.
 *
 * @since 0.1.0
 */
class A2AGatewayRemoteAgentCallerTest {
    private A2AGatewayProperties props;
    private A2AGatewayCardResolver resolver;

    @BeforeEach
    void setUp() {
        props = new A2AGatewayProperties();
        props.setEnabled(true);
        props.setBaseUrl("https://gateway.example.com");
        props.setToken("tok-abc");
        resolver = new A2AGatewayCardResolver(props);
    }

    /**
     * Builds one SSE frame ({@code event:jsonrpc / data:<json-rpc>}) carrying
     * the given streaming event, exactly what a streaming A2A gateway emits
     * per response chunk.
     *
     * @param event the streaming event payload
     * @return the wire bytes of one SSE frame
     * @throws JsonProcessingException when the streaming event fails to serialize as JSON
     */
    private static String sseFrame(StreamingEventKind event) throws JsonProcessingException {
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
    }

    private static Artifact artifact(String artifactId, String text) {
        return new Artifact(artifactId, null, null, List.of(new TextPart(text)), Map.of(), List.of());
    }

    private static TaskStatus status(TaskState state, String text) {
        return new TaskStatus(state, text == null ? null : agentMessage(text), null);
    }

    private static Message agentMessage(String text) {
        return Message.builder()
                .role(Message.Role.ROLE_AGENT)
                .contextId("ctx-1")
                .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart(text)))
                .build();
    }

    private static Task task(String taskId, TaskStatus status, List<Artifact> artifacts) {
        return Task.builder()
                .id(taskId)
                .contextId("ctx-1")
                .status(status)
                .artifacts(artifacts)
                .build();
    }

    @Test
    void buildHeadersIncludesTokenAndUserId() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        Map<String, String> headers = caller.buildHeaders("u-42");

        assertThat(headers).containsEntry("token", "tok-abc");
        assertThat(headers).containsEntry("userid", "u-42");
        assertThat(headers).hasSize(2);
    }

    @Test
    void buildHeadersOmitsUserIdWhenAbsent() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        Map<String, String> headers = caller.buildHeaders(null);

        assertThat(headers).containsEntry("token", "tok-abc");
        assertThat(headers).doesNotContainKey("userid");
        assertThat(headers).hasSize(1);
    }

    @Test
    void ephemeralCardUsesUppercaseJsonrpcProtocolBindingAndStreaming() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);
        AgentCard card = caller.buildEphemeralCard("agent_card_l2",
                "https://gateway.example.com/a2a/agent_card_l2");

        assertThat(card.supportedInterfaces()).hasSize(1);
        AgentInterface iface = card.supportedInterfaces().get(0);
        assertThat(iface.protocolBinding()).isEqualTo("JSONRPC");
        assertThat(iface.url()).isEqualTo("https://gateway.example.com/a2a/agent_card_l2");
        assertThat(card.capabilities().streaming()).isTrue();
    }

    @Test
    void resolveUserIdReadsUpstreamUseridFromMetadataHeaders() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        assertThat(caller.resolveUserId(new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                Map.of("headers", Map.of("userid", "u-42", "token", "tok-abc")))))
                .contains("u-42");
    }

    @Test
    void resolveUserIdMatchesSourceHeaderCaseInsensitively() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        assertThat(caller.resolveUserId(new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                Map.of("headers", Map.of("USERID", "u-7")))))
                .contains("u-7");
    }

    @Test
    void resolveUserIdUsesConfiguredSourceHeaderName() {
        props.setUseridSourceHeader("x-custom-uid");
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        assertThat(caller.resolveUserId(new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                Map.of("headers", Map.of("x-custom-uid", "u-9", "userid", "ignored")))))
                .contains("u-9");
    }

    @Test
    void resolveUserIdIgnoresLegacyUserIdMetadataKey() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        // 严格模式：metadata 顶层的 userId（源自 ServeRequest.getUserId()）不再作为出站 userid 来源
        assertThat(caller.resolveUserId(new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                Map.of("userId", "u-42"))))
                .isEmpty();
    }

    @Test
    void resolveUserIdEmptyWhenHeadersAbsentOrValueBlank() {
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        assertThat(caller.resolveUserId(new RemoteCall("a", "m", "c", null, Map.of())))
                .isEmpty();
        assertThat(caller.resolveUserId(new RemoteCall("a", "m", "c", null,
                Map.of("headers", Map.of("other", "x")))))
                .isEmpty();
        assertThat(caller.resolveUserId(new RemoteCall("a", "m", "c", null,
                Map.of("headers", Map.of("userid", "  ")))))
                .isEmpty();
    }

    @Test
    void resolveUserIdDisabledWhenSourceHeaderConfigBlank() {
        props.setUseridSourceHeader("  ");
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        assertThat(caller.resolveUserId(new RemoteCall("a", "m", "c", null,
                Map.of("headers", Map.of("userid", "u-42")))))
                .isEmpty();
    }

    @Test
    void callOutcomePostsToGatewayA2AUrlWithRequiredHeaders() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            int port = wireMock.port();
            props.setBaseUrl("http://localhost:" + port);
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

            Artifact artifact = artifact("art-1", "转调下游执行成功");
            // 流式序列：先 artifact 帧，再终态 status-update 帧（整帧 Task 会与
            // 已建立的 task 状态冲突，SDK 报 "Task is already set"）。
            String sseBody = sseFrame(new TaskArtifactUpdateEvent("task-1", artifact, "ctx-1",
                    false, true, Map.of()))
                    + sseFrame(new TaskStatusUpdateEvent("task-1",
                            status(TaskState.TASK_STATE_COMPLETED, "转调下游执行成功"),
                            "ctx-1", Map.of()));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseBody)));

            RemoteCall call = new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                    Map.of("headers", Map.of("userid", "u-42")));
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller.callOutcome(call, observer)
                    .get(10, TimeUnit.SECONDS);

            wireMock.verify(postRequestedFor(urlPathMatching("/a2a/agent_card_l2"))
                    .withHeader("token", equalTo("tok-abc"))
                    .withHeader("userid", equalTo("u-42"))
                    .withHeader("Content-Type", equalTo("application/json")));

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("转调下游执行成功");
            assertThat(observer.artifacts).singleElement().satisfies(update -> {
                assertThat(update.taskId()).isEqualTo("task-1");
                assertThat(update.artifact().artifactId()).isEqualTo("art-1");
                assertThat(update.append()).isFalse();
                assertThat(update.lastChunk()).isTrue();
            });
            assertThat(observer.statuses).extracting(update -> update.status().state())
                    .containsExactly(TaskState.TASK_STATE_COMPLETED);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeSendsJsonRpcSendEnvelope() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            int port = wireMock.port();
            props.setBaseUrl("http://localhost:" + port);
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-1",
                                    status(TaskState.TASK_STATE_COMPLETED, null), "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("agent_card_l2", "订酒店", "c-1", null,
                    Map.of("trace", "abc"));
            CapturingObserver observer = new CapturingObserver();
            caller.callOutcome(call, observer).get(10, TimeUnit.SECONDS);

            // The SDK generates UUIDs for id/messageId/contextId; assert only on stable fields.
            // Outbound always uses the streaming JSON-RPC method.
            wireMock.verify(postRequestedFor(urlPathMatching("/a2a/agent_card_l2"))
                    .withRequestBody(containing("\"method\":\"SendStreamingMessage\""))
                    .withRequestBody(containing("\"role\":\"ROLE_USER\""))
                    .withRequestBody(containing("\"text\":\"订酒店\""))
                    .withRequestBody(containing("\"metadata\":{\"trace\":\"abc\"}")));
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeCompletesWithInputRequiredForInterruptedTask() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            int port = wireMock.port();
            props.setBaseUrl("http://localhost:" + port);
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(new TaskStatusUpdateEvent("task-99",
                                    status(TaskState.TASK_STATE_INPUT_REQUIRED, "请提供入住日期"),
                                    "ctx-1", Map.of())))));

            RemoteCall call = new RemoteCall("agent_card_l2", "订酒店", "c-1", null, null);
            CapturingObserver observer = new CapturingObserver();
            RemoteCallOutcome outcome = caller.callOutcome(call, observer)
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            assertThat(outcome.inputPrompt()).isEqualTo("请提供入住日期");
            assertThat(outcome.remoteTaskId()).isEqualTo("task-99");
            assertThat(observer.statuses).singleElement().satisfies(update -> {
                assertThat(update.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
                assertThat(update.status().message()).isNotNull();
            });
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void callOutcomeFailsFastWhenTokenMissing() {
        props.setToken(null);
        A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);

        RemoteCall call = new RemoteCall("agent_card_l2", "hi", "c-1", null, null);
        CapturingObserver observer = new CapturingObserver();
        CompletableFuture<RemoteCallOutcome> future = caller.callOutcome(call, observer);

        assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("token is not configured");
    }

    private static final class CapturingObserver implements EventObserver {
        final List<TaskStatusUpdateEvent> statuses = new ArrayList<>();
        final List<TaskArtifactUpdateEvent> artifacts = new ArrayList<>();

        @Override
        public void onStatus(TaskStatusUpdateEvent event) {
            statuses.add(event);
        }

        @Override
        public void onArtifact(TaskArtifactUpdateEvent event) {
            artifacts.add(event);
        }
    }

    @Test
    void callOutcomePreservesIntentEnvelopeForClientSideToolCalling() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);
            String envelope = "{\"type\":\"answer\",\"payload\":{\"output\":\"转调下游执行成功\"},"
                    + "\"intent_id\":\"intent-hotel\"}";
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(task("task-1",
                                    status(TaskState.TASK_STATE_COMPLETED, null),
                                    List.of(artifact("art-1", envelope)))))));

            RemoteCallOutcome outcome = caller.callOutcome(
                    new RemoteCall("agent_card_l2", "订酒店", "c-1", null, Map.of()),
                    new CapturingObserver()).get(10, TimeUnit.SECONDS);

            assertThat(outcome.result()).isEqualTo(envelope);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void completedTaskWithoutArtifactsUsesStatusMessage() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(task("task-1",
                                    status(TaskState.TASK_STATE_COMPLETED, "status result"),
                                    List.of())))));

            RemoteCallOutcome outcome = caller.callOutcome(
                    new RemoteCall("status-agent", "hello", "ctx-1", null, Map.of()), new CapturingObserver())
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("status result");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void failedTaskStatusMessageOverridesEarlierArtifact() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(task("task-1",
                                    status(TaskState.TASK_STATE_FAILED, "declined"),
                                    List.of(artifact("art-1", "premature")))))));

            RemoteCallOutcome outcome = caller.callOutcome(
                    new RemoteCall("failed-agent", "hello", "ctx-1", null, Map.of()), new CapturingObserver())
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(outcome.result()).isEqualTo("declined");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void acceptsTasklessMessageWithoutSyntheticEvents() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            props.setBaseUrl("http://localhost:" + wireMock.port());
            A2AGatewayRemoteAgentCaller caller = new A2AGatewayRemoteAgentCaller(props, resolver);
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse()
                            .withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(Message.builder()
                                    .role(Message.Role.ROLE_AGENT)
                                    .contextId("context-1")
                                    .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(
                                            new TextPart("hello "), new TextPart("world")))
                                    .build()))));
            CapturingObserver observer = new CapturingObserver();

            RemoteCallOutcome outcome = caller.callOutcome(
                    new RemoteCall("message-agent", "hello", "conversation-1", null, Map.of()), observer)
                    .get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.remoteTaskId()).isNull();
            assertThat(outcome.result()).isEqualTo("hello world");
            assertThat(observer.statuses).isEmpty();
            assertThat(observer.artifacts).isEmpty();
        } finally {
            wireMock.stop();
        }
    }
}
