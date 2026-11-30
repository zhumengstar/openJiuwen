/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import java.time.LocalDateTime;

/**
 * Token 用量记录 Entity — 每次 LLM 调用一条(经 /api/llm/chat 代理 或 LlmClient 意图识别)。
 * <p>对应表 token_usage。按 agentId/role/model/created_at 多维聚合统计(概览页 token 看板)。
 * M1 自 lead admin/tokenusage 迁入 gateway config 域（记账内聚），并加 route_key/provider
 * 两列（解析维度落库：来自路由表哪一行/哪家供应商；直连通道经 TokenRecordingModelClient
 * 暂只填 provider，routeKey 由代理通道 M2 收编后补齐）。
 * 
 * <p><b>成功/失败都记</b>：status 区分 success/failed。失败时 tokens 填 0、errorType/errorMessage 记原因，
 * 便于管理后台看模型成功率/失败率（上游 429/故障感知）。旧数据无 status 列时 ddl-auto ALTER
 * 默认 'success' 兼容。
 *
 * @since v1.0.0
 */
public class TokenUsageEntity {
    private Long id;

    /** 调用方智能体(demo_credit_agent/demo_rating_agent/demo_lead_agent 等)。 */
    private String agentId;

    /**
     * 会话 id（MR-2 加列，2026-09-11）：报告/对话按会话聚合 token（sessionId=lead conversationId）。
     * 代理通道（LlmProxyController 请求 body sessionId → CallContext）落；直连通道
     * （TokenRecordingModelClient，agent-core model 层无会话上下文）暂 null——
     * 直连写手/取材的 token 已由 report_writing_stats（WritingStatsRail 按 session）覆盖。
     */
    private String sessionId;

    private String role;

    private String model;

    /** 解析路由键（M1 加列，可空：直连通道暂 null，代理通道 M2 填）。 */
    private String routeKey;

    /** 供应商（M1 加列，可空：ModelClientConfig.clientProvider）。 */
    private String provider;

    private int promptTokens;

    private int completionTokens;

    /**
     * 思考过程 token 明细（doubao 格式 completion_tokens_details.reasoning_tokens，方案 2026-09-11）。
     * 预留列：直连通道（agent-core 0.1.14 UsageMetadata 无 reasoning 字段）暂记 0；代理通道
     * LlmGatewayClient 读取写入待 TokenRecorder 接口扩展 reasoning 参数（后续 MR）。
     * completion_tokens 按上游口径已含思维链，成本记账当前即正确。
     */
    private int reasoningTokens = 0;

    private int totalTokens;

    /** 调用结果：success/failed。默认 success（兼容旧数据）。 */
    private String status = "success";

    /** 失败类型（status=failed 时填）：429/5xx/timeout/connection/client_4xx/other。成功时 null。 */
    private String errorType;

    /** 失败原因截断（便于排查，防过长）。成功时 null。 */
    private String errorMessage;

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
    public String getSessionId() {
        return sessionId;
    }
    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }
    public String getRole() {
        return role;
    }
    public void setRole(String role) {
        this.role = role;
    }
    public String getModel() {
        return model;
    }
    public void setModel(String model) {
        this.model = model;
    }
    public String getRouteKey() {
        return routeKey;
    }
    public void setRouteKey(String routeKey) {
        this.routeKey = routeKey;
    }
    public String getProvider() {
        return provider;
    }
    public void setProvider(String provider) {
        this.provider = provider;
    }
    public int getPromptTokens() {
        return promptTokens;
    }
    public void setPromptTokens(int promptTokens) {
        this.promptTokens = promptTokens;
    }
    public int getCompletionTokens() {
        return completionTokens;
    }
    public void setCompletionTokens(int completionTokens) {
        this.completionTokens = completionTokens;
    }
    public int getReasoningTokens() {
        return reasoningTokens;
    }
    public void setReasoningTokens(int reasoningTokens) {
        this.reasoningTokens = reasoningTokens;
    }
    public int getTotalTokens() {
        return totalTokens;
    }
    public void setTotalTokens(int totalTokens) {
        this.totalTokens = totalTokens;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public String getErrorType() {
        return errorType;
    }
    public void setErrorType(String errorType) {
        this.errorType = errorType;
    }
    public String getErrorMessage() {
        return errorMessage;
    }
    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
