/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 护栏确认超时计时器（L2 Feat-Func-041 §3.3、§4.4）。
 *
 * <p>只在配置了超时阈值时创建一个守护线程；回调只做"抢门 + 提交"，不阻塞计时线程。
 * 计时数不设上限：它天然受同时等待的确认数约束，且每条计时在回答、调用关闭或客户端关闭时都会取消。
 * 启用超时后每条确认都会计时，{@code ToolConfirmation#deadline()} 始终与实际到时一致。
 *
 * @since 2026-09-17
 */
final class ConfirmationTimer implements AutoCloseable {
    private final Duration timeout;
    private final ScheduledExecutorService executor;
    private final ConcurrentMap<Key, Future<?>> scheduled = new ConcurrentHashMap<>();

    /**
     * 构造计时器。
     *
     * @param timeout 超时阈值；为 null 时不启用，也不创建线程
     */
    ConfirmationTimer(Duration timeout) {
        this.timeout = timeout;
        if (timeout == null) {
            this.executor = null;
            return;
        }
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = Executors.defaultThreadFactory().newThread(r);
            t.setName("agent-client-confirmation-timer");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, ex) -> Logger.getLogger(ConfirmationTimer.class.getName())
                    .log(Level.WARNING, "uncaught exception in confirmation timer thread " + thread.getName(), ex));
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        this.executor = exec;
    }

    /**
     * 是否启用超时。
     *
     * @return 启用返回 true
     */
    boolean enabled() {
        return executor != null;
    }

    /**
     * 超时阈值。
     *
     * @return 阈值；未启用时为 null
     */
    Duration timeout() {
        return timeout;
    }

    /**
     * 开始计时。未启用或已关闭时不做任何事。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     * @param onTimeout 到时回调
     * @return 已开始计时返回 true
     */
    boolean schedule(String invocationRef, String toolCallId, Runnable onTimeout) {
        if (executor == null || executor.isShutdown()) {
            return false;
        }
        Key key = new Key(invocationRef, toolCallId);
        try {
            Future<?> future = executor.schedule(() -> {
                scheduled.remove(key);
                onTimeout.run();
            }, timeout.toNanos(), TimeUnit.NANOSECONDS);
            Future<?> previous = scheduled.put(key, future);
            if (previous != null) {
                previous.cancel(false);
            }
            if (future.isDone()) {
                // 阈值极短时回调可能先于登记执行完，这里补清理。
                scheduled.remove(key, future);
            }
            return true;
        } catch (RejectedExecutionException closedMeanwhile) {
            return false;
        }
    }

    /**
     * 取消一条计时。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     */
    void cancel(String invocationRef, String toolCallId) {
        Future<?> future = scheduled.remove(new Key(invocationRef, toolCallId));
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * 取消某个调用的全部计时。
     *
     * @param invocationRef 调用句柄
     */
    void cancelInvocation(String invocationRef) {
        scheduled.entrySet().removeIf(entry -> {
            if (!entry.getKey().invocationRef().equals(invocationRef)) {
                return false;
            }
            entry.getValue().cancel(false);
            return true;
        });
    }

    /**
     * 挂起的计时数。
     *
     * @return 计时数
     */
    int pendingCount() {
        return scheduled.size();
    }

    @Override
    public void close() {
        scheduled.values().forEach(future -> future.cancel(false));
        scheduled.clear();
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private record Key(String invocationRef, String toolCallId) {
        // 仅规范构造器，无额外成员。
    }
}
