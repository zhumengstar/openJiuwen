/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import java.util.concurrent.atomic.AtomicLong;

/**
 * DA 工具层遥测——终态失败三分计数 + 同点留痕（出生法）。
 *
 * <p><b>立法来源</b>（smartresearch-alpha WikipediaSearchTool 实测教训，issue #404
 * 验收细化）：旧实现把「网络异常 / 请求畸形 4xx / 429 耗尽」三类失败合入单一
 * transportErrors 计数器，且异常路径零日志——一次真机 run 的 6 次失败里 4 次
 * 事后不可取证（异常类、message、query 全无记录），只能靠「计数 − 可见日志」
 * 排除法倒推。本类按四条出生法落实：</p>
 * <ol>
 *   <li><b>计数点三分</b>——三类失败各自独立计数，永不合并；</li>
 *   <li><b>计数与留痕同点</b>——每个失败计数增量处必须同点打 WARN 日志
 *       （失败族 + 工具名 + 输入摘要），增量与证据同生同灭；</li>
 *   <li><b>药方分族</b>——对模型可见的处置建议按失败族给出：
 *       4xx→修正/拆短输入（重发同款请求只会再失败）、瞬断→可重试同一请求、
 *       429→先做别的稍后重试；绝不给反向建议；</li>
 *   <li><b>实例级</b>——计数器随工具实例存活，跨 run 不串台；跨角色/跨任务的
 *       汇总由宿主显式聚合（进程级静态计数是 #404 裁定的待收敛反模式）。</li>
 * </ol>
 *
 * <p>成功计数（{@link #recordSuccess}）不强制留痕（避免刷屏）；对账判据为
 * 「成功数 + 三类失败数 == 终态交付数」。</p>
 *
 * @since 0.1.3
 */
public final class ToolTelemetry {
    /** 对模型可见的 4xx 处置建议（修正输入方向）。 */
    public static final String ADVICE_MALFORMED =
            " — request was rejected as malformed (4xx); shorten or split the input and try a different form"
                    + " instead of resending the same one.";

    /** 对模型可见的瞬断处置建议（可重试方向）。 */
    public static final String ADVICE_TRANSPORT =
            " — transient transport failure; retrying the same request is reasonable, or switch source.";

    /** 对模型可见的限流耗尽处置建议（退避换步方向）。 */
    public static final String ADVICE_RATE_LIMIT =
            " — rate limited and retries exhausted; continue with other steps first, retry this once later,"
                    + " then finish with what you have.";

    /** 请求形状被拒（413/414/422 等 4xx 族）——病因在输入，重发同款必再败。 */
    private final AtomicLong malformedRequests = new AtomicLong();

    /** 网络层异常 / 5xx / 超时——瞬态故障，重试同一请求合理。 */
    private final AtomicLong transportFailures = new AtomicLong();

    /** 429 退避重试耗尽——端点限流，应先做其他步骤稍后再试。 */
    private final AtomicLong rateLimitExhaustions = new AtomicLong();

    /** 成功交付次数——与三类失败合计构成终态交付总数。 */
    private final AtomicLong successes = new AtomicLong();

    /** 留痕日志器（测试可注入收集器）。 */
    private final System.Logger log;

    /**
     * 构造（默认日志器）。
     */
    public ToolTelemetry() {
        this(System.getLogger(ToolTelemetry.class.getName()));
    }

    /**
     * 构造（日志器可注入——测试收集留痕用）。
     *
     * @param log 留痕日志器
     */
    public ToolTelemetry(final System.Logger log) {
        this.log = log;
    }

    /**
     * 记一次请求畸形被拒（4xx 族）——同点留痕。
     *
     * @param tool 工具名（留痕定位）
     * @param inputSummary 输入摘要（如 query 前 80 字符；不打全文防巨型串刷屏）
     */
    public void recordMalformed(final String tool, final String inputSummary) {
        malformedRequests.incrementAndGet();
        log.log(System.Logger.Level.WARNING,
                "da-tool failure family=malformed(4xx) tool=%s input=%s".formatted(tool, inputSummary));
    }

    /**
     * 记一次网络层/瞬态失败——同点留痕。
     *
     * @param tool 工具名
     * @param detail 异常类名 + message 摘要
     */
    public void recordTransport(final String tool, final String detail) {
        transportFailures.incrementAndGet();
        log.log(System.Logger.Level.WARNING,
                "da-tool failure family=transport tool=%s detail=%s".formatted(tool, detail));
    }

    /**
     * 记一次限流重试耗尽——同点留痕。
     *
     * @param tool 工具名
     * @param detail 耗尽详情（尝试次数/最后 Retry-After 等）
     */
    public void recordRateLimitExhausted(final String tool, final String detail) {
        rateLimitExhaustions.incrementAndGet();
        log.log(System.Logger.Level.WARNING,
                "da-tool failure family=rate-limit-exhausted tool=%s detail=%s".formatted(tool, detail));
    }

    /**
     * 记一次成功交付（不强制留痕）。
     */
    public void recordSuccess() {
        successes.incrementAndGet();
    }

    /**
     * 获取请求畸形被拒累计计数。
     *
     * @return 请求畸形被拒累计
     */
    public long malformedRequests() {
        return malformedRequests.get();
    }

    /**
     * 获取网络层/瞬态失败累计计数。
     *
     * @return 网络层/瞬态失败累计
     */
    public long transportFailures() {
        return transportFailures.get();
    }

    /**
     * 获取限流重试耗尽累计计数。
     *
     * @return 限流重试耗尽累计
     */
    public long rateLimitExhaustions() {
        return rateLimitExhaustions.get();
    }

    /**
     * 获取成功交付累计计数。
     *
     * @return 成功交付累计
     */
    public long successes() {
        return successes.get();
    }
}
