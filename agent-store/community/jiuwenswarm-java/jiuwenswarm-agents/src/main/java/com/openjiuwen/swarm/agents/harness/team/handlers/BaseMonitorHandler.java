/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.agentteams.monitor.TeamMonitor;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Shared lifecycle for handlers that wrap a TeamMonitor.
 *
 * <p>Provides the shared lifecycle (start/stop), event queue, and events()
 * iterator. Subclasses implement {@link #collectEvents()} to consume the
 * appropriate monitor stream.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/handlers/base_monitor_handler.py}.
 *
 * <p>Agent Core Java exposes a synchronous blocking iterator. Collection runs
 * on the owned daemon thread while lifecycle calls are delegated to the real
 * monitor or typed workflow source.
 */
public abstract class BaseMonitorHandler {

    private static final Logger LOGGER = Logger.getLogger(BaseMonitorHandler.class.getName());

    public static final int MONITOR_EVENT_QUEUE_MAXSIZE = 64;

    /**
     * Bounded queue that keeps recent state without evicting messages first.
     *
     * <p>State notifications are reconstructable from the terminal team snapshot,
     * while {@code team.message} events are not. When the queue is full, discard
     * the oldest reconstructable event first. If every queued item is protected,
     * the oldest item is still discarded so memory remains strictly bounded.
     */
    public static class DropOldestQueue {
        private final java.util.List<Object> items = new java.util.ArrayList<>();
        private final int maxSize;
        final AtomicInteger droppedCount = new AtomicInteger(0);
        private final Object lock = new Object();

        public DropOldestQueue() {
            this(MONITOR_EVENT_QUEUE_MAXSIZE);
        }

        public DropOldestQueue(int maxSize) {
            this.maxSize = maxSize;
        }

        /**
         * Return whether an item is protected from being dropped first.
         *
         * <p>Stop sentinels (null) and message/broadcast events are protected.
         */
        static boolean isProtected(Object item) {
            if (item == null) {
                return true;
            }
            if (item instanceof Map<?, ?> map) {
                Object eventType = map.get("event_type");
                return "team.message".equals(eventType);
            }
            return false;
        }

        /**
         * Put an item into the queue, dropping the oldest non-protected item if full.
         */
        public void putNowait(Object item) {
            synchronized (lock) {
                if (items.size() >= maxSize) {
                    int dropIndex = -1;
                    for (int i = 0; i < items.size(); i++) {
                        if (!isProtected(items.get(i))) {
                            dropIndex = i;
                            break;
                        }
                    }
                    if (dropIndex >= 0) {
                        items.remove(dropIndex);
                        droppedCount.incrementAndGet();
                    } else if (isProtected(item)) {
                        items.remove(0);
                        droppedCount.incrementAndGet();
                    } else {
                        droppedCount.incrementAndGet();
                        return;
                    }
                }
                items.add(item);
                lock.notifyAll();
            }
        }

