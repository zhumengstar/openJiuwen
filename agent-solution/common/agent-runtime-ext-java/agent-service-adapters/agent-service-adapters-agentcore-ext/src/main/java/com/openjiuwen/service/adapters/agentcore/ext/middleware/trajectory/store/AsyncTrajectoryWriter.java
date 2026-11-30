/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步批量刷写器：Redis 写经内存队列 + 单后台守护线程按间隔批量刷写。背压语义：
 * 队列满则丢弃并 WARN（限速计数），绝不阻塞执行线程；关闭状态下无队列、无线程。
 *
 * <p>单个写任务失败不拖垮刷写线程——按任务隔离（jedis 数据访问异常与状态异常记录后
 * 继续），与"任何环节失败只 WARN 不影响 Agent 执行"的故障隔离纪律一致。线程级兜底：
 * 未捕获异常致刷写线程死亡时立即重启，退避经重启循环的前置 sleep 体现（不退化为永久
 * 停写）；close 经 closed 标志防复活。
 *
 * @since 2026-08-26
 */
public class AsyncTrajectoryWriter implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncTrajectoryWriter.class);

    private static final long DROP_LOG_EVERY = 1000L;
    private static final long RESTART_BACKOFF_MS = 10_000L;

    private final LinkedBlockingQueue<Runnable> queue;
    private final int flushIntervalMs;
    private final long restartBackoffMs;
    private final AtomicLong restartWaitMs = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicLong failedCount = new AtomicLong();
    private final AtomicLong lastRestartMs = new AtomicLong();
    private volatile ThreadPoolExecutor executor;
    private volatile boolean running;
    private volatile boolean closed;

    /**
     * Creates the writer (not started until {@link #start()}).
     *
     * @param queueCapacity   backpressure queue capacity
     * @param flushIntervalMs batch flush interval in milliseconds
     */
    public AsyncTrajectoryWriter(int queueCapacity, int flushIntervalMs) {
        this(queueCapacity, flushIntervalMs, RESTART_BACKOFF_MS);
    }

    /**
     * Creates the writer with an explicit restart backoff (tests).
     *
     * @param queueCapacity    backpressure queue capacity
     * @param flushIntervalMs  batch flush interval in milliseconds
     * @param restartBackoffMs restart backoff after an uncaught thread death
     */
    AsyncTrajectoryWriter(int queueCapacity, int flushIntervalMs, long restartBackoffMs) {
        this.queue = new LinkedBlockingQueue<>(queueCapacity);
        this.flushIntervalMs = flushIntervalMs;
        this.restartBackoffMs = restartBackoffMs;
    }

    /**
     * Starts the single background flush thread (idempotent).
     */
    public synchronized void start() {
        if (running || closed) {
            return;
        }
        running = true;
        // 线程经池化管控（G.CON.12）：单线程池承载刷写循环；守护线程工厂
        executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "trajectory-link-writer");
            thread.setDaemon(true);
            // 线程级兜底：未捕获运行时异常致刷写线程死亡时立即重启，退避经重启循环的
            // 前置 sleep 体现（不再存在"stays dead"永久停写分支；close 经 closed 防复活）
            thread.setUncaughtExceptionHandler((dead, error) -> {
                long now = System.currentTimeMillis();
                long waitMs = Math.max(0L, restartBackoffMs - (now - lastRestartMs.get()));
                lastRestartMs.set(now);
                restartWaitMs.set(waitMs);
                running = false;
                LOGGER.error("trajectory writer thread died, restart with {} ms backoff: {}",
                        waitMs, error.getMessage());
                start();
            });
            return thread;
        });
        executor.execute(() -> flushLoop(restartWaitMs.getAndSet(0L)));
    }

    /**
     * Enqueues a write task. When the queue is full the task is dropped and a
     * rate-limited WARN is emitted; the calling (execution) thread never blocks.
     *
     * @param task write task
     */
    public void submit(Runnable task) {
        if (closed || !queue.offer(task)) {
            long dropped = droppedCount.incrementAndGet();
            if (dropped % DROP_LOG_EVERY == 1L) {
                LOGGER.warn("trajectory write task dropped ({}; total dropped={})",
                        closed ? "writer closed" : "queue full", dropped);
            }
        }
    }

    /**
     * Returns the number of dropped tasks (backpressure).
     *
     * @return dropped task count
     */
    public long getDroppedCount() {
        return droppedCount.get();
    }

    /**
     * Returns the number of failed tasks (flushed but errored).
     *
     * @return failed task count
     */
    public long getFailedCount() {
        return failedCount.get();
    }

    /**
     * Stops the thread and drains the remaining queue best-effort.
     */
    @Override
    public synchronized void close() {
        close(5000L);
    }

    /**
     * Closes using at most the remaining hosted wait budget, capped by the
     * original five-second wait. Best-effort queue draining retains its existing
     * behavior; this is not a hard execution deadline for Redis writes.
     *
     * @param remainingWaitMs remaining process shutdown wait budget
     */
    public synchronized void close(long remainingWaitMs) {
        if (closed) {
            return;
        }
        closed = true;
        running = false;
        if (executor != null) {
            // 协作式停止：不中断线程，刷写循环经 running=false 与 poll 超时自然退出
            executor.shutdown();
            boolean ignored = awaitTerminationQuietly(Math.min(5000L, Math.max(0L, remainingWaitMs)));
            executor = null;
        }
        drainOnce();
    }

    private void flushLoop(long backoffMs) {
        if (backoffMs > 0L) {
            // 退避前置 sleep：协作式（close 不中断，睡满后经 running=false 自然退出）
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                return;
            }
        }
        while (running || !queue.isEmpty()) {
            try {
                Runnable first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                List<Runnable> batch = new ArrayList<>();
                batch.add(first);
                queue.drainTo(batch);
                runBatch(batch);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private boolean awaitTerminationQuietly(long waitMs) {
        try {
            return executor.awaitTermination(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return false;
        }
    }

    private void runBatch(List<Runnable> batch) {
        for (Runnable task : batch) {
            // 按任务隔离：状态/参数/类型异常 + jedis 基类（覆盖其全部运行时子类，含连接
            // 与数据错误）吞掉并继续；其余未预见的运行时异常上抛，由线程级退避恢复兜底
            try {
                task.run();
            } catch (IllegalStateException | IllegalArgumentException | ClassCastException
                    | redis.clients.jedis.exceptions.JedisException e) {
                long failed = failedCount.incrementAndGet();
                if (failed % DROP_LOG_EVERY == 1L) {
                    LOGGER.warn("trajectory write task failed (total failed={}): {}", failed, e.getMessage());
                }
            }
        }
    }

    private void drainOnce() {
        List<Runnable> rest = new ArrayList<>();
        queue.drainTo(rest);
        runBatch(rest);
    }
}
