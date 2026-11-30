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
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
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
import java.util.concurrent.TimeoutException;

/**
 * A2A 网关终态面交叉验证扩展（G 族）：补齐 INPUT_REQUIRED / AUTH_REQUIRED /
 * REJECTED / CANCELED 终态、Task 快照事件、MessageEvent、answer envelope
 * intent_id 保留、QUERY_MIXED 混拼 fail-fast、FAILED 优先级。
 *
 * <p>与 {@link EdpaA2aGatewayOutboundFailureTest}（下游错误面）、
 * {@link EdpaA2aGatewaySseConvergenceTest}（COMPLETED/FAILED/无终态面）、
 * {@link EdpaA2aGatewayWireAndAuthTest}（wire+Header 面）、
 * {@link EdpaA2aGatewayChunkRoutingTest}（chunk 归属面）多面交叉，寻找
 * edp-agent-java 网关链路的剩余 bug。</p>
 */
class EdpaA2aGatewayTerminalStateTest {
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
                .parts(List.<Part<?>>of(new TextPart(text))).build();
    }

    private static TaskStatusUpdateEvent statusUpdate(TaskState state, String text) {
        return new TaskStatusUpdateEvent("task-77",
                new TaskStatus(state, agentMessage(text), null), "ctx-1", Map.of());
    }

    private static String sseFrame(StreamingEventKind event) throws Exception {
        return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
    }

    private static Artifact textArtifact(String id, String text) {
        return Artifact.builder().artifactId(id).parts(List.<Part<?>>of(new TextPart(text))).build();
    }

    // ---------------------------------------------------------------------
    // 1. INPUT_REQUIRED：等待用户输入，须完成（非异常、非悬挂），且带输入提示
    // ---------------------------------------------------------------------
    @Test
    void inputRequiredCompletesWithPromptNotFailure() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(statusUpdate(TaskState.TASK_STATE_INPUT_REQUIRED, "请补充身份证号")))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            assertThat(outcome.resultCategory()).isEqualTo("INPUT_REQUIRED");
            assertThat(outcome.result()).isNull();
            assertThat(outcome.inputPrompt()).isEqualTo("请补充身份证号");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 2. AUTH_REQUIRED：认证失败，不得被静默降级为「等待用户输入」
    // ---------------------------------------------------------------------
    @Test
    void authRequiredIsNotSilentlyMappedToInputRequired() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(statusUpdate(TaskState.TASK_STATE_AUTH_REQUIRED, "需要认证")))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            // state 原样保留（isInterrupted 分支用 state 原值 complete）
            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_AUTH_REQUIRED);
            // 缺陷断言：认证失败（AUTH_REQUIRED）不应被归类为「等待用户输入」（INPUT_REQUIRED）
            assertThat(outcome.resultCategory())
                    .as("AUTH_REQUIRED 被 isInterrupted() 笼统降级为 INPUT_REQUIRED")
                    .isNotEqualTo("INPUT_REQUIRED");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 3. REJECTED / CANCELED：终态映射
    // ---------------------------------------------------------------------
    @Test
    void rejectedMapsToRemoteRejected() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(statusUpdate(TaskState.TASK_STATE_REJECTED, "请求被拒绝")))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_REJECTED);
            assertThat(outcome.resultCategory()).isEqualTo("REMOTE_REJECTED");
            assertThat(outcome.result()).isEqualTo("请求被拒绝");
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void canceledMapsToRemoteCanceled() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(statusUpdate(TaskState.TASK_STATE_CANCELED, "任务已取消")))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_CANCELED);
            assertThat(outcome.resultCategory()).isEqualTo("REMOTE_CANCELED");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 4. FAILED：状态消息优先于先前 artifact（LLD §5.1 rule 2）
    // ---------------------------------------------------------------------
    @Test
    void failedStatusMessageOverridesPriorArtifact() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            String artifactFrame = sseFrame(TaskArtifactUpdateEvent.builder()
                    .taskId("task-77").artifact(textArtifact("a-1", "部分结果")).contextId("ctx-1")
                    .append(false).lastChunk(false).metadata(Map.of()).build());
            String failedFrame = sseFrame(statusUpdate(TaskState.TASK_STATE_FAILED, "业务处理失败"));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(artifactFrame + failedFrame)));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(outcome.resultCategory()).isEqualTo("REMOTE_BUSINESS_FAILURE");
            assertThat(outcome.result()).isEqualTo("业务处理失败");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 5. COMPLETED：流式 EDPA_PROCESS chunk append 累积为最终结果
    // ---------------------------------------------------------------------
    @Test
    void completedAccumulatesStreamedChunks() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            String chunk1 = sseFrame(TaskArtifactUpdateEvent.builder()
                    .taskId("task-77").artifact(textArtifact("a-1", "理")).contextId("ctx-1")
                    .append(true).lastChunk(false).metadata(Map.of()).build());
            String chunk2 = sseFrame(TaskArtifactUpdateEvent.builder()
                    .taskId("task-77").artifact(textArtifact("a-1", "财")).contextId("ctx-1")
                    .append(true).lastChunk(false).metadata(Map.of()).build());
            String completed = sseFrame(statusUpdate(TaskState.TASK_STATE_COMPLETED, ""));
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(chunk1 + chunk2 + completed)));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("理财");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 6. Task 快照 COMPLETED：终态 Task 快照的 artifact 文本被提取（LLD §5.1 rule 3）
    // ---------------------------------------------------------------------
    @Test
    void taskSnapshotCompletedExtractsArtifactText() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            Task snapshot = Task.builder()
                    .id("task-77").contextId("ctx-1")
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED, agentMessage("完成"), null))
                    .artifacts(List.of(textArtifact("a-1", "理财方案")))
                    .build();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(snapshot))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.result()).isEqualTo("理财方案");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 7. answer envelope 带 intent_id：必须原样保留（LLD §5.1 rule 5）
    // ---------------------------------------------------------------------
    @Test
    void answerEnvelopeWithIntentIdPreservedVerbatim() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            String envelope = "{\"type\":\"answer\",\"intent_id\":\"wealth_recommendation\",\"content\":\"方案A\"}";
            Task snapshot = Task.builder()
                    .id("task-77").contextId("ctx-1")
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED, null, null))
                    .artifacts(List.of(textArtifact("a-1", envelope)))
                    .build();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(snapshot))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            // intent_id 必须原样保留，供客户端侧工具调用链路继续消费
            assertThat(outcome.result()).contains("intent_id").contains("wealth_recommendation");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 8. MessageEvent（无任务模式响应）：收敛为 COMPLETED
    // ---------------------------------------------------------------------
    @Test
    void messageEventCompletesAsCompleted() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            Message directReply = Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                    .parts(List.<Part<?>>of(new TextPart("直接回答"))).build();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                            .withBody(sseFrame(directReply))));

            RemoteCallOutcome outcome = newCaller(propsPointingTo(wireMock))
                    .callOutcome(envelopeCall(), NOOP_OBSERVER).get(10, TimeUnit.SECONDS);

            assertThat(outcome.remoteState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(outcome.resultCategory()).isEqualTo("COMPLETED");
            assertThat(outcome.result()).isEqualTo("直接回答");
        } finally {
            wireMock.stop();
        }
    }

    // ---------------------------------------------------------------------
    // 9. QUERY_MIXED 混拼信封：fail-fast，非悬挂（LLD §7.3）
    // ---------------------------------------------------------------------
    @Test
    void queryMixedEnvelopeFailsFastNotByTimeout() {
        EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://localhost:1");
        props.setToken("tok-abc");
        props.setJsonRpcPath("/a2a/SessionStart");
        EdpaA2aGatewayRemoteAgentCaller caller = newCaller(props);

        // query 是对象而非字符串 + structured 是对象 → envelope-shaped，但 query 非 textual
        RemoteCall mixed = new RemoteCall("wealth-workflow",
                "{\"query\":{\"x\":1},\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                "ctx-1", "task-77", Map.of());

        CompletableFuture<RemoteCallOutcome> future = caller.callOutcome(mixed, NOOP_OBSERVER);
        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .satisfies(ex -> {
                    Throwable cause = rootCause(ex);
                    assertThat(cause).isNotInstanceOf(TimeoutException.class);
                    assertThat(cause.getMessage()).contains("QUERY_MIXED");
                });
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cursor = t;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor;
    }
}
