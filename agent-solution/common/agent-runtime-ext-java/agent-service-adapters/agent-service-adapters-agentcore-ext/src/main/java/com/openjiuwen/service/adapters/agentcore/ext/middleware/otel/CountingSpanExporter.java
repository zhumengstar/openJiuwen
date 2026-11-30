/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 在 Trace 导出管线的最末端统计 batch 终态的 {@link SpanExporter} 包装器。
 *
 * <p>只统计 batch 的最终结果：OTLP exporter 内部的重试不逐次计数。与 {@code BatchSpanProcessor}
 * 相同的超时边界保证每个 batch 只有一个终态——超时按失败计一次，迟到的异步成功回调不得把已终结为
 * 失败的 batch 改记成功，也不得更新最近成功时刻。</p>
 *
 * <p>span 数量（成功/导出失败/queue_full 丢弃）不在此维护：由 {@code BatchSpanProcessor} 的
 * SDK 自观测指标 {@code otel.sdk.processor.span.processed} 按 span 单位统计。</p>
 *
 * @since 2026-10-21
 */
public final class CountingSpanExporter implements SpanExporter {
    private static final Logger LOGGER = LoggerFactory.getLogger(CountingSpanExporter.class);
    private static final String WATCHDOG_THREAD_NAME = "oj-otel-export-watchdog";

    private final SpanExporter delegate;
    private final ExporterTelemetry telemetry;
    private final long exportTimeoutNanos;
    private final ScheduledExecutorService watchdog;

    /**
     * 包装下游 exporter，使其每个 batch 的终态恰好被计量一次。
     *
     * @param delegate          下游 Trace exporter（生产为 {@link OtelCompatSpanExporter}）
     * @param telemetry         导出可靠性遥测
     * @param exportTimeout     与 {@code BatchSpanProcessor} 一致的导出超时；为 null 表示不限时
     */
    public CountingSpanExporter(SpanExporter delegate, ExporterTelemetry telemetry, Duration exportTimeout) {
        this.delegate = delegate;
        this.telemetry = telemetry;
        this.exportTimeoutNanos = exportTimeout == null ? Long.MAX_VALUE : exportTimeout.toNanos();
        this.watchdog = newWatchdog();
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        CompletableResultCode terminal = new CompletableResultCode();
        AtomicBoolean recorded = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> pendingTimeout = new AtomicReference<>();

        // 终态回调只跑一次（CompletableResultCode 在同一把锁内完成「置态 + 回调」），
        // 因此无论终态来自 delegate 还是本包装器的超时，Counter 都恰好累加一次。
        terminal.whenComplete(() -> {
            ScheduledFuture<?> timeout = pendingTimeout.get();
            if (timeout != null) {
                timeout.cancel(false);
            }
            if (recorded.compareAndSet(false, true)) {
                if (terminal.isSuccess()) {
                    telemetry.recordBatchSuccess(Instant.now());
                } else {
                    telemetry.recordBatchFailure();
                }
            }
        });

        // 超时先于 BatchSpanProcessor 自身的 join 边界终结本 batch，
        // 避免 SDK 已按失败 span 计数、而 batch Counter 被迟到回调改记成功。
        pendingTimeout.set(watchdog.schedule(terminal::fail, exportTimeoutNanos, TimeUnit.NANOSECONDS));

        CompletableResultCode delegated;
        try {
            delegated = delegate.export(spans);
        } catch (RuntimeException | Error error) {
            // SpanExporter.export 不声明受检异常；同步抛错按 batch 失败计一次后原样抛出
            terminal.fail();
            throw error;
        }
        if (delegated != null) {
            delegated.whenComplete(() -> {
                if (delegated.isSuccess()) {
                    terminal.succeed();
                } else {
                    terminal.fail();
                }
            });
        }
        return terminal;
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        CompletableResultCode result = delegate.shutdown();
        // delegate 关闭完成后在途 batch 均已终结，此时再停看门狗不会留下悬空的未决 batch
        result.whenComplete(watchdog::shutdown);
        return result;
    }

    private static ScheduledExecutorService newWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, newWatchdogThreadFactory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * 构造看门狗线程工厂：线程由线程池管控，此处只补线程名、守护属性与未捕获异常兜底。
     *
     * @return 仅用于看门狗线程池的线程工厂
     */
    private static ThreadFactory newWatchdogThreadFactory() {
        ThreadFactory managedFactory = Executors.defaultThreadFactory();
        return runnable -> {
            Thread thread = managedFactory.newThread(runnable);
            thread.setName(WATCHDOG_THREAD_NAME);
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failed, error) ->
                    LOGGER.warn("otel export watchdog thread failed unexpectedly", error));
            return thread;
        };
    }
}
