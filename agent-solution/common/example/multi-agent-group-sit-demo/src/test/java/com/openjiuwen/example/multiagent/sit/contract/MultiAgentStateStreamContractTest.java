/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSessionApi;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.core.ConversationHistory;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import io.qameta.allure.Feature;
import io.qameta.allure.Story;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Streaming and per-agent history contracts for the FEAT-031 multi-agent runtime.
 */
@Tag("component")
@Tag("multi-agent-controller")
@Tag("feat-031")
@Feature("FEAT-031: Studio DSL Java 承载")
class MultiAgentStateStreamContractTest {
    private static final String STREAM_TIMEOUT_ENV =
            "STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS";

    @Test
    @Story("MA-031-05-09: 09-a 多帧有序输出与结束帧终止")
    @DisplayName("流处理器按序输出多帧并以结束帧终止")
    void streamFramesRemainOrderedAndEndFrameTerminates() {
        StreamHandler handler = new StreamHandler();
        handler.onStream("ordered-1");
        handler.onStream("ordered-2");
        handler.onStream(StreamHandler.STREAM_END_FRAME);

        assertThat(drain(handler.streamOutput())).containsExactly("ordered-1", "ordered-2");
        assertThat(handler.isRunning()).isFalse();
    }

    @Test
    @Story("MA-031-05-09: 09-b 两次 send 的流处理器相互隔离")
    @DisplayName("独立流处理器不会混入另一 send 的 canary")
    void separateSendsDoNotMixStreamFrames() throws Exception {
        StandaloneRunner runner = startedRunner("stream-member", new CanaryStreamMember());
        StreamHandler firstHandler = new StreamHandler(5);
        StreamHandler secondHandler = new StreamHandler(5);
        try {
            CompletableFuture<List<Message>> first = runner.sendMessageAsync(
                    Map.of("canary", "first"), "stream-member", "control", firstHandler);
            CompletableFuture<List<Message>> second = runner.sendMessageAsync(
                    Map.of("canary", "second"), "stream-member", "control", secondHandler);

            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);

            assertThat(streamCanaries(drain(firstHandler.streamOutput())))
                    .containsExactly("first-1", "first-2")
                    .noneMatch(canary -> canary.startsWith("second-"));
            assertThat(streamCanaries(drain(secondHandler.streamOutput())))
                    .containsExactly("second-1", "second-2")
                    .noneMatch(canary -> canary.startsWith("first-"));
            assertThat(runner.messageQueue().size()).isZero();
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-09: 09-c 取消只清理目标流")
    @DisplayName("停止目标流会清空并丢弃其帧且不影响另一流")
    void stoppingOneHandlerCleansOnlyItsFrames() {
        StreamHandler cancelled = new StreamHandler();
        StreamHandler unaffected = new StreamHandler();
        cancelled.onStream("cancelled-pending");
        unaffected.onStream("unaffected-1");

        cancelled.stop();
        cancelled.onStream("cancelled-late");
        unaffected.onStream("unaffected-2");
        unaffected.onStream(StreamHandler.STREAM_END_FRAME);

        assertThat(cancelled.isRunning()).isFalse();
        assertThat(drain(cancelled.streamOutput())).isEmpty();
        assertThat(drain(unaffected.streamOutput()))
                .containsExactly("unaffected-1", "unaffected-2");
        assertThat(unaffected.isRunning()).isFalse();
    }

    @Test
    @Story("MA-031-05-10: 10-a 配置流超时返回稳定失败")
    @DisplayName("配置的无帧超时在有界窗口返回 STREAM_FRAME_TIMEOUT")
    void configuredNoFrameTimeoutReturnsStableFailure() throws Exception {
        assertThat(System.getenv(STREAM_TIMEOUT_ENV))
                .as("run-spec must inject %s", STREAM_TIMEOUT_ENV)
                .isEqualTo("1");
        StreamHandler handler = new StreamHandler();
        ExecutorService timeoutProbe = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        AtomicReference<Throwable> timeoutFailure = new AtomicReference<>();
        Future<?> timeoutCall = timeoutProbe.submit(() -> {
            try {
                handler.streamOutput().hasNext();
            } catch (BaseError error) {
                timeoutFailure.set(error);
            }
        });
        try {
            timeoutCall.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            timeoutCall.cancel(true);
        } finally {
            timeoutProbe.shutdownNow();
            assertThat(timeoutProbe.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        BaseError timeoutError =
                org.junit.jupiter.api.Assertions.assertInstanceOf(BaseError.class, timeoutFailure.get());
        assertThat(timeoutError.getParams())
                .containsEntry("reason_code", MultiAgentReasonCode.STREAM_FRAME_TIMEOUT.name());
    }

    @Test
    @Story("MA-031-05-12: 12-a 仅回灌目标 Agent 历史")
    @DisplayName("向成员准备输入时只注入该 Agent 的历史段")
    void prepareInputsInjectsOnlySelectedAgentHistory() {
        HierarchicalControlAgent control = newControl();
        control.handleAgentResponse("main", historyMessage("main", "main-history"),
                new LinkedHashMap<>());
        control.handleAgentResponse("sub-a", historyMessage("sub-a", "sub-a-history"),
                new LinkedHashMap<>());
        control.handleAgentResponse("sub-b", historyMessage("sub-b", "sub-b-history"),
                new LinkedHashMap<>());
        Map<String, Object> workflowContext = new LinkedHashMap<>();
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("agent_workflow_context", workflowContext);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("runtime_context", runtimeContext);

        control.prepareAgentInputs(inputs, "sub-a", false);

        ConversationHistory history = org.junit.jupiter.api.Assertions.assertInstanceOf(
                ConversationHistory.class, workflowContext.get("workflow_chat_history"));
        assertThat(history.getMsgs())
                .extracting(entry -> entry.get("canary"))
                .containsExactly("sub-a-history");
        assertThat(workflowContext).containsEntry("force_default_workflow", false);
    }

    @Test
    @Story("MA-031-05-12: 12-b 中间消息替换自身历史并保留其他 Agent")
    @DisplayName("同 Agent 新历史替换旧段且其他 Agent 历史保持不变")
    void intermediateHistoryReplacesOwnSegmentAndRetainsOthers() {
        HierarchicalControlAgent control = newControl();
        control.handleAgentResponse("sub-b", historyMessage("sub-b", "sub-b-stable"),
                new LinkedHashMap<>());
        control.handleAgentResponse("sub-a", historyMessage("sub-a", "sub-a-old"),
                new LinkedHashMap<>());
        Message replacement = historyMessage("sub-a", "sub-a-new");

        control.handleAgentResponse("sub-a", replacement, new LinkedHashMap<>());

        assertThat(control.getMessageContext().getMsgs())
                .extracting(entry -> entry.get("canary"))
                .containsExactly("sub-b-stable", "sub-a-new");
        assertThat(asMap(replacement.getData().getData()).get("answer"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .extracting(item -> asMap(item).get("canary"))
                .containsExactly("sub-b-stable", "sub-a-new");
    }

    private static HierarchicalControlAgent newControl() {
        MemberAgent member = new NoopMember();
        AgentConfig main = memberConfig("main", member);
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("history-contract")
                .groupName("history-contract")
                .mainAgent(main)
                .agents(List.of(main, memberConfig("sub-a", member), memberConfig("sub-b", member)))
                .maxAgentCalls(10)
                .build();
        return new HierarchicalControlAgent(
                Set.of("main", "sub-a", "sub-b"), config, new StandaloneRunner());
    }

    private static StandaloneRunner startedRunner(String memberId, MemberAgent member) {
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember(memberId, memberConfig(memberId, member));
        runner.start();
        return runner;
    }

    private static AgentConfig memberConfig(String memberId, MemberAgent member) {
        return AgentConfig.builder().id(memberId).factory(config -> member).build();
    }

    private static Message historyMessage(String agentId, String canary) {
        Map<String, Object> history = new LinkedHashMap<>();
        history.put("agent_id", agentId);
        history.put("role", "assistant");
        history.put("content", canary);
        history.put("canary", canary);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", List.of(history));
        return new Message(MemberMessageType.STREAM, agentId,
                new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                        "history", payload, ""));
    }

    private static List<Object> drain(Iterator<?> iterator) {
        List<Object> frames = new ArrayList<>();
        iterator.forEachRemaining(frames::add);
        return frames;
    }

    private static List<String> streamCanaries(List<Object> frames) {
        List<String> canaries = new ArrayList<>();
        for (Object frame : frames) {
            if (frame instanceof Message message) {
                Object canary = asMap(message.getData().getData()).get("canary");
                canaries.add(String.valueOf(canary));
            }
        }
        return canaries;
    }

    private static Map<String, Object> asMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

    private static final class CanaryStreamMember implements MemberAgent {
        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            String canary = String.valueOf(message.get("canary"));
            return List.<Object>of(
                    streamFrame(canary + "-1"),
                    streamFrame(canary + "-2")).iterator();
        }

        @Override
        public Object getState() {
            return Map.of();
        }

        @Override
        public void loadState(Object state) {
            // This deterministic contract member has no restorable state.
        }
    }

    private static final class NoopMember implements MemberAgent {
        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            return List.<Object>of().iterator();
        }

        @Override
        public Object getState() {
            return Map.of();
        }

        @Override
        public void loadState(Object state) {
            // History tests do not dispatch to this member.
        }
    }

    private static StreamData streamFrame(String canary) {
        return new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                "stream", Map.of("canary", canary), "");
    }
}
