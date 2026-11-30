/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import com.openjiuwen.mvp.runtime.ReActChapterWriter;
import com.openjiuwen.mvp.runtime.WritingStats;
import com.openjiuwen.mvp.runtime.orchestration.WritingStatsRecorder;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * 报告写作统计记录器（报告写作全链路统计方案 2026-09-11）——lead 侧实现
 * {@link WritingStatsRecorder}，单次 ReAct 写作会话结束后落 report_writing_stats 表。
 * 
 * <p>静态注入：启动时 {@link ReActChapterWriter#setStatsRecorder} 接线（同
 * TokenRecordingModelClient.setRecorder 模式），standalone-mvp 侧 fire-and-forget 调用，
 * null 安全不阻断写作。落库失败仅告警（统计不影响报告生成）。
 *
 * @since v1.0.0
 */
@Component
public class ReportWritingStatsRecorderImpl implements WritingStatsRecorder {
    private static final Logger log = LoggerFactory.getLogger(ReportWritingStatsRecorderImpl.class);

    private final ReportWritingStatsRepository repo;

    public ReportWritingStatsRecorderImpl(ReportWritingStatsRepository repo) {
        this.repo = repo;
    }

    /**
     * 装配。
     */
    @PostConstruct
    public void wire() {
        ReActChapterWriter.setStatsRecorder(this);
        log.info("WritingStatsRecorder wired to ReActChapterWriter (report_writing_stats persist ready)");
    }

    @Override
    public void record(String sessionId, WritingStats stats) {
        try {
            ReportWritingStatsEntity e = new ReportWritingStatsEntity();
            e.setSessionId(sessionId);
            e.setChapterNum(stats.chapterNum());
            e.setChapterName(stats.chapterName());
            e.setModel(stats.modelName());
            e.setPromptTokens(stats.promptTokens());
            e.setCompletionTokens(stats.completionTokens());
            e.setReasoningTokens(stats.reasoningTokens());
            e.setTotalTokens(stats.totalTokens());
            e.setModelCalls(stats.modelCalls());
            e.setModelDurationMs(stats.modelDurationMs());
            e.setToolCalls(stats.toolCalls());
            e.setToolDurationMs(stats.toolDurationMs());
            e.setTotalDurationMs(stats.totalDurationMs());
            repo.save(e);
            log.info("report writing stats: session={} ch{} tokens={} turns={} model reasoning={}ms tools={}ms total "
                    + "duration={}ms",
                sessionId, stats.chapterNum(), stats.totalTokens(), stats.modelCalls(),
                stats.modelDurationMs(), stats.toolDurationMs(), stats.totalDurationMs());
        } catch (DataAccessException ex) {
            // 边界兜底：写作统计落库失败不阻断报告生成（JdbcTemplate 仓储异常族为 DataAccessException）
            log.warn("report writing stats persist failed session={}: {}", sessionId, ex.getMessage());
        }
    }
}
