/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

import com.openjiuwen.studio.dsl.multiagent.message.MessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.ResponseMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.SendMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.state.MessageQueueState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

/**
 * Two-queue message backbone (L2 §4.4, Python {@code core/runner/agent_message_queue.py}).
 *
 * <p>The live path uses {@code receiveQueue} only ({@code processingQueue} participates in
 * snapshots/restore, mirroring the Python oracle where {@code swap_queues} is dead code). An
 * in-flight counter emulates Python's {@code task_done()}/{@code join()} bookkeeping; a sentinel
 * envelope replaces the Python {@code None} shutdown marker (Java queues reject null).</p>
 *
 * @since 0.1.1
 */
public class AgentMessageQueue {
    /**
     * Java replacement for the Python {@code shutdown_sentinel = None} (identity-compared).
     *
     * @since 0.1.1
     */
    public static final MessageEnvelope SHUTDOWN_SENTINEL;

    private static final Logger LOG = Logger.getLogger(AgentMessageQueue.class.getName());
    private static final String SHUTDOWN_SENTINEL_MESSAGE = "__shutdown_sentinel__";

    static {
        SHUTDOWN_SENTINEL = new SendMessageEnvelope(SHUTDOWN_SENTINEL_MESSAGE, null, null, null,
                SHUTDOWN_SENTINEL_MESSAGE, null);
    }

    private final ReentrantLock queueLock = new ReentrantLock();
    private final Condition allDone = queueLock.newCondition();
    private final AtomicInteger unfinished = new AtomicInteger();
    private final LinkedBlockingQueue<MessageEnvelope> receiveQueue = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<MessageEnvelope> processingQueue = new LinkedBlockingQueue<>();
    private volatile boolean stopped;

