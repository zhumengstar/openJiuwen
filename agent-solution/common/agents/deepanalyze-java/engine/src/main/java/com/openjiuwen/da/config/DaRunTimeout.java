/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.core.common.constants.TimeoutConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;

import java.time.Duration;
import java.util.Locale;

/**
 * 单轮运行时长上限（deepanalyze.task-loop.run-timeout-seconds）。
 *
 * <p>core 0.1.17 有两道与单轮时长相关、缺省 600 秒的超时，到点截断后引擎却报 completed、回答为空：</p>
 * <ul>
 *     <li>任务循环等一轮完成的总时长（DeepAgentConfig.completionTimeout）：到点这一轮的结果变成
 *     {error: completion_timeout} 并被取消，中间有输出也照样截断。构建 DeepAgentConfig 时设成本上限。</li>
 *     <li>流式输出两帧之间的最长等待（TimeoutConstants.BLOCKING_QUEUE_MS，类初始化时只读一次系统属性
 *     openjiuwen.timeout.blocking-queue-ms）：单个工具超过它没有输出时流以超时错误结束。本类作为 Spring 启动早期的
 *     监听器（环境就绪之后、日志初始化之前，core 类还没加载）把它设成本上限加 60 秒，让单轮上限先到点、报可读原因；
 *     部署已用 -D 显式给了时尊重部署值。</li>
 * </ul>
 *
 * <p>几个上限的关系（相等时一次最长的等待永远做不完）：sleep 单次上限 1800 秒 &lt; 单轮上限（缺省 sleep 上限 + 120 秒
 * 模型收尾 = 1920 秒）&lt; 帧间隔上限（单轮 + 60 秒）≤ SSE 上限（spring.mvc.async.request-timeout，缺省 33 分钟，让到点
 * 的失败结果推得出去）。SSE 上限短于单轮上限加 60 秒时启动告警。</p>
 *
 * @since 0.1.3
 */
public final class DaRunTimeout implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {
    /** 配置键（application.yml 取环境变量 DA_RUN_TIMEOUT_SECONDS，缺省 1920）。 */
    public static final String PROPERTY = "deepanalyze.task-loop.run-timeout-seconds";

    /** 缺省上限：sleep 单次上限 1800 秒 + 收尾 120 秒 = 1920 秒（32 分钟）。 */
    public static final long DEFAULT_SECONDS =
            com.openjiuwen.da.tools.DaBuiltinTools.SleepTool.MAX_SECONDS + DaRunTimeout.WRAP_UP_SECONDS;

    /** SSE 上限的配置键（Spring MVC 异步请求超时）。 */
    static final String SSE_PROPERTY = "spring.mvc.async.request-timeout";

    /** 单轮上限缺省比 sleep 单次上限多留的秒数：一次最长的等待做完后，模型还要再调用一两次收尾。 */
    static final long WRAP_UP_SECONDS = 120L;

    /** 帧间隔上限比单轮上限多留的秒数；SSE 上限至少也要多这么多。 */
    static final long FRAME_MARGIN_SECONDS = 60L;

    /** core 任务循环一轮没等到结果时的错误值（TaskLoopEventHandler / DeepAgent.awaitRoundCompletion）。 */
    static final String CORE_COMPLETION_TIMEOUT = "completion_timeout";

    /** 生效的单轮上限（秒）。 */
    static volatile long effectiveSeconds = DEFAULT_SECONDS;

    /** 启动时读到的 SSE 上限（毫秒；不大于 0 表示没读到或不限）。 */
    static volatile long sseTimeoutMillis = -1L;

