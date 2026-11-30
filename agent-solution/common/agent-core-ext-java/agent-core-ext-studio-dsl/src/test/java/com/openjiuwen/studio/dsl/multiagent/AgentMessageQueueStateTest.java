/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.message.MessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.ResponseMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.SendMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.runner.AgentMessageQueue;
import com.openjiuwen.studio.dsl.multiagent.state.MessageQueueState;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * L2 §7.4 {@code AgentMessageQueueStateTest} — envelope serialization round trips (future /
 * stream handler excluded) and queue snapshot/restore.
 *
 * @since 0.1.1
 */
class AgentMessageQueueStateTest {
    @Test
    void sendEnvelopeRoundTripExcludesFutureAndStreamHandler() {
        SendMessageEnvelope envelope = new SendMessageEnvelope(Map.of("inputs", "hi"), "control_agent", "a",
                new StreamHandler(), "msg-1", new CompletableFuture<>());

        Map<String, Object> data = envelope.toDict();
        assertThat(data.get("type")).isEqualTo(SendMessageEnvelope.ENVELOPE_TYPE);
        assertThat(data).doesNotContainKeys("future", "stream_handler");

        SendMessageEnvelope restored = SendMessageEnvelope.fromDict(data);
        assertThat(restored.getMessageId()).isEqualTo("msg-1");
        assertThat(restored.getSender()).isEqualTo("control_agent");
        assertThat(restored.getRecipient()).isEqualTo("a");
        assertThat(restored.getFuture()).isNull();
        assertThat(restored.getStreamHandler()).isNull();
        assertThat(restored.getMessage()).isEqualTo(Map.of("inputs", "hi"));
    }

