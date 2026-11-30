/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * per-task 事件缓冲：解耦任务执行与 SSE 连接，支撑断线重连的事件级重放。
 *
 * <p>语义对齐 DA 侧 TaskEventBuffer（deepanalyze 仓 task-event-buffer.ts）：</p>
 * <ul>
 *   <li>事件 id 为 {taskId}-{seq}，seq 任务内从 1 单调递增；</li>
 *   <li>容量超限先逐出最老 content_delta/thinking_delta/tool_result_delta，再逐出最老
 *   非受保护事件，受保护集（结果完整性事件）不逐出；</li>
 *   <li>getEventsSince 的 lastEventId 未知（被逐出或进程重启）时重放全量，由客户端去重容忍；</li>
 *   <li>任务完成后缓冲保留 completedTtlMs（默认 30 分钟）供迟到重连，周期 GC。</li>
 * </ul>
 *
 * <p>线程纪律：push 在 per-task 锁内完成"追加 + 通知"，订阅者按 seq 顺序收事件；
 * 订阅者异常吞咽，不影响缓冲与其他订阅者（DA 同源语义）。GC 由单线程池承载长循环
 * （1 秒粒度轮询退出标志，协作式停止，不中断线程）。</p>
 *
 * @since 0.1.1
 */
public class DaTaskEventBuffer {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaTaskEventBuffer.class);

    /** 优先逐出的增量类事件（重放价值最低）。 */
    private static final Set<String> DELTA_EVENTS = Set.of("content_delta", "thinking_delta", "tool_result_delta");

    /** 受保护事件集：结果完整性事件，任何逐出策略不得触碰（与 DA PROTECTED_EVENTS 一致）。 */
    private static final Set<String> PROTECTED_EVENTS = Set.of("push_content", "push_content_chunk", "complete",
            "done", "error", "cancelled", "workflow_complete", "workflow_event", "workflow_start", "subagent_start",
            "subagent_end", "message_queued", "message_accepted");

    private static final long GC_PERIOD_MS = 60_000L;

    private static final long GC_POLL_STEP_MS = 1_000L;

    private final int maxEventsPerTask;
    private final long completedTtlMs;
    private final Map<String, TaskBuffer> buffers = new ConcurrentHashMap<>();
    private final AtomicBoolean isRunning = new AtomicBoolean(true);
    private final ExecutorService gcExecutor;

    /**
     * 构造缓冲并启动 GC 长循环（单线程池承载，守护线程）。
     *
     * @param maxEventsPerTask 单任务事件容量上限
     * @param completedTtlMs 已完成任务缓冲保留时长（毫秒）
     */
    public DaTaskEventBuffer(int maxEventsPerTask, long completedTtlMs) {
        this.maxEventsPerTask = maxEventsPerTask;
        this.completedTtlMs = completedTtlMs;
        // 线程经默认工厂产出后在池工厂内定制，注册未捕获异常处理器
        this.gcExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("da-event-buffer-gc");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((threadRef, failure) ->
                    LOGGER.error("da event buffer gc thread error: {}", failure.getMessage()));
            return thread;
        });
        this.gcExecutor.execute(this::gcLoop);
    }

    /**
     * 推入事件并通知全部订阅者。
     *
     * @param taskId 任务 id
     * @param event 事件名
     * @param data 载荷
     * @return 事件 id（{taskId}-{seq}）
     */
    public String push(String taskId, String event, Object data) {
        TaskBuffer buffer = buffers.computeIfAbsent(taskId, key -> new TaskBuffer());
        DaEventEnvelope envelope;
        synchronized (buffer) {
            envelope = new DaEventEnvelope(taskId + "-" + buffer.nextSeq, event, data, buffer.nextSeq,
                    System.currentTimeMillis());
            buffer.nextSeq++;
            buffer.events.add(envelope);
            evictIfOverCapacity(buffer);
            for (Subscriber subscriber : new HashSet<>(buffer.subscribers)) {
                notifySafely(subscriber, envelope);
            }
        }
        return envelope.id();
    }

    /**
     * 订阅实时事件。
     *
     * @param taskId 任务 id
     * @param subscriber 订阅者
     * @return 订阅句柄（close 退订）
     */
    public Subscription subscribe(String taskId, Subscriber subscriber) {
        TaskBuffer buffer = buffers.computeIfAbsent(taskId, key -> new TaskBuffer());
        synchronized (buffer) {
            buffer.subscribers.add(subscriber);
        }
        return () -> {
            synchronized (buffer) {
                buffer.subscribers.remove(subscriber);
            }
        };
    }

    /**
     * 续传查询：lastEventId 为空返回全量；命中返回其后切片；未知返回全量（客户端去重容忍）。
     *
     * @param taskId 任务 id
     * @param lastEventId 上次收到的最大事件 id（可为空）
     * @return 续传区间事件（快照）
     */
    public List<DaEventEnvelope> getEventsSince(String taskId, String lastEventId) {
        TaskBuffer buffer = buffers.get(taskId);
        if (buffer == null) {
            return List.of();
        }
        synchronized (buffer) {
            if (lastEventId == null || lastEventId.isBlank()) {
                return List.copyOf(buffer.events);
            }
            for (int index = 0; index < buffer.events.size(); index++) {
                if (buffer.events.get(index).id().equals(lastEventId)) {
                    return List.copyOf(buffer.events.subList(index + 1, buffer.events.size()));
                }
            }
            return List.copyOf(buffer.events);
        }
    }

    /**
     * 判断任务缓冲是否存在。
     *
     * @param taskId 任务 id
     * @return 存在返回 true
     */
    public boolean has(String taskId) {
        return buffers.containsKey(taskId);
    }

    /**
     * 判断任务是否已完成。
     *
     * @param taskId 任务 id
     * @return 已完成返回 true
     */
    public boolean isCompleted(String taskId) {
        TaskBuffer buffer = buffers.get(taskId);
        if (buffer == null) {
            return false;
        }
        synchronized (buffer) {
            return buffer.completed;
        }
    }

    /**
     * 标记任务完成；缓冲保留 completedTtlMs 供迟到重连。
     *
     * @param taskId 任务 id
     */
    public void markCompleted(String taskId) {
        TaskBuffer buffer = buffers.get(taskId);
        if (buffer == null) {
            return;
        }
        synchronized (buffer) {
            buffer.completed = true;
            buffer.completedAt = System.currentTimeMillis();
        }
    }

    /**
     * 重开任务缓冲（中断回答续跑场景）：清除完成标记，事件 seq 继续单调递增，
     * 在途/重连订阅者无感接收续跑事件。
     *
     * @param taskId 任务 id
     */
    public void reopen(String taskId) {
        TaskBuffer buffer = buffers.computeIfAbsent(taskId, key -> new TaskBuffer());
        synchronized (buffer) {
            buffer.completed = false;
            buffer.completedAt = 0L;
        }
    }

    /**
     * 绑定任务属主键（创建时记录，重放时校验；IDOR 防护）。
     *
     * @param taskId 任务 id
     * @param ownerKey 属主键（创建请求的 sessionId）
     */
    public void bindOwner(String taskId, String ownerKey) {
        if (ownerKey == null || ownerKey.isBlank()) {
            return;
        }
        TaskBuffer buffer = buffers.computeIfAbsent(taskId, key -> new TaskBuffer());
        synchronized (buffer) {
            if (buffer.ownerKey == null) {
                buffer.ownerKey = ownerKey;
            }
        }
    }

    /**
     * 校验属主键是否匹配（重放请求的 sessionId 与创建时绑定值比对；fail-closed：
     * 未绑定属主键的任务一律不匹配）。
     *
     * @param taskId 任务 id
     * @param ownerKey 待校验属主键
     * @return 匹配返回 true
     */
    public boolean isOwner(String taskId, String ownerKey) {
        TaskBuffer buffer = buffers.get(taskId);
        if (buffer == null || ownerKey == null) {
            return false;
        }
        synchronized (buffer) {
            return buffer.ownerKey != null && buffer.ownerKey.equals(ownerKey);
        }
    }

    /**
     * 协作式停止 GC 长循环并清空缓冲（容器销毁钩子）。
     */
    public void destroy() {
        isRunning.set(false);
        gcExecutor.shutdown();
        try {
            if (!gcExecutor.awaitTermination(GC_POLL_STEP_MS * 3, TimeUnit.MILLISECONDS)) {
                LOGGER.debug("da event buffer gc loop did not stop within grace period");
            }
        } catch (InterruptedException failure) {
            LOGGER.debug("da event buffer destroy wait interrupted: {}", failure.getMessage());
        }
        buffers.clear();
    }

    /**
     * GC 入口（周期调用）：清理完成超过保留期的缓冲。
     */
    void gc() {
        long now = System.currentTimeMillis();
        buffers.entrySet().removeIf(entry -> {
            TaskBuffer buffer = entry.getValue();
            synchronized (buffer) {
                return buffer.completed && now - buffer.completedAt > completedTtlMs;
            }
        });
    }

    private void gcLoop() {
        while (isRunning.get()) {
            gcSafely();
            sleepUntilNextRun();
        }
    }

    private void sleepUntilNextRun() {
        long deadline = System.currentTimeMillis() + GC_PERIOD_MS;
        while (isRunning.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(GC_POLL_STEP_MS);
            } catch (InterruptedException failure) {
                LOGGER.debug("da event buffer gc sleep interrupted: {}", failure.getMessage());
                return;
            }
        }
    }

    private void gcSafely() {
        try {
            gc();
        } catch (IllegalStateException | IllegalArgumentException failure) {
            LOGGER.warn("da event buffer gc failed: {}", failure.getMessage());
        }
    }

    private void evictIfOverCapacity(TaskBuffer buffer) {
        if (buffer.events.size() <= maxEventsPerTask) {
            return;
        }
        int deltaIndex = firstIndex(buffer, true);
        if (deltaIndex >= 0) {
            buffer.events.remove(deltaIndex);
            return;
        }
        int nonProtectedIndex = firstIndex(buffer, false);
        if (nonProtectedIndex >= 0) {
            buffer.events.remove(nonProtectedIndex);
            return;
        }
        buffer.events.remove(0);
    }

    private int firstIndex(TaskBuffer buffer, boolean deltaOnly) {
        for (int index = 0; index < buffer.events.size(); index++) {
            String event = buffer.events.get(index).event();
            if (PROTECTED_EVENTS.contains(event)) {
                continue;
            }
            if (!deltaOnly || DELTA_EVENTS.contains(event)) {
                return index;
            }
        }
        return -1;
    }

    private void notifySafely(Subscriber subscriber, DaEventEnvelope envelope) {
        try {
            subscriber.onEvent(envelope);
        } catch (IllegalStateException failure) {
            LOGGER.debug("da event subscriber rejected event {}: {}", envelope.id(), failure.getMessage());
        }
    }

    /**
     * SSE 实时事件订阅者。
     *
     * @since 0.1.1
     */
    public interface Subscriber {
        /**
         * 接收一个事件（按 seq 顺序回调）。
         *
         * @param envelope 事件信封
         */
        void onEvent(DaEventEnvelope envelope);
    }

    /**
     * 订阅句柄：close 退订。
     *
     * @since 0.1.1
     */
    public interface Subscription extends AutoCloseable {
        /**
         * 退订。
         */
        @Override
        void close();
    }

    /**
     * 单任务缓冲内部态。
     *
     * @since 0.1.1
     */
    private static final class TaskBuffer {
        private final List<DaEventEnvelope> events = new ArrayList<>();
        private final Set<Subscriber> subscribers = new HashSet<>();
        private long nextSeq = 1L;
        private boolean completed;
        private long completedAt;
        private String ownerKey;
    }
}
