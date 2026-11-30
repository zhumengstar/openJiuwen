/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.ProcessStatus;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.support.ScriptedAgent;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * L2 §7.4 {@code StandaloneRunnerTest} — dispatch, lifecycle guards, target-not-found surface and
 * intervention hooks.
 *
 * @since 0.1.1
 */
class StandaloneRunnerTest {
    private static StreamData output(Object data) {
        return new StreamData(1000, "success", data, "");
    }

    private static StreamData finishChunk() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), "");
    }

    @Test
    void sendMessageBeforeStartFailsWithRunnerNotStarted() {
        StandaloneRunner runner = new StandaloneRunner();
        assertThatThrownBy(() -> runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null))
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED.name()));
    }

    @Test
    void doubleStartFailsWithAlreadyStarted() {
        StandaloneRunner runner = new StandaloneRunner();
        runner.start();
        assertThatThrownBy(runner::start)
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_RUNNER_ALREADY_STARTED.name()));
        runner.stop(true);
    }

    @Test
    void stopThenRestartIsSupported() {
        StandaloneRunner runner = new StandaloneRunner();
        runner.start();
        runner.stop(true);
        assertThat(runner.isRunning()).isFalse();
        runner.start();
        assertThat(runner.isRunning()).isTrue();
        runner.stop(true);
    }

    @Test
    void dispatchReturnsMemberMessagesAndStreamsFrames() throws Exception {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(output("hi"), finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();

        List<Object> frames = new CopyOnWriteArrayList<>();
        StreamHandler handler = new StreamHandler();
        ExecutorService consumerPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        List<Message> messages;
        try {
            consumerPool.submit(() -> {
                java.util.Iterator<Object> output = handler.streamOutput();
                while (output.hasNext()) {
                    frames.add(output.next());
                }
            });
            Thread.sleep(100);

            messages = runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", handler);
            consumerPool.shutdown();
            assertThat(consumerPool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            consumerPool.shutdownNow();
        }

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).getType()).isEqualTo(MemberMessageType.STREAM);
        assertThat(messages.get(1).getData().getCode()).isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(frames).hasSize(2);
        assertThat(agent.getReceived().get(0)).containsEntry("inputs", "q");
        assertThat(agent.getReceivedSessions().get(0)).isNull();
        runner.stop(true);
    }

    @Test
    void dispatchToUnknownMemberFailsTheFuture() {
        StandaloneRunner runner = new StandaloneRunner();
        runner.start();

        assertThatThrownBy(() -> runner.sendMessage(Map.of("inputs", "q"), "ghost", "control_agent", null))
                .isInstanceOf(CompletionException.class)
                .satisfies(e -> {
                    Throwable cause = e.getCause();
                    assertThat(cause).isInstanceOf(BaseError.class);
                    if (cause instanceof BaseError baseError) {
                        assertThat(baseError.getParams().get("reason_code"))
                                .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_TARGET_MEMBER_NOT_FOUND.name());
                    }
                });
        runner.stop(true);
    }

    @Test
    void interventionHandlerRewritesDispatchMessage() throws Exception {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.addInterventionHandler(
                (message, sender, recipient, messageId) -> Map.of("inputs", "rewritten"));
        runner.start();

        runner.sendMessage(Map.of("inputs", "original"), "main", "control_agent", null);
        assertThat(agent.getReceived().get(0)).containsEntry("inputs", "rewritten");
        runner.stop(true);
    }

    @Test
    void interventionHandlerFailureDoesNotBreakDispatch() {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.addInterventionHandler((message, sender, recipient, messageId) -> {
            throw new IllegalStateException("hook exploded");
        });
        runner.start();

        List<Message> messages = runner.sendMessage(Map.of("inputs", "original"), "main", "control_agent", null);
        assertThat(messages).hasSize(1);
        assertThat(agent.getReceived().get(0)).containsEntry("inputs", "original");
        runner.stop(true);
    }

    @Test
    void processNextReportsInterruptedAfterStop() {
        StandaloneRunner runner = new StandaloneRunner();
        runner.start();
        runner.stop(true);
        assertThat(runner.processNext().status()).isEqualTo(ProcessStatus.INTERRUPTED);
    }

    @Test
    void stateSnapshotCarriesMembersAndQueue() {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();
        // activate the member, then checkpoint its state
        runner.getMemberInstanceManager().getMemberInstance("main").orElseThrow().loadState("checkpoint-7");

        var state = runner.getState();
        assertThat(state.isRunning()).isTrue();
        assertThat(state.getMembersState()).containsEntry("main", "checkpoint-7");
        assertThat(state.getMessageQueueState()).isNotNull();
        runner.stop(true);
    }

    @Test
    void memberStreamingFailureYieldsMemberErrorFrame() {
        ScriptedAgent agent = new ScriptedAgent().failingWith(new IllegalStateException("member broke"));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();

        List<Message> messages = runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null);
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(String.valueOf(messages.get(0).getData().getData())).contains("member broke");
        assertThat(messages.get(0).getMetadata()).containsEntry("error", Boolean.TRUE);
        runner.stop(true);
    }

    @Test
    void dispatchFailureCarriesStableReasonAndAgentId() {
        ScriptedAgent agent = new ScriptedAgent().failingWith(new IllegalStateException("member broke"));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();

        List<Message> messages = runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null);
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).getType()).isEqualTo(MemberMessageType.ERROR);
        Map<Object, Object> payload = (Map<Object, Object>) messages.get(0).getData().getData();
        assertThat(String.valueOf(payload.get("reason"))).isEqualTo("AGENT_DISPATCH_FAILED");
        assertThat(payload).containsEntry("node_name", "控制器");
        assertThat(payload).containsEntry("agentId", "main");
        assertThat(String.valueOf(payload.get("message"))).contains("member broke");
        runner.stop(true);
    }

    @Test
    void processingFailureCarriesStableReasonAndAgentId() {
        MemberAgent exploding = new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        throw new IllegalStateException("chunk iterator exploded");
                    }

                    @Override
                    public Object next() {
                        throw new NoSuchElementException();
                    }
                };
            }

            @Override
            public Object getState() {
                return null;
            }

            @Override
            public void loadState(Object state) {
            }
        };
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> exploding).build());
        runner.start();

        List<Message> messages = runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null);
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).getType()).isEqualTo(MemberMessageType.ERROR);
        Map<Object, Object> payload = (Map<Object, Object>) messages.get(0).getData().getData();
        assertThat(String.valueOf(payload.get("reason"))).isEqualTo("MESSAGE_PROCESSING_FAILED");
        assertThat(payload).containsEntry("node_name", "控制器");
        assertThat(payload).containsEntry("agentId", "main");
        assertThat(String.valueOf(payload.get("message"))).contains("chunk iterator exploded");
        runner.stop(true);
    }

    @Test
    void joinCompletesAfterDispatchDrains() throws Exception {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();
        runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null);

        // the in-flight counter released via the response envelope bookkeeping
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (runner.messageQueue().size() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(runner.messageQueue().size()).isEqualTo(0);
        runner.stop(true);
    }

    @Test
    void sendMessageAfterStopFailsWithRunnerNotStarted() {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();
        runner.stop(true);

        assertThatThrownBy(() -> runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null))
                .isInstanceOf(BaseError.class);
    }

    @Test
    void restartActuallyDispatchesAfterStop() {
        ScriptedAgent agent = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> agent).build());
        runner.start();
        runner.stop(true);
        runner.start();

        // pre-fix: the queue stayed shut down (stopped flag + stale sentinel) so the restarted
        // pump exited immediately and every send threw 103205 while isRunning() reported true
        List<Message> messages = runner.sendMessage(Map.of("inputs", "q"), "main", "control_agent", null);
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).getData().getCode()).isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(agent.getReceived().get(0)).containsEntry("inputs", "q");
        runner.stop(true);
    }

    @Test
    void stopNonImmediateDrainsQueuedDispatchWithoutDeadlocking() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        MemberAgent blocking = new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                // per-call iterator: both dispatched calls must produce one frame each
                return new Iterator<>() {
                    private boolean produced;

                    @Override
                    public boolean hasNext() {
                        return !produced;
                    }

                    @Override
                    public Object next() {
                        produced = true;
                        calls.incrementAndGet();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            // aborted by the stop drain — finish normally
                        }
                        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish",
                                Map.of(), "");
                    }
                };
            }

            @Override
            public Object getState() {
                return null;
            }

            @Override
            public void loadState(Object state) {
            }
        };
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> blocking).build());
        runner.start();

        CompletableFuture<List<Message>> first =
                runner.sendMessageAsync(Map.of("n", 1), "main", "control_agent", null);
        Thread.sleep(200); // pump picked up the first dispatch and is inside the member
        CompletableFuture<List<Message>> second =
                runner.sendMessageAsync(Map.of("n", 2), "main", "control_agent", null);
        Thread.sleep(50); // queued; the pump is still blocked in the member

        CompletableFuture<Void> stopper = CompletableFuture.runAsync(() -> runner.stop(false));
        Thread.sleep(200); // stopper holds the runner monitor parked in join() (unfinished=2)

        // pre-fix: the pump needed the same monitor (snapshotHandlers) to finish the second
        // dispatch → deadlock; post-fix the drain completes and both dispatches are served
        release.countDown();
        stopper.get(10, TimeUnit.SECONDS);
        assertThat(first.get(5, TimeUnit.SECONDS)).hasSize(1);
        assertThat(second.get(5, TimeUnit.SECONDS)).hasSize(1);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void registeredMemberLazilyInstantiatesOnlyOnce() {
        AtomicInteger constructed = new AtomicInteger();
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main")
                .factory(cfg -> {
                    constructed.incrementAndGet();
                    return new ScriptedAgent();
                }).build());
        runner.start();

        var member = runner.getMemberInstanceManager().getMemberInstance("main").orElseThrow();
        var again = runner.getMemberInstanceManager().getMemberInstance("main").orElseThrow();
        assertThat(again).isSameAs(member);
        assertThat(constructed.get()).isEqualTo(1);
        runner.stop(true);
    }

    private static BaseError asBaseError(Throwable error) {
        if (error instanceof BaseError baseError) {
            return baseError;
        }
        throw new AssertionError("异常不是 BaseError: " + error);
    }
}
