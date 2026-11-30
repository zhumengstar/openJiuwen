/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

/**
 * Token 用量记录 SPI —— LLM 调用后落 token_usage。
 * M1 自 standalone-mvp TokenUsageRecorder 迁入 gateway config 域（记账内聚，§3.5），
 * 签名扩展 routeKey/provider 两维（token_usage 加列配套）；
 * M2 补 role 维（代理通道按岗位记账，直连通道传 null）；
 * MR-2 补 sessionId（2026-09-11）：报告/对话按会话聚合（token_usage.session_id 列，
 * =lead conversationId）。代理通道从请求 body 落；直连通道（agent-core model 层无会话上下文）
 * 传 null——写手/取材 token 已由 report_writing_stats 覆盖。
 * 跨模块注入模式不变：gateway 定义接口，宿主装配实现。
 *
 * @since v1.0.0
 */
public interface TokenRecorder {
    /**
     * 记录成功用量。
     *
     * @param usage 用量明细。
     */
    void record(TokenUsage usage);

    /**
     * 记录失败。
     *
     * @param failure 失败明细。
     */
    void recordFailure(TokenFailure failure);

    /**
     * 成功用量明细（sessionId/role/routeKey/provider 可为 null，直连通道无上下文）。
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @param role 岗位。
     * @param model 模型。
     * @param routeKey 路由键。
     * @param provider 提供者。
     * @param inputTokens 输入 token 数。
     * @param outputTokens 输出 token 数。
     * @param totalTokens 总 token 数。
     */
    record TokenUsage(String sessionId, String agentId, String role, String model, String routeKey, String provider,
                    int inputTokens, int outputTokens, int totalTokens) {
    }

    /**
     * 失败明细（sessionId/role/routeKey/provider 可为 null，直连通道无上下文）。
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @param role 岗位。
     * @param model 模型。
     * @param routeKey 路由键。
     * @param provider 提供者。
     * @param errorType 错误类型。
     * @param errorMessage 错误消息。
     */
    record TokenFailure(String sessionId, String agentId, String role, String model, String routeKey, String provider,
                        String errorType, String errorMessage) {
    }
}
