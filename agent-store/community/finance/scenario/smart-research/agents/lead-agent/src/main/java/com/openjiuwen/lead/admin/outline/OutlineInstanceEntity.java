/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import java.time.LocalDateTime;

/**
 * 报告大纲实例实体（P-1 结构确认关卡，通用方案 §3 三层结构模型）。
 * 
 * <p>三层结构（设计 §3）：
 * <ul>
 *   <li><b>L1 契约</b>：agent-def 的 skill.schema.yaml（结构契约，运行期只读）——不存本表</li>
 *   <li><b>L2 大纲实例</b>：本表 {@code l2OutlineJson}——P-1 人工编辑的唯一对象
 *       （选哪些 optional 节、动态节取几节、标题定制、每章要点；或客户大纲映射结果）</li>
 *   <li><b>L3 冻结结构</b>：本表 {@code l3FrozenJson}——确认后冻结，下游块划分/样板/
 *       L0 期望节清单/检索词切片的唯一真值源（不读 Skill 原文）</li>
 * </ul>
 * 
 * <p>状态机：draft（L2 草案，可编辑）→ frozen（L3 确认冻结，解锁编排器 P0 调度）。
 * 冻结后改结构 = 结构变更 RewritePlan（成本比闸门前高一个量级——闸门存在理由）。
 * 
 * <p>对应 outline_instance 表，ddl-auto:update 自动建。
 *
 * @since v1.0.0
 */
public class OutlineInstanceEntity {
    private String id;

    /** 报告会话 id（与 conversation.id 一致，start_report 时建，一份报告一行） */
    private String sessionId;

    private String agentId;

    /** L2 大纲实例 JSON（章节树：sectionId/title/selected/required/动态节/要点/排序）——P-1 编辑对象 */
    private String l2OutlineJson;

    /** L3 冻结结构快照 JSON（确认时从 L2 拷贝+校验固化；下游唯一真值源）——frozen 状态非空 */
    private String l3FrozenJson;

    /** draft / frozen / abandoned（24h 过期） */
    private String status = "draft";

    private Integer version = 1;

    private LocalDateTime confirmedAt;

    private String confirmedBy;

    /** 编辑合法性校验遗留冲突 JSON（确认时全量复检；空=无冲突） */
    private String conflictsJson;

    /** 课题理解 JSON（自由写作 L1，v5 §3.2 L1）：{subject, scope, domain, questions}。
     *  自由写作 propose_outline 落库，confirm_outline 取回 report topic（工具无 topic 入参）。
     *  ddl-auto:update 自动 ALTER；存量行该列为 null，读侧 null 守卫，零迁移零风险。 */
    private String researchOverviewJson;

    private LocalDateTime createdAt = LocalDateTime.now();

    private LocalDateTime updatedAt = LocalDateTime.now();

    public OutlineInstanceEntity() {}

    // getters/setters
    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getSessionId() {
        return sessionId;
    }
    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public String getL2OutlineJson() {
        return l2OutlineJson;
    }
    public void setL2OutlineJson(String l2OutlineJson) {
        this.l2OutlineJson = l2OutlineJson;
    }
    public String getL3FrozenJson() {
        return l3FrozenJson;
    }
    public void setL3FrozenJson(String l3FrozenJson) {
        this.l3FrozenJson = l3FrozenJson;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public Integer getVersion() {
        return version;
    }
    public void setVersion(Integer version) {
        this.version = version;
    }
    public LocalDateTime getConfirmedAt() {
        return confirmedAt;
    }
    public void setConfirmedAt(LocalDateTime confirmedAt) {
        this.confirmedAt = confirmedAt;
    }
    public String getConfirmedBy() {
        return confirmedBy;
    }
    public void setConfirmedBy(String confirmedBy) {
        this.confirmedBy = confirmedBy;
    }
    public String getConflictsJson() {
        return conflictsJson;
    }
    public void setConflictsJson(String conflictsJson) {
        this.conflictsJson = conflictsJson;
    }
    public String getResearchOverviewJson() {
        return researchOverviewJson;
    }
    public void setResearchOverviewJson(String researchOverviewJson) {
        this.researchOverviewJson = researchOverviewJson;
    }
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