    @Test
    void responseEnvelopeRoundTripKeepsMessagesLossless() {
        List<Message> results = List.of(new Message(MemberMessageType.STREAM, "a",
                new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), "e1")));
        ResponseMessageEnvelope envelope = new ResponseMessageEnvelope(results, "a", "control_agent",
                "msg-1", new CompletableFuture<>());

        ResponseMessageEnvelope restored = ResponseMessageEnvelope.fromDict(envelope.toDict());
        assertThat(restored.getOriginalMessageId()).isEqualTo("msg-1");
        assertThat(restored.getFuture()).isNull();
        assertThat(restored.getMessage()).isInstanceOf(List.class);
        Message message = ((List<?>) restored.getMessage()).stream()
                .filter(Message.class::isInstance)
                .map(Message.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(message.getType()).isEqualTo(MemberMessageType.STREAM);
        assertThat(message.getAgentId()).isEqualTo("a");
        assertThat(message.getData().getCode()).isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(message.getData().getExecutionId()).isEqualTo("e1");
    }

    @Test
    void fromDictRejectsUnknownEnvelopeType() {
        assertThatThrownBy(() -> MessageEnvelope.fromDict(Map.of("type", "Bogus", "message", Map.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown envelope type");
    }

    @Test
    void snapshotReputsQueuesAndSkipsSentinelOnProcessingSide() {
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.put(new SendMessageEnvelope(Map.of("inputs", "1"), "control_agent", "a", null, "m1", null));
        queue.put(new SendMessageEnvelope(Map.of("inputs", "2"), "control_agent", "b", null, "m2", null));

        MessageQueueState state = queue.getState();
        assertThat(state.getReceiveQueueMessages()).hasSize(2);
        assertThat(queue.size()).isEqualTo(2);

        queue.loadState(state);
        assertThat(queue.size()).isEqualTo(2);
    }

    @Test
    void loadStateSkipsBrokenEntries() {
        AgentMessageQueue queue = new AgentMessageQueue();
        MessageQueueState state = new MessageQueueState(
                List.of(Map.of("type", "Bogus"), Map.of("type", "SendMessageEnvelope", "message",
                        Map.of("type", "dict", "data", Map.of("inputs", "ok")), "sender", "s",
                        "recipient", "r", "message_id", "m3")),
                List.of(), "2026-09-02T00:00:00Z");

        queue.loadState(state);
        assertThat(queue.size()).isEqualTo(1);
    }

    @Test
    void shutdownStopsQueueAndWakesConsumer() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue();
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            executor.submit(() -> {
                try {
                    queue.getNextForProcessing();
                } catch (AgentMessageQueue.QueueStoppedException ignored) {
                    // stopped-and-empty path
                }
            });
            Thread.sleep(100);

            queue.shutdown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }
        assertThat(queue.isStopped()).isTrue();
        assertThatThrownBy(() -> queue.put(new SendMessageEnvelope("x", null, "a", null)))
                .isInstanceOf(AgentMessageQueue.QueueStoppedException.class);
    }

    @Test
    void inFlightJoinCompletesAfterMarkCompleted() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.put(new SendMessageEnvelope("x", null, "a", null));
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            executor.submit(() -> {
                try {
                    if (queue.getNextForProcessing().isPresent()) {
                        queue.markMessageCompleted("m");
                    }
                } catch (AgentMessageQueue.QueueStoppedException ignored) {
                    // ignore
                }
            });

            queue.join();
            assertThat(queue.size()).isEqualTo(0);
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void putAndShutdownAreAtomicNoEnvelopeIsStrandedBehindTheSentinel() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue();
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean stopPutter = new AtomicBoolean();
        AtomicInteger accepted = new AtomicInteger();
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            executor.submit(() -> {
                start.countDown();
                while (!stopPutter.get()) {
                    try {
                        queue.put(new SendMessageEnvelope("m", null, "main", null,
                                MessageEnvelope.randomMessageId(), null));
                        accepted.incrementAndGet();
                    } catch (AgentMessageQueue.QueueStoppedException e) {
                        break;
                    }
                }
            });
            start.await();
            Thread.sleep(10); // let some puts land
            queue.shutdown();
            stopPutter.set(true);
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }

        // every accepted put happened-before the sentinel (shared lock): they are all still in
        // front of it and can never be stranded behind it
        List<MessageEnvelope> remaining = new java.util.ArrayList<>();
        queue.getState(); // snapshot exercises the sentinel-skip path while the queue is stopped
        queue.getNextForProcessing(); // the sentinel → empty, ends the live stream
        // drain the rest without blocking: nothing may remain after the sentinel was consumed
        try {
            queue.getNextForProcessing().ifPresent(remaining::add);
        } catch (AgentMessageQueue.QueueStoppedException expected) {
            // stopped and empty — exactly the no-stranded-envelope invariant
        }
        assertThat(remaining).isEmpty();
        assertThat(accepted.get()).isGreaterThan(0);
    }

    @Test
    void stoppedQueueSnapshotExcludesTheShutdownSentinel() {
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.put(new SendMessageEnvelope("m", "control_agent", "main", null, "id-1", null));
        queue.shutdown();

        MessageQueueState snapshot = queue.getState();
        // shutdown cleared the live envelope; the sentinel stays live (wakes the pump) but is
        // never serialized — restoring it would re-arm a bogus dispatch
        assertThat(snapshot.getReceiveQueueMessages()).isEmpty();
        assertThat(queue.getNextForProcessing()).isEmpty();
    }

    @Test
    void restoredSentinelEnvelopeIsSkippedNotDispatched() {
        Map<String, Object> sentinelData = new LinkedHashMap<>();
        sentinelData.put("type", SendMessageEnvelope.ENVELOPE_TYPE);
        sentinelData.put("message", "__shutdown_sentinel__");
        sentinelData.put("sender", null);
        sentinelData.put("recipient", null);
        sentinelData.put("metadata", null);
        sentinelData.put("message_id", "__shutdown_sentinel__");
        MessageQueueState state = new MessageQueueState(List.of(sentinelData), List.of(), "t");

        AgentMessageQueue queue = new AgentMessageQueue();
        queue.loadState(state);

        // nothing re-armed: the restored "sentinel" envelope must not be dispatchable
        assertThat(queue.size()).isZero();
    }

    @Test
    void loadStateRebuildsUnfinishedCountForJoin() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.loadState(snapshotWithOnePendingMessage());
        assertThat(queue.size()).isEqualTo(1);

        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            Future<?> joiner = startJoiner(executor, queue);
            Thread.sleep(500);
            // pre-fix: loadState left unfinished=0, join() returned at once and the joiner is done
            assertThat(joiner).isNotDone();

            // consume the restored pending message and mark it completed — join must now return
            MessageEnvelope pending = queue.getNextForProcessing().orElseThrow();
            queue.markMessageCompleted(pending.getMessageId());
            // join() 已返回：任务在 5s 内完成（get 超时即测试失败，等价原 join(5000)）
            joiner.get(5, TimeUnit.SECONDS);
            assertThat(joiner).isDone();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void spuriousCompletionDoesNotUnderflowInFlightAccounting() throws Exception {
        AgentMessageQueue queue = new AgentMessageQueue();
        queue.markMessageCompleted("ghost");
        queue.markMessageFailed("ghost", "ghost");
        queue.put(new SendMessageEnvelope("x", "control_agent", "main", null, "m-live", null));

        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            Future<?> joiner = startJoiner(executor, queue);
            Thread.sleep(500);
            // pre-fix: two ghost decrements left the counter at -1, the put brought it back to 0
            // and join() returned at once even though one message was still in flight
            assertThat(joiner).isNotDone();

            MessageEnvelope live = queue.getNextForProcessing().orElseThrow();
            queue.markMessageCompleted(live.getMessageId());
            // join() 已返回：任务在 5s 内完成（get 超时即测试失败，等价原 join(5000)）
            joiner.get(5, TimeUnit.SECONDS);
            assertThat(joiner).isDone();
        } finally {
            executor.shutdownNow();
        }
    }

    private static Future<?> startJoiner(ExecutorService executor, AgentMessageQueue queue) {
        return executor.submit(() -> {
            try {
                queue.join();
            } catch (InterruptedException ignored) {
                // 测试清理（executor.shutdownNow）触发的协作式中断：结束等待即可，不重挂中断标志
                // （线程池线程复用，残留中断标志会污染后续任务）
            }
        });
    }

    private static MessageQueueState snapshotWithOnePendingMessage() {
        AgentMessageQueue source = new AgentMessageQueue();
        source.put(new SendMessageEnvelope("x", "control_agent", "main", null, "m-pending", null));
        MessageQueueState state = source.getState();
        assertThat(state.getReceiveQueueMessages()).hasSize(1);
        return state;
    }
}
