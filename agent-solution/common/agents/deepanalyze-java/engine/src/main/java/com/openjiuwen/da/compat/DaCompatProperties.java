/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * DA 兼容适配层配置（deepanalyze.compat.*）。
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "deepanalyze.compat")
public class DaCompatProperties {
    /** 兼容端点总开关；false 时不暴露 DA 形态端点、不挂 ToolTrackingRail。 */
    private boolean enabled = true;

    /** SSE 心跳间隔（毫秒，: keepalive 注释行，DA 同源 15 秒）。 */
    private long heartbeatMs = 15_000L;

    /** 单任务事件缓冲容量上限（超限逐出策略见 L2 §2.11）。 */
    private int maxEventsPerTask = 5_000;

    /** 已完成任务缓冲保留时长（毫秒，DA 同源 30 分钟）。 */
    private long completedTtlMs = 1_800_000L;

    /** 重放请求必须携带属主 sessionId（true=未携带即拒绝，安全默认；false=携带才校验、
     *  缺失放行，宽松模式仅供 DA 转发链未就位的过渡期，启动期输出告警日志）。 */
    private boolean isRequireSessionBinding = true;

    /** 任务执行池在途任务上限（评审整改：有界池，饱和即拒绝受理返回 503；
     *  防止 DA 后端风暴放大为线程与 per-Task Agent 资源耗尽）。 */
    private int maxConcurrentTasks = 64;

    /** wait-user-answer 长轮询超时（毫秒，默认 120 秒——小于 TS client 默认 300 秒
     * 中止窗，超时由服务端先释放并带 timeout 标记）。 */
    private long waitAnswerTimeoutMs = 120_000L;

    /**
     * 读取开关。
     *
     * @return 开关值
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置开关。
     *
     * @param enabled 开关值
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 读取心跳间隔。
     *
     * @return 毫秒
     */
    public long getHeartbeatMs() {
        return heartbeatMs;
    }

    /**
     * 设置心跳间隔。
     *
     * @param heartbeatMs 毫秒
     */
    public void setHeartbeatMs(long heartbeatMs) {
        this.heartbeatMs = heartbeatMs;
    }

    /**
     * 读取缓冲容量。
     *
     * @return 容量
     */
    public int getMaxEventsPerTask() {
        return maxEventsPerTask;
    }

    /**
     * 设置缓冲容量。
     *
     * @param maxEventsPerTask 容量
     */
    public void setMaxEventsPerTask(int maxEventsPerTask) {
        this.maxEventsPerTask = maxEventsPerTask;
    }

    /**
     * 读取完成保留时长。
     *
     * @return 毫秒
     */
    public long getCompletedTtlMs() {
        return completedTtlMs;
    }

    /**
     * 设置完成保留时长。
     *
     * @param completedTtlMs 毫秒
     */
    public void setCompletedTtlMs(long completedTtlMs) {
        this.completedTtlMs = completedTtlMs;
    }

    /**
     * 读取重放属主绑定强制开关。
     *
     * @return true 表示重放必须携带匹配 sessionId
     */
    public boolean isRequireSessionBinding() {
        return isRequireSessionBinding;
    }

    /**
     * 设置重放属主绑定强制开关。
     *
     * @param isRequireSessionBinding 开关值
     */
    public void setRequireSessionBinding(boolean isRequireSessionBinding) {
        this.isRequireSessionBinding = isRequireSessionBinding;
    }

    /**
     * 读取在途任务上限。
     *
     * @return 上限
     */
    public int getMaxConcurrentTasks() {
        return maxConcurrentTasks;
    }

    /**
     * 设置在途任务上限。
     *
     * @param maxConcurrentTasks 上限
     */
    public void setMaxConcurrentTasks(int maxConcurrentTasks) {
        this.maxConcurrentTasks = maxConcurrentTasks;
    }

    /**
     * 读取回答等待超时。
     *
     * @return 毫秒
     */
    public long getWaitAnswerTimeoutMs() {
        return waitAnswerTimeoutMs;
    }

    /**
     * 设置回答等待超时。
     *
     * @param waitAnswerTimeoutMs 毫秒
     */
    public void setWaitAnswerTimeoutMs(long waitAnswerTimeoutMs) {
        this.waitAnswerTimeoutMs = waitAnswerTimeoutMs;
    }
}
