/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import java.time.LocalDateTime;

/**
 * 章写作耗时记录（§10.5 ETA / O4 遥测数据源）——每章完成一条，按 skill 分桶取历史中位数估 ETA。
 * 
 * <p>对应表 chapter_duration。由编排器 ChapterNode 完成时经
 * {@link com.openjiuwen.mvp.runtime.orchestration.ChapterDurationRecorder}
 * 回调注入（lead 侧实现落库），standalone-mvp 不直接依赖 lead DB。
 * 
 * <p>ddl-auto 自动建表。聚合查询取近 N 条按 skill 分组的中位数。
 *
 * @since v1.0.0
 */
public class ChapterDurationEntity {
    private Long id;

    /** 智能体 id（分桶维度之一；跨报告汇总时用）。 */
    private String agentId;

    /** 章 skill 名（分桶主维度：同 skill 的章耗时相近，ETA 按此取中位数）。 */
    private String skill;

    /** 章号（如 4；记录用，ETA 不按此分桶）。 */
    private int chapterNum;

    /** 耗时毫秒（章开始→完成）。 */
    private long durationMs;

    private LocalDateTime createdAt;

    // --- getter/setter ---
    public Long getId() {
        return id;
    }
    public void setId(Long id) {
        this.id = id;
    }
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public String getSkill() {
        return skill;
    }
    public void setSkill(String skill) {
        this.skill = skill;
    }
    public int getChapterNum() {
        return chapterNum;
    }
    public void setChapterNum(int chapterNum) {
        this.chapterNum = chapterNum;
    }
    public long getDurationMs() {
        return durationMs;
    }
    public void setDurationMs(long durationMs) {
        this.durationMs = durationMs;
    }
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
