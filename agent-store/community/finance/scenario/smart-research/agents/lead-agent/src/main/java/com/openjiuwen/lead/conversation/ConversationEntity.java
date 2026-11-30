/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import java.time.LocalDateTime;

/**
 * 对话会话 Entity（用户侧前端持久化，对应原型 shared.js 的 thread）。
 * 
 * <p>一个 conversation = 一个聊天会话线程，含消息历史。messages 用 TEXT 存 JSON 数组
 * （与原型 localStorage thread.messages 同构），简化方案不建消息子表——原型即如此
 * （每次 appendMessage 重写整个 thread 对象），MVP 阶段一致。
 * 
 * <p>字段对齐原型 thread：id / agent_type / agent_name / created_at / title / pinned / messages。
 * deleted 软删除（5s 撤销窗口是前端 UX；后端仅置 deleted=true，PUT {deleted:false} 可恢复）。
 * 
 * <p>getter 用 getPinned/getDeleted（非 isPinned/isDeleted），避免 Jackson 把 isXxx() 拆出
 * 重复键（参见 RoleEntity.getIsSystem 的同类规避说明）。
 *
 * @since v1.0.0
 */
public class ConversationEntity {
    private String id;

    private String userId;

    private String role;

    /** 业务智能体类型（前端 agent_type：ivr/credit/allocation），用于侧栏过滤与工作台路由。 */
    private String agentType;

    /** lead_agent_name（展示用，原型 thread.agent_name）。 */
    private String agentName;

    /** 会话覆盖模型（M3 写作模型卡：写作链下一章生效，对话轮不吃）。null=跟随平台路由/默认。 */
    private String modelConfigId;

    /** 会话级采样/思考参数（批2：写作模型卡高级参数折叠区 → conversation.params，
     *  JSON 结构与 model_config.params 同构——写作链解析时 merge 于覆盖模型之上）。
     *  null=未配置（跟随模型/agent/平台默认链）。 */
    private String params;

    /** 会话绑定的知识库（统一知识库多选 2026-10-09）：KB 路由名 JSON 数组串——
     *  `["user:示例资料库","示例知识库B"]`（私有库 "user:库名"、平台库 "库名"，
     *  与 InternalKbClient.Factory.create 的命名一致，零翻译；legacy 单值兼容见
     *  ConversationService.parseBoundKbNames）。
     *  首条携带选库的消息落库（校验在 OrchestratorController：私有库归属/平台库 active+挂连接）；
     *  绑定后禁换（D2：换库组合=新开对话，防同篇报告前后章检索不同库集）。
     *  null=未绑定（仅智能体自带 def 库）。列宽 1024（migrator 对存量 256 自动加宽）。 */
    private String selectedKb;

    /** 业务场景键（EDD 工单号等）。首条用户消息识别后落库，供溯源/质检按场景键反查，避免前端正则猜。
     *  ddl-auto:update 自动加列，老数据 NULL。非所有场景都有（闲聊/IVR 等可空）。 */
    private String ticketNo;

    private String title;

    /** 报告主题（2026-10-10）：start_report 受理时由模型自拟的 topic（如「示例科技公司尽职调查报告」）落库，
     *  供中栏报告名（report-outline 的 subject）——会话标题 title 落的是**用户原话**（截 40 字），
     *  如「写下示例科技公司的尽调报告」，当报告名既长又不像标题。
     *  仅编排器链路的报告型智能体有值（自由写作走 researchOverview.subject；闲聊/未启动报告 NULL）。
     *  ddl-auto:update 自动加列，老数据 NULL（前端回落会话标题，逐字不变）。 */
    private String reportSubject;

    private boolean isPinned;

    private boolean isDeleted;

    /** JSON 数组 [{role,content,agent,ts}]，对齐原型 thread.messages。
     *  用 LONGTEXT（4GB）而非 TEXT（64KB），完整信贷报告可达数万字，多轮对话累积不超限。 */
    private String messages;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getUserId() {
        return userId;
    }
    public void setUserId(String userId) {
        this.userId = userId;
    }
    public String getRole() {
        return role;
    }
    public void setRole(String role) {
        this.role = role;
    }
    public String getAgentType() {
        return agentType;
    }
    public void setAgentType(String agentType) {
        this.agentType = agentType;
    }
    public String getAgentName() {
        return agentName;
    }
    public void setAgentName(String agentName) {
        this.agentName = agentName;
    }
    public String getModelConfigId() {
        return modelConfigId;
    }
    public void setModelConfigId(String modelConfigId) {
        this.modelConfigId = modelConfigId;
    }
    public String getParams() {
        return params;
    }
    public void setParams(String params) {
        this.params = params;
    }
    public String getSelectedKb() {
        return selectedKb;
    }
    public void setSelectedKb(String selectedKb) {
        this.selectedKb = selectedKb;
    }
    public String getTicketNo() {
        return ticketNo;
    }
    public void setTicketNo(String ticketNo) {
        this.ticketNo = ticketNo;
    }
    public String getTitle() {
        return title;
    }
    public void setTitle(String title) {
        this.title = title;
    }
    public String getReportSubject() {
        return reportSubject;
    }
    public void setReportSubject(String reportSubject) {
        this.reportSubject = reportSubject;
    }
    public boolean getPinned() {
        return isPinned;
    }
    public void setPinned(boolean isPinned) {
        this.isPinned = isPinned;
    }
    public boolean getDeleted() {
        return isDeleted;
    }
    public void setDeleted(boolean isDeleted) {
        this.isDeleted = isDeleted;
    }
    public String getMessages() {
        return messages;
    }
    public void setMessages(String messages) {
        this.messages = messages;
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
