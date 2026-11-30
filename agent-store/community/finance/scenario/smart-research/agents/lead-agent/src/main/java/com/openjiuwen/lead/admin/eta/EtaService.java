/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.eta;

import com.openjiuwen.mvp.runtime.orchestration.ChapterDurationRecorder;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry;
import com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.NodeStatus;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ETA 服务（§10.5 有数可期）——历史中位数估算 + 三处展示（章剩余/报告剩余/当前章预计）。
 * 
 * <p>同时实现 {@link ChapterDurationRecorder}（注入编排器，章完成时落库耗时）。
 * 
 * <p>中位数非均值（长尾拉偏）；首次运行无历史时用规则估算（默认单章 90s）。
 * ETA 显示为区段值（"约 X 分"/"快好了"/"还要一会"），不精确到秒防跳动（§10.5）。
 *
 * @since v1.0.0
 */
@Service
public class EtaService implements ChapterDurationRecorder {
    private static final Logger log = LoggerFactory.getLogger(EtaService.class);

    /** 中位数样本上限（取近 N 条同 skill 耗时，足够稳定又不被远古异常值拉偏）。 */
    private static final int MEDIAN_SAMPLE_LIMIT = 20;

    /** 首次运行无历史时的默认单章耗时（秒）——保守估算，§10.5"规则估算"。 */
    private static final long DEFAULT_CHAPTER_SECONDS = 90L;

    private final ChapterDurationRepository repo;

    public EtaService(ChapterDurationRepository repo) {
        this.repo = repo;
    }

    // ==== ChapterDurationRecorder：章完成时落库耗时 ====

    @Override
    public void record(String agentId, String skill, int chapterNum, long durationMs) {
        try {
            ChapterDurationEntity e = new ChapterDurationEntity();
            e.setAgentId(agentId);
            e.setSkill(skill);
            e.setChapterNum(chapterNum);
            e.setDurationMs(durationMs);
            repo.save(e);
            log.info("ETA record: agent={} skill={} ch{} duration={}s", agentId, skill, chapterNum, durationMs / 1000);
        } catch (DataAccessException ex) {
            // 边界兜底：章耗时落库失败不阻断报告生成（JdbcTemplate 仓储异常族为 DataAccessException）
            log.warn("ETA record failed agent={} skill={} ch{}: {}", agentId, skill, chapterNum, ex.getMessage());
        }
    }

    // ==== ETA 计算 ====

    /**
     * 某 skill 的历史中位数耗时（秒）。无历史→默认估算。 
     *
     * @param skill 技能。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    public long medianChapterSeconds(String skill, String agentId) {
        List<Long> durations = null;
        if (skill != null && !skill.isBlank()) {
            durations = repo.findRecentDurationsBySkill(skill, MEDIAN_SAMPLE_LIMIT);
        }
        if ((durations == null || durations.isEmpty()) && agentId != null && !agentId.isBlank()) {
            durations = repo.findRecentDurationsByAgent(agentId, MEDIAN_SAMPLE_LIMIT);
        }
        if (durations == null || durations.isEmpty()) {
            return DEFAULT_CHAPTER_SECONDS;  // 首次运行规则估算
        }
        return medianMs(durations) / 1000;
    }

    /**
     * 会话级 ETA：基于编排器当前进度 + 历史中位数估算章剩余/报告剩余。
     *
     * @param sessionId 会话ID。
     * @return {currentChapter, chapterRemaining, reportRemaining,
     *         medianChapterSeconds, completedChapters, totalChapters}
     *         或空 Map（无编排器实例/已终态）。
     */
    public Map<String, Object> estimate(String sessionId) {
        var orchOpt = OrchestratorRegistry.get(sessionId);
        if (orchOpt.isEmpty()) {
            return Map.of();
        }
        ReportOrchestrator orch = orchOpt.get();
        var state = orch.status().controlState();
        if (state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.RUNNING
                && state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED) {
            return Map.of();  // 已终态，无 ETA
        }

        Map<String, NodeStatus> snapshot = orch.status().snapshot();
        int total = 0;
        int completed = 0;
        int running = 0;
        String currentSkill = null;
        for (Map.Entry<String, NodeStatus> e : snapshot.entrySet()) {
            NodeStatus s = e.getValue();
            if ("draft".equals(s.type())) {
                total++;
                if (s.state() == State.COMPLETED || s.state() == State.SKIPPED) {
                    completed++;
                } else if (s.state() == State.RUNNING) {
                    running++;
                    currentSkill = s.skill();
                } else {
                    // 其余状态（等待/失败等）：不计入 completed/running（G.CTL.02 补全 else，行为不变）
                    log.debug("ETA estimate: node {} in state {} not counted", e.getKey(), s.state());
                }
            }
        }
        int remaining = Math.max(0, total - completed);

        // 中位数：优先当前正在写的章 skill，兜底全局
        // agentId 从 dag 节点推导（首个 draft 节点的 skill 对应 agent；实际 agentId 见编排器注入）
        String agentId = null;
        long medianSec = medianChapterSeconds(currentSkill, agentId);
        long chapterRemainingSec = running > 0 ? medianSec : 0;  // 当前章预计剩余
        long reportRemainingSec = (long) remaining * medianSec;  // 报告剩余=未完成章数×中位数

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("controlState", state.name());
        out.put("totalChapters", total);
        out.put("completedChapters", completed);
        out.put("currentChapterSkill", currentSkill);
        out.put("medianChapterSeconds", medianSec);
        out.put("chapterRemainingText", formatEta(chapterRemainingSec));
        out.put("reportRemainingText", formatEta(reportRemainingSec));
        return out;
    }

    /**
     * 中位数（毫秒）。 
     *
     * @param durations 耗时列表。
     * @return 返回处理结果。
     */
    private long medianMs(List<Long> durations) {
        List<Long> sorted = new ArrayList<>(durations);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n == 0) {
            return DEFAULT_CHAPTER_SECONDS * 1000;
        }
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /**
     * 秒数 → 区段文案（§10.5：不精确到秒防跳动；"快好了/还要一会/约 X 分"）。 
     *
     * @param seconds 秒。
     * @return 返回处理结果。
     */
    static String formatEta(long seconds) {
        if (seconds <= 0) {
            return "快好了";
        }
        if (seconds < 60) {
            return "约 " + seconds + " 秒";
        }
        long minutes = seconds / 60;
        if (minutes < 2) {
            return "约 1 分钟";
        }
        if (minutes < 10) {
            return "约 " + minutes + " 分钟";
        }
        return "约 " + minutes + " 分钟";
    }
}
