/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSessionApi;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;
import com.openjiuwen.studio.dsl.multiagent.control.ActionResult;
import com.openjiuwen.studio.dsl.multiagent.control.ExecutionAction;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.core.Member;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.instance.MemberInstanceManager;
import com.openjiuwen.studio.dsl.multiagent.message.ResponseMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.SendMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.AgentMessageQueue;
import com.openjiuwen.studio.dsl.multiagent.runner.AgentRunSpace;
import com.openjiuwen.studio.dsl.multiagent.runner.InterventionHandler;
import com.openjiuwen.studio.dsl.multiagent.runner.ProcessResult;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.multiagent.state.MessageQueueState;
import com.openjiuwen.studio.dsl.multiagent.state.RunState;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import io.qameta.allure.Feature;
import io.qameta.allure.Story;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Public SDK and configuration contracts for the FEAT-031 multi-agent runtime.
 */
@Tag("component")
@Tag("multi-agent-controller")
@Tag("feat-031")
@Feature("FEAT-031: Studio DSL Java 承载")
class MultiAgentSdkContractTest {
    private static final String CACHE_PROPERTY = MemberInstanceManager.AGENT_CACHE_ENABLE_KEY;
    private static final String MAX_CALLS_ENV = "STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS";
    private static final String STREAM_TIMEOUT_ENV = "STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS";

