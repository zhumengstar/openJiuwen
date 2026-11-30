/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggerContextListener;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;

import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;

import java.util.Iterator;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 日志脱敏初始化器。
 *
 * <p>在 Spring 上下文刷新后，遍历 Logback 所有 appender，
 * 将 PatternLayoutEncoder 替换为包含 DesensitizingLayout 的 LayoutWrappingEncoder。
 *
 * <p>行为约定：
 * <ul>
 *   <li>单个 appender 包装失败（异常）不影响其余 appender，且本次不置完成标志，
 *       下次上下文刷新事件会重试</li>
 *   <li>可重复触发：每次刷新事件都会幂等重扫，覆盖运行期程序化新增的 appender</li>
 *   <li>注册了 logback {@link LoggerContextListener}：热重载（{@code scan="true"}）
 *       触发配置重置后，按递增延迟（1s/3s/6s）做有界多次重扫，覆盖重建的 appender；
 *       若 logback 装配超过最后一次重扫，残留 appender 在下一次 Spring 刷新事件时补齐</li>
 *   <li>替换 encoder 时对 appender 实例加同步，用于串行化并发包装、保证幂等
 *       （两次并发触发不会包出双层 Layout）</li>
 * </ul>
 *
 * <p>已知限制：logback 1.5 的写路径（{@code UnsynchronizedAppenderBase.doAppend}）
 * 不经 appender 监视器锁，上述同步无法为在途日志线程建立 happens-before；
 * 启动窗口期内正在写出的个别事件可能仍走旧 encoder。实践中包装发生在
 * {@code ContextRefreshedEvent}（业务流量到来前），命中概率极低；对此敏感的场景
 * 应直接在 logback 配置中装配脱敏 Layout，而非依赖运行期替换。
 *
 * @since 2026-09-18
 */
public class LogDesensitizeInitializer {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(LogDesensitizeInitializer.class);

    /**
     * 热重载后的重扫延迟序列：logback 重置后再重新装配 appender，耗时不定，
     * 重置事件触发时新 appender 尚未挂载，按递增延迟做有界多次重扫。
     */
    private static final long[] RESCAN_DELAYS_MS = {1000L, 3000L, 6000L};

    private static final ScheduledExecutorService RESCAN_EXECUTOR = createRescanExecutor();

    private final LogDesensitizeStrategy strategy;
    private volatile boolean initialized = false;

    public LogDesensitizeInitializer(LogDesensitizeStrategy strategy) {
        this.strategy = strategy;
    }