        /**
         * Try to take an item from the queue with a timeout.
         *
         * @param timeoutMs timeout in milliseconds
         * @return the item, or null on timeout
         */
        public Object poll(long timeoutMs) throws InterruptedException {
            synchronized (lock) {
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (items.isEmpty()) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        return null;
                    }
                    lock.wait(remaining);
                }
                return items.remove(0);
            }
        }

        public boolean isEmpty() {
            synchronized (lock) {
                return items.isEmpty();
            }
        }

        public int size() {
            synchronized (lock) {
                return items.size();
            }
        }

        public int getDroppedCount() {
            return droppedCount.get();
        }
    }

    protected final Object monitor;
    protected final String sessionId;
    protected final DropOldestQueue eventQueue;
    protected final AtomicBoolean running = new AtomicBoolean(false);
    protected Thread collectThread;
    protected Thread consumerThread;

    /**
     * Create a handler wrapping a monitor for the given session.
     *
     * @param monitor   the Team monitor or typed workflow source
     * @param sessionId session identifier
     */
    public BaseMonitorHandler(Object monitor, String sessionId) {
        this.monitor = java.util.Objects.requireNonNull(monitor, "monitor");
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        this.sessionId = sessionId.strip();
        this.eventQueue = new DropOldestQueue();
    }

    /**
     * Return the session id.
     */
    public String getSessionId() {
        return sessionId;
    }

    /**
     * Return whether the handler is running.
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Register the single thread that drains events() for this handler.
     */
    public void setConsumerThread(Thread task) {
        Thread previous = consumerThread;
        if (previous != null && previous != task && previous.isAlive()) {
            task.interrupt();
            throw new RuntimeException("monitor consumer task is already running");
        }
        consumerThread = task;
    }

    /**
     * Stop the consumer thread.
     */
    void stopConsumerThread() {
        Thread task = consumerThread;
        consumerThread = null;
        if (task == null || task == Thread.currentThread()) {
            return;
        }
        if (task.isAlive()) {
            task.interrupt();
        }
        try {
            task.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception exc) {
            LOGGER.warning("[BaseMonitorHandler] consumer task join failed: " + exc.getMessage());
        }
    }

    /**
     * Start monitoring: start the underlying monitor and spawn the collect thread.
     */
    public void start() {
        if (running.get()) {
            return;
        }
        startMonitor();
        running.set(true);
        collectThread = new Thread(this::collectEventsSafe, "monitor-collect-" + sessionId);
        collectThread.setDaemon(true);
        collectThread.start();
    }

    /**
     * Stop monitoring: stop the underlying monitor and wait for the collect task to drain.
     */
    public void stop() {
        if (!running.get() && collectThread == null && consumerThread == null) {
            return;
        }
        running.set(false);
        try {
            stopMonitor();
            if (collectThread != null) {
                collectThread.join(5000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warning("[BaseMonitorHandler] collect task stop interrupted: session_id=" + sessionId);
        } catch (Exception exc) {
            LOGGER.warning("[BaseMonitorHandler] monitor stop failed: " + exc.getMessage());
        } finally {
            if (collectThread != null && collectThread.isAlive()) {
                collectThread.interrupt();
                try {
                    collectThread.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            collectThread = null;
            eventQueue.putNowait(null); // stop sentinel
            stopConsumerThread();
        }
    }

    /**
     * Yield event dicts from the internal queue.
     *
     * <p>Terminates on the null sentinel placed by stop(). Falls back to a
     * timeout loop so callers polling while running also exit cleanly if
     * stop() is called between poll() calls.
     *
     * @return an iterable of event maps, or null when the stream terminates
     */
    public java.util.Iterator<Map<String, Object>> eventsIterator() {
        return new java.util.Iterator<>() {
            private Map<String, Object> nextItem;

            @Override
            public boolean hasNext() {
                while (true) {
                    try {
                        Object item = eventQueue.poll(100);
                        if (item == null) {
                            if (!running.get()) {
                                return false;
                            }
                            continue;
                        }
                        if (item instanceof Map<?, ?> map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> typed = (Map<String, Object>) map;
                            nextItem = typed;
                            return true;
                        }
                        return false;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }

            @Override
            public Map<String, Object> next() {
                return nextItem;
            }
        };
    }

    /**
     * Consume from the monitor stream and push processed dicts to eventQueue.
     *
     * <p>Called as a thread by start(). Exits naturally when the monitor stream
     * terminates (stop() sends a null sentinel to the monitor queue).
     */
    protected abstract void collectEvents();

    private void startMonitor() {
        if (monitor instanceof TeamMonitor teamMonitor) {
            teamMonitor.start();
            return;
        }
        if (monitor instanceof WorkflowEventSource source) {
            source.start();
            return;
        }
        throw new IllegalStateException("Unsupported monitor source: " + monitor.getClass().getName());
    }

    private void stopMonitor() {
        if (monitor instanceof TeamMonitor teamMonitor) {
            teamMonitor.stop();
        } else if (monitor instanceof WorkflowEventSource source) {
            source.stop();
        }
    }

    /**
     * Safe wrapper for collectEvents that catches exceptions.
     */
    private void collectEventsSafe() {
        try {
            collectEvents();
        } catch (Exception exc) {
            LOGGER.warning("[BaseMonitorHandler] collect events failed: session_id="
                    + sessionId + " error=" + exc.getMessage());
        }
    }
}