    /**
     * Python {@code QueueStoppedError} parity.
     *
     * @since 0.1.1
     */
    public static final class QueueStoppedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * Constructor.
         *
         * @param message description
         * @since 0.1.1
         */
        public QueueStoppedException(String message) {
            super(message);
        }
    }

    /**
     * Python {@code put} parity — fails after shutdown (except for the sentinel).
     *
     * @param envelope envelope to enqueue
     * @throws QueueStoppedException when the queue has been stopped
     * @since 0.1.1
     */
    public void put(MessageEnvelope envelope) {
        queueLock.lock();
        try {
            if (stopped && envelope != SHUTDOWN_SENTINEL) {
                throw new QueueStoppedException("Queue has been stopped");
            }
            unfinished.incrementAndGet();
            receiveQueue.add(envelope);
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Python {@code get_next_for_processing} parity — blocks until an envelope or the shutdown
     * sentinel arrives; returns empty for the sentinel.
     *
     * @return next envelope, or empty on shutdown
     * @throws QueueStoppedException when stopped and empty
     * @since 0.1.1
     */
    public Optional<MessageEnvelope> getNextForProcessing() {
        if (stopped && size() == 0) {
            throw new QueueStoppedException("Queue has been stopped and is empty");
        }
        MessageEnvelope envelope;
        try {
            envelope = receiveQueue.take();
        } catch (InterruptedException e) {
            // the sentinel (cooperative shutdown) is the primary stop signal; an interrupted
            // take is treated as a shutdown request without re-raising Thread.interrupt
            return Optional.empty();
        }
        if (envelope == SHUTDOWN_SENTINEL) {
            decrementUnfinishedClamped();
            return Optional.empty();
        }
        return Optional.of(envelope);
    }

    /**
     * Python {@code mark_message_completed} parity — releases one in-flight unit and wakes
     * joiners.
     *
     * @param messageId message id
     * @since 0.1.1
     */
    public void markMessageCompleted(String messageId) {
        try {
            decrementUnfinishedClamped();
            notifyJoiners();
        } catch (IllegalStateException e) {
            LOG.warning("Failed to cleanup message: " + messageId + " state: " + e.getMessage());
        }
    }

    /**
     * Python {@code mark_message_failed} parity — releases one in-flight unit and wakes joiners.
     *
     * @param messageId message id
     * @param error failure description
     * @since 0.1.1
     */
    public void markMessageFailed(String messageId, String error) {
        try {
            decrementUnfinishedClamped();
            notifyJoiners();
        } catch (IllegalStateException e) {
            LOG.warning("Failed to cleanup message: " + messageId + " state: " + error);
        }
    }

    private void notifyJoiners() {
        queueLock.lock();
        try {
            allDone.signalAll();
        } finally {
            queueLock.unlock();
        }
    }

    private void decrementUnfinishedClamped() {
        // M-13: 防负 — 恢复/重复标记场景下计数不应跌破 0
        unfinished.updateAndGet(v -> Math.max(0, v - 1));
    }

    /**
     * Python {@code qsize} parity — receive + processing sizes.
     *
     * @return total queued envelopes
     * @since 0.1.1
     */
    public int size() {
        return receiveQueue.size() + processingQueue.size();
    }

    /**
     * Python {@code join} parity — waits until all in-flight units complete.
     *
     * @throws InterruptedException when interrupted while waiting
     * @since 0.1.1
     */
    public void join() throws InterruptedException {
        queueLock.lockInterruptibly();
        try {
            while (unfinished.get() > 0) {
                allDone.await();
            }
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Synchronously takes every envelope left in the receive queue (non-blocking, empty-safe)
     * and returns them in order. Used by the drain path of {@code StandaloneRunner#stop(false)}
     * so a response envelope enqueued just before the pump shutdown is still completed instead
     * of being stranded by the pump interruption.
     *
     * @return remaining envelopes in FIFO order
     * @since 0.1.1
     */
    public List<MessageEnvelope> drainRemaining() {
        List<MessageEnvelope> remaining = new ArrayList<>();
        receiveQueue.drainTo(remaining);
        return remaining;
    }

    /**
     * Python {@code clear} parity — re-opens and drains both queues.
     *
     * @since 0.1.1
     */
    public void clear() {
        queueLock.lock();
        try {
            stopped = false;
            receiveQueue.clear();
            processingQueue.clear();
            unfinished.set(0);
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Python {@code shutdown} parity — clears, marks stopped and pushes the sentinel so blocked
     * consumers wake up. The check-then-act of {@link #put} is guarded by the same
     * {@code queueLock}: an envelope either lands before the sentinel (and is drained) or is
     * rejected — it can never be stranded behind the sentinel.
     *
     * @since 0.1.1
     */
    public void shutdown() {
        queueLock.lock();
        try {
            receiveQueue.clear();
            processingQueue.clear();
            unfinished.set(0);
            stopped = true;
            receiveQueue.add(SHUTDOWN_SENTINEL);
        } finally {
            queueLock.unlock();
        }
        notifyJoiners();
    }

    /**
     * isStopped.
     *
     * @return true after shutdown
     * @since 0.1.1
     */
    public boolean isStopped() {
        return stopped;
    }

    /**
     * Python {@code get_state} parity — drains both queues to serialized snapshots and re-puts
     * them (receive queue re-puts everything including a sentinel; processing queue skips the
     * sentinel, mirroring the oracle's quirk). Java hardening: the shutdown sentinel itself is
     * never serialized — restoring it would rebuild a live dispatch envelope (the identity check
     * fails after the round trip) and re-arm a bogus send.
     *
     * @return queue snapshot
     * @since 0.1.1
     */
    public MessageQueueState getState() {
        queueLock.lock();
        try {
            List<Map<String, Object>> receiveMessages = new ArrayList<>();
            List<MessageEnvelope> receiveBuffer = new ArrayList<>();
            receiveQueue.drainTo(receiveBuffer);
            for (MessageEnvelope envelope : receiveBuffer) {
                if (envelope != SHUTDOWN_SENTINEL) {
                    receiveMessages.add(envelope.toDict());
                }
                receiveQueue.add(envelope);
            }
            List<Map<String, Object>> processingMessages = new ArrayList<>();
            List<MessageEnvelope> processingBuffer = new ArrayList<>();
            processingQueue.drainTo(processingBuffer);
            for (MessageEnvelope envelope : processingBuffer) {
                processingMessages.add(envelope.toDict());
                if (envelope != SHUTDOWN_SENTINEL) {
                    processingQueue.add(envelope);
                }
            }
            return new MessageQueueState(receiveMessages, processingMessages,
                    java.time.Instant.now().toString());
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Python {@code load_state} parity — clears and re-enqueues restored envelopes; per-item
     * failures are logged and skipped.
     *
     * @param state snapshot to restore
     * @since 0.1.1
     */
    public void loadState(MessageQueueState state) {
        if (state == null) {
            return;
        }
        clear();
        queueLock.lock();
        try {
            for (Map<String, Object> data : state.getReceiveQueueMessages()) {
                try {
                    MessageEnvelope envelope = MessageEnvelope.fromDict(data);
                    // defensive: a snapshot that somehow captured the sentinel must not re-arm a
                    // live dispatch (the identity check fails after the fromDict round trip)
                    if (envelope != SHUTDOWN_SENTINEL
                            && !SHUTDOWN_SENTINEL_MESSAGE.equals(envelope.getMessage())) {
                        // M-13: oracle asyncio.Queue.put 计入 _unfinished_tasks — 恢复的挂起消息
                        // 必须计入 unfinished,否则 join() 立即返回且计数可为负
                        // 计数必须先于入队:getNextForProcessing() 不持 queueLock,消费者可在
                        // add 与 increment 之间取走消息并 markMessageCompleted(减 0 钳制),
                        // 计数被永久钉在 1 → join() 挂死(同 put() 的安全次序 :87-88)
                        unfinished.incrementAndGet();
                        receiveQueue.add(envelope);
                    }
                } catch (IllegalArgumentException | IllegalStateException e) {
                    LOG.warning("Failed to restore receive queue message: " + e.getMessage());
                }
            }
            for (Map<String, Object> data : state.getProcessingQueueMessages()) {
                try {
                    MessageEnvelope envelope = MessageEnvelope.fromDict(data);
                    if (envelope instanceof ResponseMessageEnvelope) {
                        processingQueue.add(envelope);
                    }
                } catch (IllegalArgumentException | IllegalStateException e) {
                    LOG.warning("Failed to restore processing queue message: " + e.getMessage());
                }
            }
        } finally {
            queueLock.unlock();
        }
    }
}