    private static final Logger LOGGER = LoggerFactory.getLogger(DaRunTimeout.class);

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        Long configured = event.getEnvironment().getProperty(PROPERTY, Long.class);
        applyCoreFrameTimeout(configured == null || configured <= 0 ? DEFAULT_SECONDS : configured.longValue());
        rememberSseTimeout(event.getEnvironment().getProperty(SSE_PROPERTY));
    }

    /**
     * 记下 SSE 上限（"33m"、"1980s"、毫秒数都认；读不懂按没读到）。
     *
     * @param raw 配置原文
     */
    static void rememberSseTimeout(String raw) {
        long millis = -1L;
        if (raw != null && !raw.isBlank()) {
            try {
                Duration parsed = DurationStyle.detectAndParse(raw.trim());
                millis = parsed.toMillis();
            } catch (IllegalArgumentException ignored) {
                millis = -1L;
            }
        }
        sseTimeoutMillis = millis;
    }

    @Override
    public int getOrder() {
        // 在读入 application.yml 的环境后处理监听器（HIGHEST_PRECEDENCE + 10）之后、日志初始化（+ 20）之前
        return Ordered.HIGHEST_PRECEDENCE + 15;
    }

    /**
     * 把 core 流式帧间隔上限写进系统属性（必须在 core TimeoutConstants 类加载前）。
     *
     * <p>这里不打日志：Spring 在日志系统初始化完成前会屏蔽输出，结果在 {@link #useSeconds} 里再报。</p>
     *
     * @param runSeconds 单轮上限秒数
     * @return 实际生效的帧间隔上限（毫秒）
     */
    static long applyCoreFrameTimeout(long runSeconds) {
        String explicit = System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);
        if (explicit == null || explicit.isBlank()) {
            System.setProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS,
                    String.valueOf((runSeconds + FRAME_MARGIN_SECONDS) * 1000L));
        }
        return TimeoutConstants.BLOCKING_QUEUE_MS;
    }

    /**
     * 记下生效的单轮上限（构建 DeepAgentConfig 时调用，供失败说明引用），并报告 core 帧间隔上限是否跟上。
     *
     * @param seconds 秒数（不大于 0 取缺省）
     */
    public static void useSeconds(long seconds) {
        effectiveSeconds = seconds > 0 ? seconds : DEFAULT_SECONDS;
        long frameMs = TimeoutConstants.BLOCKING_QUEUE_MS;
        long sseMs = sseTimeoutMillis;
        if (sseMs > 0 && sseMs < (effectiveSeconds + FRAME_MARGIN_SECONDS) * 1000L) {
            LOGGER.warn("SSE timeout {}ms ({}) is not at least 60s longer than run timeout {}s: a run cut at the limit "
                    + "may lose its failure event; raise DA_SSE_REQUEST_TIMEOUT",
                    sseMs, SSE_PROPERTY, effectiveSeconds);
        }
        if (frameMs < effectiveSeconds * 1000L) {
            LOGGER.warn("core stream frame timeout {}ms is shorter than run timeout {}s (core loaded before the "
                    + "engine listener, or -D{} set too small): a tool call silent for longer is cut first",
                    frameMs, effectiveSeconds, TimeoutConstants.PROP_BLOCKING_QUEUE_MS);
        } else {
            LOGGER.info("run timeout {}s, core stream frame timeout {}ms", effectiveSeconds, frameMs);
        }
    }

    /**
     * core 任务循环没拿到本轮结果时的可读说明。
     *
     * @param coreError core 报的错误值（completion_timeout、cancelled、interrupted 或异常文本）
     * @return 可读说明（超时类保留 timeout 字样，错误码归 ENGINE_TIMEOUT）
     */
    public static String describeAbort(String coreError) {
        if (CORE_COMPLETION_TIMEOUT.equals(coreError)) {
            return "单轮运行超过" + spanText(effectiveSeconds) + "被中止（" + CORE_COMPLETION_TIMEOUT
                    + "；上限见 " + PROPERTY + " / 环境变量 DA_RUN_TIMEOUT_SECONDS）";
        }
        return "本轮运行没有完成就结束了：" + coreError;
    }

    /**
     * 流式帧间隔超时（core STREAM_OUTPUT_*_CHUNK_INTERVAL_TIMEOUT）的可读说明；其他错误原样返回。
     *
     * @param message 错误文本
     * @return 可读说明
     */
    public static String describeStreamError(String message) {
        if (message == null || !message.toLowerCase(Locale.ROOT).contains("stream chunk timeout")) {
            return message;
        }
        return "运行中长时间没有新的输出，已中止（" + message + "）";
    }

    private static String spanText(long seconds) {
        return seconds % 60L == 0L ? " " + seconds / 60L + " 分钟" : " " + seconds + " 秒";
    }
}
