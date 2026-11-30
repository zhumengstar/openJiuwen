/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报告写作统计查询端点（MR-2 管理面展示）——report_writing_stats 表按 session 聚合。
 * 
 * <p>数据来源：WritingStatsRail 写作+取材打点落库（#391 表+#396 取材纳入）。一个报告会话
 * （sessionId=conversationId）的 5 项指标：总 token（含思考列）、总用时、轮次（模型调用数）、
 * 大模型推理总耗时、工具调用总耗时。报告级=按 sessionId SUM（方案 §2.7）。
 * 
 * <p>消费方：管理面报告统计面板（会话列表 → 报告级汇总 → 章节级明细）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/report-writing-stats")
public class ReportWritingStatsController {
    private final ReportWritingStatsRepository repository;

    public ReportWritingStatsController(ReportWritingStatsRepository repository) {
        this.repository = repository;
    }

    /**
     * 有写作统计的会话列表（含汇总），按最近落库时间倒序。range=today/7d/30d/all，按 createdAt 过滤。
     * 
     * <p>报告标题口径（2026-10-10）：{@code report_subject} 优先（模型自拟 topic / 用户经 set_report_title
     * 改名），空则回落会话标题（用户原话）——与中栏报告名同源。字段名仍是 {@code title}，管理面前端零改动。 
     *
     * @param range 范围。
     * @return 返回处理结果。
     */
    @GetMapping("/sessions")
    public List<Map<String, Object>> sessions(
            @RequestParam(defaultValue = "7d") String range) {
        return repository.listSessions(computeSince(range)).stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessionId", s.getSessionId());
            m.put("title", resolveReportTitle(s.getReportSubject(), s.getTitle()));
            m.put("totalTokens", s.getTotalTokens());
            m.put("modelCalls", s.getModelCalls());
            m.put("toolCalls", s.getToolCalls());
            m.put("totalDurationMs", s.getTotalDurationMs());
            m.put("updatedAt", s.getUpdatedAt());
            return m;
        }).toList();
    }

    /**
     * 报告标题合并（纯函数直测锚）：report_subject 非空取它，否则回落会话标题。
     *
     * @param reportSubject conversation.report_subject（可能 null/空白）
     * @param title         conversation.title（用户原话，可能 null）
     * @return 返回解析报告标题的结果。
     */
    static String resolveReportTitle(String reportSubject, String title) {
        return (reportSubject != null && !reportSubject.isBlank()) ? reportSubject : title;
    }

    /**
     * range → since 时间（与 TokenStatsController.computeSince 一致）。 
     *
     * @param range 范围。
     * @return 返回计算起始的结果。
     */
    private LocalDateTime computeSince(String range) {
        String effectiveRange = range;
        if (effectiveRange == null) {
            effectiveRange = "7d";
        }
        return switch (effectiveRange) {
            case "today" -> LocalDateTime.now().toLocalDate().atStartOfDay();
            case "30d" -> LocalDateTime.now().minusDays(30);
            case "all" -> LocalDateTime.of(1970, 1, 1, 0, 0);
            default -> LocalDateTime.now().minusDays(7);
        };
    }

    /**
     * 报告级聚合（单会话 SUM）：token/轮次/LLM耗时/工具耗时/总用时。 
     *
     * @param sessionId 会话ID。
     * @return 返回摘要的结果。
     */
    @GetMapping("/summary")
    public ReportWritingStatsRepository.ReportAgg summary(@RequestParam("sessionId") String sessionId) {
        return repository.aggregateBySession(sessionId);
    }

    /**
     * 章节级明细（单会话逐章 SUM）。 
     *
     * @param sessionId 会话ID。
     * @return 返回章节列表的结果。
     */
    @GetMapping("/chapters")
    public List<ReportWritingStatsRepository.ChapterAgg> chapters(@RequestParam("sessionId") String sessionId) {
        return repository.chaptersBySession(sessionId);
    }
}