    private static ScheduledExecutorService createRescanExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("log-desensitize-rescan");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, e) ->
                    LOG.warn("[LogDesensitize] uncaught exception in rescan thread", e));
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Spring 上下文刷新完成后触发：遍历 logback 所有 appender 并完成脱敏包装。
     * 全部遍历成功后才置完成标志；已完成后的事件触发幂等重扫，覆盖新增 appender。
     */
    @EventListener(ContextRefreshedEvent.class)
    public void initialize() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext loggerContext)) {
            return;
        }

        registerReconfigurationHook(loggerContext);

        WrapResult result = wrapAllAppenders(loggerContext);
        if (result.failures() > 0) {
            // 存在包装失败的 appender：不置完成标志，下次事件重试
            LOG.warn("[LogDesensitize] {} appender(s) failed to wrap, will retry on next refresh event",
                    result.failures());
            return;
        }
        if (!initialized) {
            initialized = true;
            LOG.info("[LogDesensitize] desensitization activated, strategy: {}, "
                            + "wrapped appender count: {}, names: {}",
                    strategy.getClass().getSimpleName(), result.wrapped(), result.names());
            return;
        }
        if (result.wrapped() > 0) {
            LOG.info("[LogDesensitize] rescan wrapped {} new appender(s): {}", result.wrapped(), result.names());
        }
    }

    /**
     * 注册 logback 配置重载钩子（幂等）：热重载重置配置后延迟重扫，
     * 覆盖重建的 appender，避免其明文输出。
     *
     * @param loggerContext logback 日志上下文
     */
    private void registerReconfigurationHook(LoggerContext loggerContext) {
        for (LoggerContextListener listener : loggerContext.getCopyOfListenerList()) {
            if (listener instanceof ReconfigurationHook) {
                return;
            }
        }
        loggerContext.addListener(new ReconfigurationHook(loggerContext));
    }

    /**
     * 遍历所有 logger 的 appender 并逐个包装，单个失败相互隔离。
     *
     * @param loggerContext logback 日志上下文
     * @return 本次新包装的 appender 数量、名称与异常失败数
     */
    private WrapResult wrapAllAppenders(LoggerContext loggerContext) {
        int wrapped = 0;
        int failures = 0;
        java.util.List<String> wrappedNames = new java.util.ArrayList<>();
        for (Logger logger : loggerContext.getLoggerList()) {
            Iterator<Appender<ILoggingEvent>> appenderIterator = logger.iteratorForAppenders();
            while (appenderIterator.hasNext()) {
                Appender<ILoggingEvent> appender = appenderIterator.next();
                try {
                    if (wrapAppenderLayout(appender, loggerContext)) {
                        wrapped++;
                        wrappedNames.add(appender.getName());
                    }
                } catch (NullPointerException | IllegalStateException | ClassCastException e) {
                    // 单个非常规 appender 的包装异常（空内部组件/生命周期状态异常/类型强转失败）不中断其余 appender
                    failures++;
                    LOG.warn("[LogDesensitize] failed to wrap appender: {}", appender.getName(), e);
                }
            }
        }
        return new WrapResult(wrapped, failures, wrappedNames);
    }

    /**
     * 对单个 appender 的 encoder 进行脱敏包装。
     *
     * @param appender 待包装的 logback appender
     * @param context logback 日志上下文，用于设置新组件的归属
     * @return true 如果成功包装
     */
    @SuppressWarnings("unchecked")
    private boolean wrapAppenderLayout(Appender<ILoggingEvent> appender, LoggerContext context) {
        if (!(appender instanceof ch.qos.logback.core.OutputStreamAppender<?> osa)) {
            return false;
        }

        Object encoder = osa.getEncoder();
        if (!(encoder instanceof PatternLayoutEncoder ple)) {
            return false;
        }

        Layout<ILoggingEvent> patternLayout = ple.getLayout();
        if (patternLayout == null || patternLayout instanceof DesensitizingLayout) {
            return false;
        }

        DesensitizingLayout wrapper = new DesensitizingLayout(patternLayout, strategy);
        wrapper.setContext(context);
        wrapper.start();

        // PatternLayoutEncoder.start() 会创建自己的 PatternLayout，直接 setLayout() 行为不可预期，
        // 因此替换整个 encoder 以确保 DesensitizingLayout 生效
        LayoutWrappingEncoder<ILoggingEvent> newEncoder = new LayoutWrappingEncoder<>();
        newEncoder.setContext(context);
        newEncoder.setLayout(wrapper);
        newEncoder.setCharset(ple.getCharset());
        newEncoder.start();

        // 并发包装串行化：两次并发触发不会包出双层 Layout。
        // 注意 logback 写路径不经此监视器，该锁不为在途日志线程提供可见性保证（见类 Javadoc）
        synchronized (osa) {
            ((ch.qos.logback.core.OutputStreamAppender<ILoggingEvent>) osa).setEncoder(newEncoder);
        }
        return true;
    }

    /**
     * 包装结果。
     *
     * @param wrapped 新包装数量
     * @param failures 异常失败数量
     * @param names 新包装 appender 名称
     */
    private record WrapResult(int wrapped, int failures, java.util.List<String> names) {
    }

    /**
     * logback 配置重载钩子：重置事件后延迟重扫（重置后 logback 才重新装配 appender）。
     * 标记为 reset-resistant，保证配置重置时钩子本身不被移除。
     */
    private final class ReconfigurationHook implements LoggerContextListener {
        private final LoggerContext context;

        private ReconfigurationHook(LoggerContext context) {
            this.context = context;
        }

        @Override
        public boolean isResetResistant() {
            return true;
        }

        @Override
        public void onStart(LoggerContext context) {
            // 无需处理
        }

        @Override
        public void onReset(LoggerContext context) {
            // 重置后装配耗时不定：按递增延迟做有界多次重扫，覆盖装配较慢的场景
            for (long delayMs : RESCAN_DELAYS_MS) {
                RESCAN_EXECUTOR.schedule(() -> {
                    try {
                        WrapResult result = wrapAllAppenders(this.context);
                        if (result.wrapped() > 0) {
                            LOG.info("[LogDesensitize] rewrapped {} appender(s) after logback reconfiguration: {}",
                                    result.wrapped(), result.names());
                        }
                    } catch (NullPointerException | IllegalStateException
                            | java.util.ConcurrentModificationException e) {
                        LOG.warn("[LogDesensitize] rescan after logback reconfiguration failed", e);
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
            }
        }

        @Override
        public void onStop(LoggerContext context) {
            // 无需处理
        }

        @Override
        public void onLevelChange(Logger logger, ch.qos.logback.classic.Level level) {
            // 无需处理
        }
    }
}