    @Test
    @Story("MA-031-05-13: 13-a 干预改写")
    @DisplayName("注册消息钩子后改写内容")
    void registeredHookRewritesMessage() {
        RecordingAgent member = new RecordingAgent().then(finishFrame());
        StandaloneRunner runner = runnerWith("hook-member", member);
        AtomicInteger rewriteCalls = new AtomicInteger();
        InterventionHandler rewrite = (message, sender, recipient, messageId) -> {
            rewriteCalls.incrementAndGet();
            Map<String, Object> rewritten = new LinkedHashMap<>(asMap(message));
            rewritten.put("hook_canary", "rewritten");
            return rewritten;
        };
        runner.addInterventionHandler(rewrite);
        try {
            runner.sendMessage(Map.of("request", "registered"), "hook-member", "control", null);

            assertThat(rewriteCalls).hasValue(1);
            assertThat(member.received()).hasSize(1);
            assertThat(member.received().get(0)).containsEntry("hook_canary", "rewritten");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-13: 13-b 干预失败回退")
    @DisplayName("消息钩子失败时不中断主流程")
    void failingHookFallsBackToOriginalMessage() {
        RecordingAgent member = new RecordingAgent().then(finishFrame());
        StandaloneRunner runner = runnerWith("hook-member", member);
        InterventionHandler failing = (message, sender, recipient, messageId) -> {
            throw new IllegalStateException("expected-hook-failure");
        };
        runner.addInterventionHandler(failing);
        try {
            List<Message> response = runner.sendMessage(
                    Map.of("request", "fallback"), "hook-member", "control", null);

            assertThat(response).isNotEmpty();
            assertThat(member.received()).singleElement()
                    .satisfies(message -> assertThat(message).containsEntry("request", "fallback"));
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-13: 13-c 干预注销")
    @DisplayName("注销消息钩子后不再改写")
    void removedHookNoLongerRewritesMessage() {
        RecordingAgent member = new RecordingAgent().then(finishFrame());
        StandaloneRunner runner = runnerWith("hook-member", member);
        AtomicInteger rewriteCalls = new AtomicInteger();
        InterventionHandler rewrite = (message, sender, recipient, messageId) -> {
            rewriteCalls.incrementAndGet();
            Map<String, Object> rewritten = new LinkedHashMap<>(asMap(message));
            rewritten.put("hook_canary", "rewritten");
            return rewritten;
        };
        runner.addInterventionHandler(rewrite);
        runner.removeInterventionHandler(rewrite);
        try {
            runner.sendMessage(Map.of("request", "removed"), "hook-member", "control", null);

            assertThat(rewriteCalls).hasValue(0);
            assertThat(member.received()).singleElement()
                    .satisfies(message -> assertThat(message).doesNotContainKey("hook_canary"));
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-15: 15-a runner 未启动")
    @DisplayName("runner 未启动时拒绝派发")
    void runnerRejectsDispatchBeforeStart() {
        StandaloneRunner runner = new StandaloneRunner();
        assertReason(MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED,
                () -> runner.sendMessage(Map.of("request", "before-start"), "main", "control", null));
    }

    @Test
    @Story("MA-031-05-15: 15-b runner 重复启动")
    @DisplayName("runner 重复启动时返回稳定失败")
    void runnerRejectsRepeatedStart() {
        StandaloneRunner runner = new StandaloneRunner();
        runner.start();
        try {
            assertReason(MultiAgentReasonCode.MULTI_AGENT_RUNNER_ALREADY_STARTED, runner::start);
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-15: 15-c group 未初始化")
    @DisplayName("group 未初始化时拒绝流式调用")
    void groupRejectsStreamBeforeStart() {
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(groupConfig("lifecycle", 10,
                GroupSettings.defaults(), new RecordingAgent().then(finishFrame())));
        assertReason(MultiAgentReasonCode.MULTI_AGENT_GROUP_NOT_INITIALIZED,
                () -> group.astream(Map.of("request", "before-start"), null));
    }

    @Test
    @Story("MA-031-05-15: 15-d group 重复启动")
    @DisplayName("group 重复启动时返回稳定失败")
    void groupRejectsRepeatedStart() {
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(groupConfig("lifecycle", 10,
                GroupSettings.defaults(), new RecordingAgent().then(finishFrame())));
        group.start();
        try {
            assertReason(MultiAgentReasonCode.MULTI_AGENT_GROUP_ALREADY_STARTED, group::start);
        } finally {
            group.stop();
        }
    }

    @Test
    @Story("MA-031-05-15: 15-e 注册失败回滚")
    @DisplayName("成员注册失败时回滚运行状态")
    void registrationFailureRollsBackRunningState() {
        AtomicInteger registrationAttempts = new AtomicInteger();
        HierarchicalAgentGroup registrationFailure = new HierarchicalAgentGroup(groupConfig(
                "registration-failure", 10, GroupSettings.defaults(), new RecordingAgent())) {
            @Override
            protected void registerAgents() {
                registrationAttempts.incrementAndGet();
                throw new IllegalStateException("registration-canary");
            }
        };
        assertReason(MultiAgentReasonCode.MULTI_AGENT_GROUP_AGENT_REGISTRATION_ERROR,
                registrationFailure::start);
        assertThat(registrationAttempts).hasValue(1);
        assertThat(registrationFailure.isRunning()).isFalse();
    }

    @Test
    @Story("MA-031-05-15: 15-f 派发失败字段")
    @DisplayName("成员派发失败包含稳定 reason 和 agentId")
    void dispatchFailureCarriesStableReasonAndAgentId() {
        Message dispatchFailure = dispatchFailureFrom(new RecordingAgent().failOnOpen("dispatch-canary"),
                "dispatch-failure");
        assertThat(dispatchFailure.getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(dispatchFailure.getAgentId()).isEqualTo("dispatch-failure");
        assertThat(asMap(dispatchFailure.getData().getData()))
                .containsEntry("reason", "AGENT_DISPATCH_FAILED")
                .containsEntry("agentId", "dispatch-failure");
    }

    @Test
    @Story("MA-031-05-15: 15-g 处理失败字段")
    @DisplayName("消息处理失败包含稳定 reason 和 agentId")
    void processingFailureCarriesStableReasonAndAgentId() {
        Message processingFailure = dispatchFailureFrom(
                new RecordingAgent().thenFailingIterator("processing-canary"), "processing-failure");
        assertThat(processingFailure.getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(processingFailure.getAgentId()).isEqualTo("processing-failure");
        assertThat(asMap(processingFailure.getData().getData()))
                .containsEntry("reason", "MESSAGE_PROCESSING_FAILED")
                .containsEntry("agentId", "processing-failure");
    }

    @Test
    @Story("MA-031-05-15: 15-h RunSpace 失败隔离")
    @DisplayName("RunSpace 故障被记录并隔离")
    void runSpaceFailureIsRecordedAndIsolated() throws Exception {
        AtomicInteger runSpaceAttempts = new AtomicInteger();
        StandaloneRunner runSpaceFailure = new StandaloneRunner() {
            @Override
            public ProcessResult processNext() {
                if (runSpaceAttempts.getAndIncrement() == 0) {
                    throw new IllegalStateException("run-space-canary");
                }
                return ProcessResult.interrupted("fault observed");
            }
        };
        RecordingLogHandler logHandler = new RecordingLogHandler();
        Logger runSpaceLogger = Logger.getLogger(AgentRunSpace.class.getName());
        runSpaceLogger.addHandler(logHandler);
        AgentRunSpace runSpace = new AgentRunSpace(runSpaceFailure);
        try {
            runSpace.start();
            assertThat(logHandler.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(logHandler.message()).contains("AgentRunSpace execution error")
                    .contains(MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR.name())
                    .contains("run-space-canary");
            assertThat(runSpaceAttempts.get()).isGreaterThanOrEqualTo(1);
        } finally {
            runSpace.stop();
            runSpaceLogger.removeHandler(logHandler);
        }
    }

    @Test
    @Story("MA-031-05-16: 16-a 懒加载与同注册复用")
    @DisplayName("成员首次访问时创建且同注册重复访问复用")
    void memberIsLazyAndReusedWithinRegistration() {
        String original = System.getProperty(CACHE_PROPERTY);
        try {
            System.setProperty(CACHE_PROPERTY, "false");
            AtomicInteger lazyCreates = new AtomicInteger();
            MemberInstanceManager lazy = new MemberInstanceManager();
            lazy.registerMemberType("lazy", AgentConfig.builder().id("lazy")
                    .factory(config -> {
                        lazyCreates.incrementAndGet();
                        return new RecordingAgent();
                    }).build());
            assertThat(lazyCreates).hasValue(0);
            Member first = lazy.getMemberInstance("lazy").orElseThrow();
            Member repeated = lazy.getMemberInstance("lazy").orElseThrow();
            assertThat(lazyCreates).hasValue(1);
            assertThat(repeated).isSameAs(first);
        } finally {
            restoreSystemProperty(CACHE_PROPERTY, original);
        }
    }

    @Test
    @Story("MA-031-05-16: 16-b 发布 ir_path 跨注册缓存")
    @DisplayName("缓存开启时已发布 ir_path 跨注册复用")
    void publishedIrPathIsCachedAcrossRegistrations() {
        String original = System.getProperty(CACHE_PROPERTY);
        try {
            System.setProperty(CACHE_PROPERTY, "true");
            Object sharedState = new Object();
            AtomicInteger firstFactoryCalls = new AtomicInteger();
            AtomicInteger secondFactoryCalls = new AtomicInteger();
            MemberInstanceManager cached = new MemberInstanceManager();
            cached.registerMemberType("published-a", publishedConfig("published-a", "ir://shared",
                    firstFactoryCalls, sharedState));
            cached.registerMemberType("published-b", publishedConfig("published-b", "ir://shared",
                    secondFactoryCalls, new Object()));

            Object stateA = cached.getMemberInstance("published-a").orElseThrow().getState().orElseThrow();
            Object stateB = cached.getMemberInstance("published-b").orElseThrow().getState().orElseThrow();
            assertThat(firstFactoryCalls).hasValue(1);
            assertThat(secondFactoryCalls).hasValue(0);
            assertThat(stateB).isSameAs(stateA).isSameAs(sharedState);
            assertThat(cached.cachedIrPaths()).containsExactly("ir://shared");
        } finally {
            restoreSystemProperty(CACHE_PROPERTY, original);
        }
    }

    @Test
    @Story("MA-031-05-16: 16-c 未发布不跨注册缓存")
    @DisplayName("缓存开启时未发布 ir_path 不跨注册复用")
    void unpublishedIrPathIsNotCachedAcrossRegistrations() {
        String original = System.getProperty(CACHE_PROPERTY);
        try {
            System.setProperty(CACHE_PROPERTY, "true");
            AtomicInteger unpublishedAFactoryCalls = new AtomicInteger();
            AtomicInteger unpublishedBFactoryCalls = new AtomicInteger();
            Object unpublishedAState = new Object();
            Object unpublishedBState = new Object();
            MemberInstanceManager unpublished = new MemberInstanceManager();
            unpublished.registerMemberType("unpublished-a", unpublishedConfig("unpublished-a", "ir://private",
                    unpublishedAFactoryCalls, unpublishedAState));
            unpublished.registerMemberType("unpublished-b", unpublishedConfig("unpublished-b", "ir://private",
                    unpublishedBFactoryCalls, unpublishedBState));

            Object stateUnpublishedA = unpublished.getMemberInstance("unpublished-a")
                    .orElseThrow().getState().orElseThrow();
            Object stateUnpublishedB = unpublished.getMemberInstance("unpublished-b")
                    .orElseThrow().getState().orElseThrow();
            assertThat(unpublishedAFactoryCalls).hasValue(1);
            assertThat(unpublishedBFactoryCalls).hasValue(1);
            assertThat(stateUnpublishedA).isSameAs(unpublishedAState);
            assertThat(stateUnpublishedB).isSameAs(unpublishedBState).isNotSameAs(stateUnpublishedA);
            assertThat(unpublished.cachedIrPaths()).isEmpty();
        } finally {
            restoreSystemProperty(CACHE_PROPERTY, original);
        }
    }

    @Test
    @Story("MA-031-05-17: 17-a 信封往返")
    @DisplayName("消息信封往返保留字段并排除运行时句柄")
    void envelopeRoundTripExcludesRuntimeHandles() {
        SendMessageEnvelope envelope = new SendMessageEnvelope(
                Map.of("request", "snapshot-canary"), "control", "main", new StreamHandler(),
                "msg-ma-031-05-17-1", new CompletableFuture<>());
        Map<String, Object> encodedEnvelope = envelope.toDict();
        assertThat(encodedEnvelope).doesNotContainKeys("future", "stream_handler");
        SendMessageEnvelope restoredEnvelope = SendMessageEnvelope.fromDict(encodedEnvelope);
        assertThat(restoredEnvelope.getMessageId()).isEqualTo("msg-ma-031-05-17-1");
        assertThat(restoredEnvelope.getFuture()).isNull();
        assertThat(restoredEnvelope.getStreamHandler()).isNull();
    }

    @Test
    @Story("MA-031-05-17: 17-b receive queue 往返")
    @DisplayName("receive queue 往返保持消息顺序")
    void receiveQueueRoundTripPreservesMessageOrder() {
        SendMessageEnvelope envelope = new SendMessageEnvelope(
                Map.of("request", "snapshot-canary"), "control", "main", new StreamHandler(),
                "msg-ma-031-05-17-1", new CompletableFuture<>());
        AgentMessageQueue sourceQueue = new AgentMessageQueue();
        sourceQueue.put(envelope);
        MessageQueueState queueSnapshot = sourceQueue.getState();
        MessageQueueState restoredQueueSnapshot = MessageQueueState.fromDict(queueSnapshot.toDict());
        AgentMessageQueue restoredQueue = new AgentMessageQueue();
        restoredQueue.loadState(restoredQueueSnapshot);
        assertThat(restoredQueue.getState().getReceiveQueueMessages())
                .extracting(entry -> entry.get("message_id"))
                .containsExactly("msg-ma-031-05-17-1");
    }

    @Test
    @Story("MA-031-05-17: 17-c processing queue 恢复策略")
    @DisplayName("processing queue 只恢复可完成响应")
    void processingQueueRestoresOnlyRecoverableResponses() {
        ResponseMessageEnvelope processingResponse = new ResponseMessageEnvelope(
                List.of(finishMessage("main")), "main", "control", "msg-ma-031-05-17-processed",
                new CompletableFuture<>());
        SendMessageEnvelope inFlightSend = new SendMessageEnvelope(
                Map.of("request", "in-flight"), "control", "main", new StreamHandler(),
                "msg-ma-031-05-17-in-flight", new CompletableFuture<>());
        MessageQueueState processingState = new MessageQueueState(List.of(),
                List.of(processingResponse.toDict(), inFlightSend.toDict()), "2026-09-08T00:00:00Z");
        AgentMessageQueue processingQueue = new AgentMessageQueue();
        processingQueue.loadState(MessageQueueState.fromDict(processingState.toDict()));
        MessageQueueState restoredProcessingState = processingQueue.getState();
        assertThat(restoredProcessingState.getProcessingQueueMessages())
                .extracting(entry -> entry.get("original_message_id"))
                .containsExactly("msg-ma-031-05-17-processed");
        assertThat(restoredProcessingState.getProcessingQueueMessages())
                .extracting(entry -> entry.get("message_id"))
                .doesNotContain("msg-ma-031-05-17-in-flight");
    }

    @Test
    @Story("MA-031-05-17: 17-d 组状态与调用计数往返")
    @DisplayName("组状态往返保持调用计数和中断栈")
    void groupStateRoundTripPreservesCallCountAndInterruptStack() {
        MessageQueueState restoredQueueSnapshot = receiveQueueSnapshot("msg-ma-031-05-17-state");
        RunState runState = new RunState();
        runState.setMessageQueueState(restoredQueueSnapshot);
        runState.setMembersState(Map.of("main", Map.of("turn", 2)));
        runState.setStartTime("2026-09-08T00:00:00Z");
        runState.setRunning(true);
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentId("main");
        state.setInterruptedAgents(List.of("sub-a", "main"));
        state.setCurrentAgentCallsCount(7);
        state.setRunState(runState);
        state.setLastUpdatedAt("2026-09-08T00:00:01Z");

        AgentGroupState restored = AgentGroupState.fromDict(state.toDict());
        assertThat(restored.getCurrentAgentId()).isEqualTo("main");
        assertThat(restored.getInterruptedAgents()).containsExactly("sub-a", "main");
        assertThat(restored.getRunState().getMembersState()).containsKey("main");
        assertThat(restored.getRunState().getMessageQueueState().getReceiveQueueMessages()).hasSize(1);
        assertThat(restored.getCurrentAgentCallsCount()).isEqualTo(7);
    }

    @Test
    @Story("MA-031-05-18: 18-a 配置默认值")
    @DisplayName("组配置缺省值映射到 TeamConfig")
    void defaultSettingsMapToTeamConfig() {
        RecordingAgent main = new RecordingAgent().then(streamFrame("first")).then(streamFrame("second"));
        AgentConfig subA = memberConfig("sub-a", new RecordingAgent());
        AgentConfig subB = memberConfig("sub-b", new RecordingAgent());
        AgentGroupConfig defaults = AgentGroupConfig.builder()
                .groupId("settings-default")
                .groupName("settings-default")
                .mainAgent(memberConfig("main", main))
                .agents(List.of(subA, subB))
                .build();
        HierarchicalAgentGroup defaultGroup = new HierarchicalAgentGroup(defaults);
        assertThat(defaults.getMaxAgentCalls()).isEqualTo(10);
        assertThat(defaults.getGroupSettings().getMaxConcurrentAgents()).isEqualTo(5);
        assertThat(defaults.getGroupSettings().getTimeout()).isEqualTo(300);
        assertThat(defaultGroup.getTeamConfig().getMaxAgents()).isEqualTo(3);
        assertThat(defaultGroup.getTeamConfig().getMaxConcurrentMessages()).isEqualTo(5);
        assertThat(defaultGroup.getTeamConfig().getMessageTimeout()).isEqualTo(300.0);
    }

    @Test
    @Story("MA-031-05-18: 18-b 显式 GroupSettings 映射")
    @DisplayName("显式 GroupSettings 映射到 TeamConfig")
    void explicitSettingsMapToTeamConfig() {
        RecordingAgent main = new RecordingAgent().then(finishFrame());
        AgentGroupConfig limited = groupConfig("settings-limited", 1, GroupSettings.of(1, 2), main);
        HierarchicalAgentGroup limitedGroup = new HierarchicalAgentGroup(limited);
        assertThat(limitedGroup.getTeamConfig().getMaxConcurrentMessages()).isEqualTo(1);
        assertThat(limitedGroup.getTeamConfig().getMessageTimeout()).isEqualTo(2.0);
    }

    @Test
    @Story("MA-031-05-18: 18-c 新调用上限键行为")
    @DisplayName("环境配置调用上限并由控制循环行为证明生效")
    void externalCallLimitConfigChangesControlLoopBehavior() {
        String maxCallsValue = System.getenv(MAX_CALLS_ENV);
        assertThat(maxCallsValue).as("run-spec must inject %s", MAX_CALLS_ENV).isEqualTo("1");
        RecordingAgent main = new RecordingAgent().then(streamFrame("first")).then(streamFrame("second"));
        AgentGroupConfig externallyConfigured = AgentGroupConfig.builder()
                .groupId("settings-external")
                .groupName("settings-external")
                .mainAgent(memberConfig("main", main))
                .agents(List.of())
                .build();
        assertThat(externallyConfigured.getMaxAgentCalls()).isEqualTo(1);

        StandaloneRunner runner = runnerWith("main", main);
        try {
            HierarchicalControlAgent control =
                    new HierarchicalControlAgent(Set.of("main"), externallyConfigured, runner);
            List<Message> frames = drain(control.execute(Map.of("request", "limit-canary"), null, Map.of()));
            assertThat(frames).hasSize(3);
            assertThat(frames.get(2).getType()).isEqualTo(MemberMessageType.ERROR);
            assertThat(String.valueOf(frames.get(2).getData().getData()))
                    .contains("Reached maximum agent calls limit (1)");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-18: 18-d 并发上限 1/2 当前基线（公开请求路径）")
    @DisplayName("当前基线：并发上限一与上限二都按固定串行成员执行验收")
    void concurrencyLimitOneAndTwoProduceDistinctIntervals() throws Exception {
        assertFixedSerialMemberExecutionThroughPublicRequestPath(
                GroupSettings.of(1, 2), "settings-concurrency-one");
        assertFixedSerialMemberExecutionThroughPublicRequestPath(
                GroupSettings.of(2, 2), "settings-concurrency-two");
    }

    /**
     * L2 {@code FEAT-Func-031-studio-dsl-multi-agent-controller-runtime.md} §4.4 requires the current
     * reference baseline to be accepted as fixed-serial member execution: member
     * {@code onMessagesStream} entry/exit intervals must not overlap for either
     * {@code maxConcurrentAgents=1} or {@code 2}, and the second call stays in the receive queue until the
     * first send envelope finishes. §4.4/§4.8 also forbid manufacturing the observation point by probing
     * the {@code StandaloneRunner} executor, so this probe drives the group's public request path
     * ({@link HierarchicalAgentGroup#astream(Object, AgentGroupSessionApi)}) and observes the member itself.
     *
     * @param settings group concurrency settings
     * @param groupId group id used as the public request canary
     * @throws Exception when the group request path or interval probe fails
     */
    private static void assertFixedSerialMemberExecutionThroughPublicRequestPath(
            GroupSettings settings, String groupId) throws Exception {
        SerializedIntervalAgent agent = new SerializedIntervalAgent();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(groupConfig(groupId, 10, settings, agent));
        group.start();
        try {
            CompletableFuture<Void> first = CompletableFuture.runAsync(
                    () -> drainFrames(group.astream(Map.of("request", groupId + "-1"), null)));
            assertThat(agent.firstEntered().await(5, TimeUnit.SECONDS))
                    .as("first member interval must start for %s", groupId)
                    .isTrue();
            CompletableFuture<Void> second = CompletableFuture.runAsync(
                    () -> drainFrames(group.astream(Map.of("request", groupId + "-2"), null)));
            assertThat(agent.secondEntered().await(300, TimeUnit.MILLISECONDS))
                    .as("fixed-serial baseline: second interval must wait (%s)", groupId)
                    .isFalse();
            agent.releaseFirst().countDown();
            CompletableFuture.allOf(first, second).get(10, TimeUnit.SECONDS);
            assertThat(agent.maxActive())
                    .as("fixed-serial baseline: at most one member interval is active (%s)", groupId)
                    .hasValue(1);
            assertThat(agent.intervals()).hasSize(2);
            assertThat(agent.intervals().get(1).startNanos())
                    .as("fixed-serial baseline: intervals must not overlap (%s)", groupId)
                    .isGreaterThanOrEqualTo(agent.intervals().get(0).endNanos());
        } finally {
            agent.releaseFirst().countDown();
            group.stop();
        }
    }

    private static void drainFrames(Iterator<Object> frames) {
        while (frames.hasNext()) {
            frames.next();
        }
    }

    /**
     * Pending acceptance for the not-yet-implemented concurrency contract defined in L2 §4.4/§4.8:
     * {@code maxConcurrentAgents=2} with two independently blocking member inputs must allow the two
     * member {@code onMessagesStream} intervals to overlap. Kept disabled so the case carries no PASS
     * claim until the product implements the contract; enable it then and execute through the same
     * public request path.
     *
     * @throws Exception when the group request path or interval probe fails
     */
    @Test
    @Disabled("待实现合同（L2 §4.4/§4.8）：maxConcurrentAgents=2 必须允许成员执行区间重叠；合同落地后启用")
    @Story("MA-031-05-18: 18-d-2 并发上限二的待实现合同")
    @DisplayName("并发上限二在合同实现后允许成员执行区间重叠（当前未实现，禁用）")
    void concurrentMaxTwoAllowsOverlapAfterContractImplemented() throws Exception {
        SerializedIntervalAgent agent = new SerializedIntervalAgent();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(
                groupConfig("settings-concurrency-two-contract", 10, GroupSettings.of(2, 2), agent));
        group.start();
        try {
            CompletableFuture<Void> first = CompletableFuture.runAsync(
                    () -> drainFrames(group.astream(Map.of("request", "parallel-1"), null)));
            assertThat(agent.firstEntered().await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Void> second = CompletableFuture.runAsync(
                    () -> drainFrames(group.astream(Map.of("request", "parallel-2"), null)));
            assertThat(agent.secondEntered().await(2, TimeUnit.SECONDS)).isTrue();
            agent.releaseFirst().countDown();
            CompletableFuture.allOf(first, second).get(10, TimeUnit.SECONDS);
            assertThat(agent.maxActive()).hasValue(2);
            assertThat(agent.intervals()).hasSize(2);
        } finally {
            agent.releaseFirst().countDown();
            group.stop();
        }
    }

    @Test
    @Story("MA-031-05-18: 18-e 新流超时键行为")
    @DisplayName("环境配置流超时并在有界时间返回稳定失败")
    void externalStreamTimeoutConfigProducesBoundedFailure() throws Exception {
        String timeoutValue = System.getenv(STREAM_TIMEOUT_ENV);
        assertThat(timeoutValue).as("run-spec must inject %s", STREAM_TIMEOUT_ENV).isEqualTo("1");
        StreamHandler externallyTimed = new StreamHandler();
        ExecutorService timeoutProbe = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        AtomicReference<Throwable> timeoutFailure = new AtomicReference<>();
        Future<?> timeoutCall = timeoutProbe.submit(() -> {
            try {
                externallyTimed.streamOutput().hasNext();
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

    @ParameterizedTest(name = "{0}")
    @EnumSource(ControlSignalCase.class)
    @Story("MA-031-05-19: 19-a 至 19-e 控制流分类")
    @DisplayName("控制流信号唯一映射到执行动作")
    void signalMapsToExpectedAction(ControlSignalCase signal) {
        AgentGroupConfig config = groupConfig("control-flow", 10, GroupSettings.defaults(),
                new RecordingAgent());
        Message message = switch (signal) {
            case STREAM -> streamMessage("main", 1000, "stream");
            case HANDOFF -> handoffMessage("main", "sub-b");
            case INTERRUPT -> interruptMessage("main");
            case FINISH -> finishMessage("main");
            case ERROR -> errorMessage("main");
        };
        ExecutionAction expectedAction = switch (signal) {
            case STREAM -> ExecutionAction.CONTINUE;
            case HANDOFF -> ExecutionAction.HANDOFF;
            case INTERRUPT -> ExecutionAction.INTERRUPT;
            case FINISH -> ExecutionAction.FINISH;
            case ERROR -> ExecutionAction.ERROR;
        };
        assertAction(config, message, expectedAction,
                signal == ControlSignalCase.INTERRUPT
                        || signal == ControlSignalCase.FINISH
                        || signal == ControlSignalCase.ERROR);
    }

    @Test
    @Story("MA-031-05-19: 19-f 首个非继续动作裁决")
    @DisplayName("首个非继续动作胜出且后续帧仍输出")
    void firstNonContinueDecisionWinsAndLaterFramesRemainVisible() {
        RecordingAgent main = new RecordingAgent().then(
                List.of(handoffFrame("sub-b"), interruptFrame(), finishFrame()));
        RecordingAgent subB = new RecordingAgent().then(finishFrame());
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", memberConfig("main", main));
        runner.registerMember("sub-b", memberConfig("sub-b", subB));
        runner.start();
        try {
            AgentGroupConfig loopConfig = AgentGroupConfig.builder()
                    .groupId("control-first-decision")
                    .groupName("control-first-decision")
                    .mainAgent(memberConfig("main", main))
                    .agents(List.of(memberConfig("sub-b", subB)))
                    .build();
            HierarchicalControlAgent control =
                    new HierarchicalControlAgent(Set.of("main", "sub-b"), loopConfig, runner);
            List<Message> frames = drain(control.execute(Map.of("request", "first-decision"), null, Map.of()));

            assertThat(frames).extracting(Message::getType)
                    .containsExactly(MemberMessageType.HANDOFF, MemberMessageType.INTERRUPT,
                            MemberMessageType.STREAM, MemberMessageType.STREAM);
            assertThat(frames.get(3).getAgentId()).isEqualTo("sub-b");
            assertThat(main.calls()).isEqualTo(1);
            assertThat(subB.calls()).isEqualTo(1);
            assertThat(control.getInterruptedAgents()).isEmpty();
        } finally {
            runner.stop(true);
        }
    }

    private static void assertAction(AgentGroupConfig config, Message message,
            ExecutionAction expectedAction, boolean expectedBreak) {
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "sub-b"), config, new StandaloneRunner());
        Map<String, Object> target = new LinkedHashMap<>();
        ActionResult result = control.handleAgentResponse("main", message, target);
        assertThat(result.action()).isEqualTo(expectedAction);
        assertThat(result.shouldBreak()).isEqualTo(expectedBreak);
        if (expectedAction == ExecutionAction.HANDOFF) {
            assertThat(target).containsEntry("agent_id", "sub-b");
        }
    }

    private static void assertReason(MultiAgentReasonCode expected, Runnable invocation) {
        assertThatExceptionOfType(BaseError.class)
                .isThrownBy(invocation::run)
                .satisfies(error -> {
                    assertThat(error.getParams()).containsEntry("reason_code", expected.name());
                    assertThat(error.getParams()).containsEntry(
                            "reason_code_value", String.valueOf(expected.reasonCode()));
                });
    }

    private static StandaloneRunner runnerWith(String memberId, RecordingAgent member) {
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember(memberId, memberConfig(memberId, member));
        runner.start();
        return runner;
    }

    private static AgentGroupConfig groupConfig(String groupId, int maxCalls,
            GroupSettings settings, MemberAgent main) {
        AgentConfig mainConfig = memberConfig("main", main);
        return AgentGroupConfig.builder()
                .groupId(groupId)
                .groupName(groupId)
                .mainAgent(mainConfig)
                .agents(List.of())
                .groupSettings(settings)
                .maxAgentCalls(maxCalls)
                .build();
    }

    private static MessageQueueState receiveQueueSnapshot(String messageId) {
        SendMessageEnvelope envelope = new SendMessageEnvelope(
                Map.of("request", "snapshot-canary"), "control", "main", new StreamHandler(),
                messageId, new CompletableFuture<>());
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.put(envelope);
        return MessageQueueState.fromDict(queue.getState().toDict());
    }

    private static AgentConfig memberConfig(String memberId, MemberAgent member) {
        return AgentConfig.builder().id(memberId).factory(config -> member).build();
    }

    private static AgentConfig publishedConfig(String memberId, String irPath,
            AtomicInteger factoryCalls, Object state) {
        return AgentConfig.builder()
                .id(memberId)
                .irPath(irPath)
                .published(true)
                .factory(config -> {
                    factoryCalls.incrementAndGet();
                    return new RecordingAgent(state);
                })
                .build();
    }

    private static AgentConfig unpublishedConfig(String memberId, String irPath,
            AtomicInteger factoryCalls, Object state) {
        return AgentConfig.builder()
                .id(memberId)
                .irPath(irPath)
                .published(false)
                .factory(config -> {
                    factoryCalls.incrementAndGet();
                    return new RecordingAgent(state);
                })
                .build();
    }

    private static Message dispatchFailureFrom(RecordingAgent agent, String memberId) {
        StandaloneRunner runner = runnerWith(memberId, agent);
        try {
            List<Message> messages = runner.sendMessage(Map.of("request", memberId), memberId, "control", null);
            assertThat(messages).hasSize(1);
            assertThat(agent.calls()).isEqualTo(1);
            return messages.get(0);
        } finally {
            runner.stop(true);
        }
    }

    private static Message streamMessage(String agentId, int code, Object data) {
        return new Message(MemberMessageType.STREAM, agentId, new StreamData(code, "stream", data, ""));
    }

    private static Message handoffMessage(String agentId, String target) {
        return new Message(MemberMessageType.HANDOFF, agentId, handoffFrame(target));
    }

    private static Message interruptMessage(String agentId) {
        return new Message(MemberMessageType.INTERRUPT, agentId, interruptFrame());
    }

    private static Message finishMessage(String agentId) {
        return new Message(MemberMessageType.STREAM, agentId, finishFrame());
    }

    private static Message errorMessage(String agentId) {
        return new Message(MemberMessageType.ERROR, agentId,
                new StreamData(StreamCode.ERROR.getValue(), "error", Map.of("message", "failure"), ""));
    }

    private static StreamData streamFrame(String canary) {
        return new StreamData(1000, "stream", Map.of("canary", canary), "");
    }

    private static StreamData handoffFrame(String target) {
        return new StreamData(StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(), "handoff",
                Map.of("target_agent", Map.of("id", target)), "");
    }

    private static StreamData interruptFrame() {
        return new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(), "interrupt",
                Map.of("prompt", "input-required"), "");
    }

    private static StreamData finishFrame() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), "");
    }

    private static List<Message> drain(Iterator<Message> iterator) {
        List<Message> frames = new ArrayList<>();
        iterator.forEachRemaining(frames::add);
        return frames;
    }

    private static Map<String, Object> asMap(Object value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> copy.put(String.valueOf(key), item));
        }
        return copy;
    }

    private static void restoreSystemProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    private enum ControlSignalCase {
        STREAM("19-a STREAM"),
        HANDOFF("19-b HANDOFF"),
        INTERRUPT("19-c INTERRUPT"),
        FINISH("19-d FINISH"),
        ERROR("19-e ERROR");

        private final String displayName;

        ControlSignalCase(String displayName) {
            this.displayName = displayName;
        }

        @Override
        public String toString() {
            return displayName;
        }
    }

    private static final class RecordingAgent implements MemberAgent {
        private final List<List<Object>> scripts = new ArrayList<>();
        private final List<Map<String, Object>> received = new ArrayList<>();
        private final Object state;
        private int callIndex;
        private String openFailure;
        private String iteratorFailure;

        private RecordingAgent() {
            this(new Object());
        }

        private RecordingAgent(Object state) {
            this.state = state;
        }

        private RecordingAgent then(Object frame) {
            scripts.add(List.of(frame));
            return this;
        }

        private RecordingAgent then(List<Object> frames) {
            scripts.add(List.copyOf(frames));
            return this;
        }

        private RecordingAgent failOnOpen(String message) {
            openFailure = message;
            return this;
        }

        private RecordingAgent thenFailingIterator(String message) {
            iteratorFailure = message;
            return this;
        }

        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            received.add(message == null ? new LinkedHashMap<>() : new LinkedHashMap<>(message));
            if (openFailure != null) {
                throw new IllegalStateException(openFailure);
            }
            if (iteratorFailure != null) {
                String failure = iteratorFailure;
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        throw new IllegalStateException(failure);
                    }

                    @Override
                    public Object next() {
                        throw new IllegalStateException(failure);
                    }
                };
            }
            List<Object> frames = callIndex < scripts.size() ? scripts.get(callIndex) : List.of(finishFrame());
            callIndex++;
            return frames.iterator();
        }

        @Override
        public Object getState() {
            return state;
        }

        @Override
        public void loadState(Object restored) {
            // Immutable canary state is sufficient for these SDK contracts.
        }

        private int calls() {
            return received.size();
        }

        private List<Map<String, Object>> received() {
            return received;
        }
    }

    private record ExecutionInterval(long startNanos, long endNanos) {
    }

    private static final class SerializedIntervalAgent implements MemberAgent {
        private final CountDownLatch firstEntered = new CountDownLatch(1);
        private final CountDownLatch secondEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirst = new CountDownLatch(1);
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxActive = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();
        private final List<ExecutionInterval> intervals = new ArrayList<>();

        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            int call = calls.incrementAndGet();
            long start = System.nanoTime();
            int activeNow = active.incrementAndGet();
            maxActive.accumulateAndGet(activeNow, Math::max);
            if (call == 1) {
                firstEntered.countDown();
                try {
                    if (!releaseFirst.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("first interval was not released");
                    }
                } catch (InterruptedException error) {
                    throw new IllegalStateException("interval probe interrupted", error);
                }
            } else if (call == 2) {
                secondEntered.countDown();
            } else {
                throw new IllegalStateException("unexpected interval probe call: " + call);
            }
            long end = System.nanoTime();
            synchronized (intervals) {
                intervals.add(new ExecutionInterval(start, end));
            }
            active.decrementAndGet();
            return List.<Object>of(finishFrame()).iterator();
        }

        @Override
        public Object getState() {
            return null;
        }

        @Override
        public void loadState(Object state) {
        }

        private CountDownLatch firstEntered() {
            return firstEntered;
        }

        private CountDownLatch releaseFirst() {
            return releaseFirst;
        }

        private CountDownLatch secondEntered() {
            return secondEntered;
        }

        private AtomicInteger maxActive() {
            return maxActive;
        }

        private List<ExecutionInterval> intervals() {
            synchronized (intervals) {
                return List.copyOf(intervals);
            }
        }
    }

    private static final class RecordingLogHandler extends Handler {
        private final CountDownLatch recorded = new CountDownLatch(1);
        private final AtomicReference<String> message = new AtomicReference<>();

        @Override
        public void publish(LogRecord record) {
            if (record != null && record.getMessage() != null
                    && record.getMessage().contains("AgentRunSpace execution error")) {
                message.compareAndSet(null, record.getMessage());
                recorded.countDown();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        private boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            return recorded.await(timeout, unit);
        }

        private String message() {
            return message.get();
        }
    }
}
