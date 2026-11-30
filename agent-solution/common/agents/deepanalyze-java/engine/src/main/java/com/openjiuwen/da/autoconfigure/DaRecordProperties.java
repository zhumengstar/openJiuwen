/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 数据面写机制配置（deepanalyze.record.*——FEAT-069）：执行记录（workflows/
 * workflow_logs 含 skill_usage 遥测与保留期自洁）、会话记忆写、报告产出写
 * 与技能物化对账的开关与参数。
 *
 * <p>数据源（deepanalyze.data.pg）是写机制一切能力的前提；本配置独立成类，
 * 由 DaDataPlaneAutoConfiguration 启用。</p>
 *
 * @since 0.1.4
 */
@ConfigurationProperties(prefix = "deepanalyze.record")
public class DaRecordProperties {
    /** 执行记录（含 skill_usage 遥测）总开关。 */
    private boolean enabled = true;

    /** 会话记忆写机制独立开关。 */
    private boolean sessionMemoryEnabled = true;

    /** 报告产出写机制独立开关。 */
    private boolean reportsEnabled = true;

    /** 执行记录写入队列容量（满则可丢弃类按偏好淘汰＋按租户×类×workflow
     * 计数＋WARN；免丢弃类永不淘汰——FEAT-069 设计变更 v3）。 */
    private int queueCapacity = 5000;

    /** 免丢弃类内上界（单队列内类内限量——击穿记 ERROR＋放弃该次写入＋
     * 计数，不回压执行线程；L2 §3.2/§6.1）。 */
    private int protectedQueueCapacity = 2000;

    /** 批量 flush 条数阈值。 */
    private int flushBatchSize = 50;

    /** 批量 flush 节拍（毫秒）。 */
    private long flushIntervalMs = 200L;

    /** 数据保留期（天）；小于等于 0 关闭自洁。 */
    private int retentionDays = 30;

    /** 自洁执行节拍（毫秒）。 */
    private long purgeIntervalMs = 3_600_000L;

    /** 技能物化对账节拍（毫秒；启动期另执行一次全量对账）。 */
    private long skillsSyncIntervalMs = 300_000L;

    /**
     * 读取执行记录总开关。
     *
     * @return 开关值
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置执行记录总开关。
     *
     * @param enabled 开关值
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 读取会话记忆写机制开关。
     *
     * @return 开关值
     */
    public boolean isSessionMemoryEnabled() {
        return sessionMemoryEnabled;
    }

    /**
     * 设置会话记忆写机制开关。
     *
     * @param sessionMemoryEnabled 开关值
     */
    public void setSessionMemoryEnabled(boolean sessionMemoryEnabled) {
        this.sessionMemoryEnabled = sessionMemoryEnabled;
    }

    /**
     * 读取报告产出写机制开关。
     *
     * @return 开关值
     */
    public boolean isReportsEnabled() {
        return reportsEnabled;
    }

    /**
     * 设置报告产出写机制开关。
     *
     * @param reportsEnabled 开关值
     */
    public void setReportsEnabled(boolean reportsEnabled) {
        this.reportsEnabled = reportsEnabled;
    }

    /**
     * 读取写入队列容量。
     *
     * @return 容量
     */
    public int getQueueCapacity() {
        return queueCapacity;
    }

    /**
     * 设置写入队列容量。
     *
     * @param queueCapacity 容量
     */
    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    /**
     * 读取免丢弃类内上界。
     *
     * @return 上界
     */
    public int getProtectedQueueCapacity() {
        return protectedQueueCapacity;
    }

    /**
     * 设置免丢弃类内上界。
     *
     * @param protectedQueueCapacity 上界
     */
    public void setProtectedQueueCapacity(int protectedQueueCapacity) {
        this.protectedQueueCapacity = protectedQueueCapacity;
    }

    /**
     * 读取批量 flush 条数阈值。
     *
     * @return 阈值
     */
    public int getFlushBatchSize() {
        return flushBatchSize;
    }

    /**
     * 设置批量 flush 条数阈值。
     *
     * @param flushBatchSize 阈值
     */
    public void setFlushBatchSize(int flushBatchSize) {
        this.flushBatchSize = flushBatchSize;
    }

    /**
     * 读取批量 flush 节拍。
     *
     * @return 节拍（毫秒）
     */
    public long getFlushIntervalMs() {
        return flushIntervalMs;
    }

    /**
     * 设置批量 flush 节拍。
     *
     * @param flushIntervalMs 节拍（毫秒）
     */
    public void setFlushIntervalMs(long flushIntervalMs) {
        this.flushIntervalMs = flushIntervalMs;
    }

    /**
     * 读取数据保留期。
     *
     * @return 天数
     */
    public int getRetentionDays() {
        return retentionDays;
    }

    /**
     * 设置数据保留期。
     *
     * @param retentionDays 天数
     */
    public void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    /**
     * 读取自洁执行节拍。
     *
     * @return 节拍（毫秒）
     */
    public long getPurgeIntervalMs() {
        return purgeIntervalMs;
    }

    /**
     * 设置自洁执行节拍。
     *
     * @param purgeIntervalMs 节拍（毫秒）
     */
    public void setPurgeIntervalMs(long purgeIntervalMs) {
        this.purgeIntervalMs = purgeIntervalMs;
    }

    /**
     * 读取技能物化对账节拍。
     *
     * @return 节拍（毫秒）
     */
    public long getSkillsSyncIntervalMs() {
        return skillsSyncIntervalMs;
    }

    /**
     * 设置技能物化对账节拍。
     *
     * @param skillsSyncIntervalMs 节拍（毫秒）
     */
    public void setSkillsSyncIntervalMs(long skillsSyncIntervalMs) {
        this.skillsSyncIntervalMs = skillsSyncIntervalMs;
    }
}
