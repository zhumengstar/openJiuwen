/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import java.time.LocalDateTime;

/**
 * 报告写作全链路统计（报告写作全链路统计方案 2026-09-11）——单次 ReAct 写作会话一行。
 * 
 * <p>取数点：{@code WritingStatsRail}（agent-core AgentRail 4 钩子，afterModelCall 在 LLM
 * 流式消费完后触发拿完整 usage，每轮一次天然不被 chunk 放大）。统计单元 = 一次
 * {@code ReActChapterWriter.write()/writeBlock()} 调用（章节/块级，含内部重试累积）；
 * 报告级聚合 = 按 session_id SUM。
 * 
 * <p>reasoning_tokens 说明：agent-core 0.1.14 UsageMetadata 无 reasoning 字段，直连通道
 * 记 0（completion_tokens 已含思维链，成本记账正确）；精确思考 token 需内核升级。
 * 
 * <p>对应表 report_writing_stats，Hibernate ddl-auto 自动建。由 lead 侧
 * {@code ReportWritingStatsRecorderImpl} 实现 {@code WritingStatsRecorder} 落库，
 * standalone-mvp 不直接依赖 lead DB。
 *
 * @since v1.0.0
 */
public class ReportWritingStatsEntity {
    private Long id;

    /** 会话 id（lead conversationId=前端 thread.id，报告级分组键）。 */
    private String sessionId;

    /** 章号（1-based；块模式下同章多块同值，章节级聚合 = session_id+chapter_num GROUP BY）。 */
    private int chapterNum;

    /** 章节名（写手/取材入参=章节 skill 名，展示"写的什么"；旧数据 NULL 前端兜底显示 chN）。 */
    private String chapterName;

    /** 实际使用模型（route.model()，写作/取材 resolve 最终结果，含会话覆盖/路由表；报告内可能跨模型）。 */
    private String model;

    /** 输入 token（本次 ReAct 会话所有模型调用 prompt 累计）。 */
    private long promptTokens;

    /** 输出 token（本次 ReAct 会话所有模型调用 completion 累计）。 */
    private long completionTokens;

    /** 思考过程 token 明细 —— agent-core 0.1.14 直连通道记 0（见类注释）。 */
    private long reasoningTokens;

    /** 总 token（本次 ReAct 会话所有模型调用 total 累计）。 */
    private long totalTokens;

    /** 模型调用次数（=轮次，1轮=1次模型调用+可能1次工具调用）。 */
    private int modelCalls;

    /** 大模型推理总耗时（ms）。 */
    private long modelDurationMs;

    /** 工具调用次数（KB/联网搜索/MCP 等全部工具）。 */
    private int toolCalls;

    /** 工具调用总耗时（ms）。 */
    private long toolDurationMs;

    /** 本写作会话墙钟总耗时（ms）。 */
    private long totalDurationMs;

    private LocalDateTime createdAt;

    // --- getter/setter ---
    public Long getId() {
        return id;
    }
    public void setId(Long id) {
        this.id = id;
    }
    public String getSessionId() {
        return sessionId;
    }
    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }
    public int getChapterNum() {
        return chapterNum;
    }
    public void setChapterNum(int chapterNum) {
        this.chapterNum = chapterNum;
    }
    public String getChapterName() {
        return chapterName;
    }
    public void setChapterName(String chapterName) {
        this.chapterName = chapterName;
    }
    public String getModel() {
        return model;
    }
    public void setModel(String model) {
        this.model = model;
    }
    public long getPromptTokens() {
        return promptTokens;
    }
    public void setPromptTokens(long promptTokens) {
        this.promptTokens = promptTokens;
    }
    public long getCompletionTokens() {
        return completionTokens;
    }
    public void setCompletionTokens(long completionTokens) {
        this.completionTokens = completionTokens;
    }
    public long getReasoningTokens() {
        return reasoningTokens;
    }
    public void setReasoningTokens(long reasoningTokens) {
        this.reasoningTokens = reasoningTokens;
    }
    public long getTotalTokens() {
        return totalTokens;
    }
    public void setTotalTokens(long totalTokens) {
        this.totalTokens = totalTokens;
    }
    public int getModelCalls() {
        return modelCalls;
    }
    public void setModelCalls(int modelCalls) {
        this.modelCalls = modelCalls;
    }
    public long getModelDurationMs() {
        return modelDurationMs;
    }
    public void setModelDurationMs(long modelDurationMs) {
        this.modelDurationMs = modelDurationMs;
    }
    public int getToolCalls() {
        return toolCalls;
    }
    public void setToolCalls(int toolCalls) {
        this.toolCalls = toolCalls;
    }
    public long getToolDurationMs() {
        return toolDurationMs;
    }
    public void setToolDurationMs(long toolDurationMs) {
        this.toolDurationMs = toolDurationMs;
    }
    public long getTotalDurationMs() {
        return totalDurationMs;
    }
    public void setTotalDurationMs(long totalDurationMs) {
        this.totalDurationMs = totalDurationMs;
    }
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
