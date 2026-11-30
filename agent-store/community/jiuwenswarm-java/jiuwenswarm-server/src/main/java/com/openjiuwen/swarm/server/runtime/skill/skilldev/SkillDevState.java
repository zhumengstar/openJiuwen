/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pipeline runtime state (source of truth, in-memory).
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py:SkillDevState}
 * dataclass. Holds the per-stage runtime state for one task and
 * supports the {@code touch} + {@code toCheckpointDict} persistence
 * contract used by {@code StateStore}.
 *
 * <p>In addition to the Python-compatible task fields, Java persists an attempt
 * counter, event sequence, and cancellation marker for restart-safe delivery.</p>
 *
 * @since 0.2.5
 */
public final class SkillDevState {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final String taskId;
    private SkillDevStage stage;
    private SkillDevTaskMode mode;
    private int iteration;
    private Map<String, Object> input;
    private List<String> referenceTexts;
    private String existingSkillMd;
    private Map<String, Object> plan;
    private String planConfirmedAt;
    private Map<String, Object> evals;
    private Map<String, Object> evalResults;
    private List<Map<String, Object>> feedbackHistory;
    private Map<String, Object> descOptimizeResult;
    private String zipPath;
    private int zipSize;
    private String createdAt;
    private String updatedAt;
    private String error;
    private int attempt;
    private long eventSequence;
    private boolean cancelled;

    public SkillDevState(String taskId) {
        this.taskId = taskId;
        this.stage = SkillDevStage.INIT;
        this.mode = SkillDevTaskMode.CREATE;
        this.iteration = 0;
        this.input = new LinkedHashMap<>();
        this.referenceTexts = new ArrayList<>();
        this.existingSkillMd = null;
        this.plan = null;
        this.planConfirmedAt = null;
        this.evals = null;
        this.evalResults = null;
        this.feedbackHistory = new ArrayList<>();
        this.descOptimizeResult = null;
        this.zipPath = null;
        this.zipSize = 0;
        this.createdAt = nowIso();
        this.updatedAt = this.createdAt;
        this.error = null;
        this.attempt = 0;
        this.eventSequence = 0;
        this.cancelled = false;
    }

    public String taskId() {
        return taskId;
    }

    public SkillDevStage stage() {
        return stage;
    }

    public SkillDevState setStage(SkillDevStage stage) {
        this.stage = stage;
        return this;
    }

    public SkillDevTaskMode mode() {
        return mode;
    }

    public SkillDevState setMode(SkillDevTaskMode mode) {
        this.mode = mode;
        return this;
    }

    public int iteration() {
        return iteration;
    }

    public SkillDevState setIteration(int iteration) {
        this.iteration = iteration;
        return this;
    }

    public Map<String, Object> input() {
        return input;
    }

    public SkillDevState setInput(Map<String, Object> input) {
        this.input = input == null ? new LinkedHashMap<>() : input;
        return this;
    }

    public List<String> referenceTexts() {
        return referenceTexts;
    }

    public SkillDevState setReferenceTexts(List<String> referenceTexts) {
        this.referenceTexts = referenceTexts == null ? new ArrayList<>() : referenceTexts;
        return this;
    }

    public String existingSkillMd() {
        return existingSkillMd;
    }

    public SkillDevState setExistingSkillMd(String existingSkillMd) {
        this.existingSkillMd = existingSkillMd;
        return this;
    }

    public Map<String, Object> plan() {
        return plan;
    }

    public SkillDevState setPlan(Map<String, Object> plan) {
        this.plan = plan;
        return this;
    }

    public String planConfirmedAt() {
        return planConfirmedAt;
    }

    public SkillDevState setPlanConfirmedAt(String planConfirmedAt) {
        this.planConfirmedAt = planConfirmedAt;
        return this;
    }

    public Map<String, Object> evals() {
        return evals;
    }

    public SkillDevState setEvals(Map<String, Object> evals) {
        this.evals = evals;
        return this;
    }

    public Map<String, Object> evalResults() {
        return evalResults;
    }

    public SkillDevState setEvalResults(Map<String, Object> evalResults) {
        this.evalResults = evalResults;
        return this;
    }

    public List<Map<String, Object>> feedbackHistory() {
        return feedbackHistory;
    }

    public SkillDevState setFeedbackHistory(
            List<Map<String, Object>> feedbackHistory) {
        this.feedbackHistory = feedbackHistory == null ? new ArrayList<>() : feedbackHistory;
        return this;
    }

    public Map<String, Object> descOptimizeResult() {
        return descOptimizeResult;
    }

    public SkillDevState setDescOptimizeResult(Map<String, Object> descOptimizeResult) {
        this.descOptimizeResult = descOptimizeResult;
        return this;
    }

    public String zipPath() {
        return zipPath;
    }

    public SkillDevState setZipPath(String zipPath) {
        this.zipPath = zipPath;
        return this;
    }

    public int zipSize() {
        return zipSize;
    }

    public SkillDevState setZipSize(int zipSize) {
        this.zipSize = zipSize;
        return this;
    }

    public String createdAt() {
        return createdAt;
    }

    public String updatedAt() {
        return updatedAt;
    }

    public String error() {
        return error;
    }

    public SkillDevState setError(String error) {
        this.error = error;
        return this;
    }

    public int attempt() {
        return attempt;
    }

    public SkillDevState setAttempt(int attempt) {
        this.attempt = Math.max(0, attempt);
        return this;
    }

    public long eventSequence() {
        return eventSequence;
    }

    public synchronized long nextEventSequence() {
        eventSequence++;
        return eventSequence;
    }

    public boolean cancelled() {
        return cancelled;
    }

    public SkillDevState setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
        return this;
    }

    /**
     * Update {@link #updatedAt} to the current wall-clock. Mirrors
     * Python's {@code touch}.
     */
    public SkillDevState touch() {
        this.updatedAt = nowIso();
        return this;
    }

    /**
     * Serialize to a checkpoint dict (the wire format used by
     * {@code StateStore}). Mirrors Python's
     * {@code to_checkpoint_dict}.
     */
    public Map<String, Object> toCheckpointDict() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("task_id", taskId);
        d.put("stage", stage.stageName());
        d.put("mode", mode.modeName());
        d.put("iteration", iteration);
        d.put("input", input);
        d.put("reference_texts", referenceTexts);
        d.put("existing_skill_md", existingSkillMd);
        d.put("plan", plan);
        d.put("plan_confirmed_at", planConfirmedAt);
        d.put("evals", evals);
        d.put("eval_results", evalResults);
        d.put("feedback_history", feedbackHistory);
        d.put("desc_optimize_result", descOptimizeResult);
        d.put("zip_path", zipPath);
        d.put("zip_size", zipSize);
        d.put("created_at", createdAt);
        d.put("updated_at", updatedAt);
        d.put("error", error);
        d.put("attempt", attempt);
        d.put("event_sequence", eventSequence);
        d.put("cancelled", cancelled);
        return d;
    }

    /**
     * Factory that rebuilds a {@code SkillDevState} from a
     * {@link #toCheckpointDict} dict. Mirrors Python's
     * {@code from_checkpoint_dict}.
     */
    public static SkillDevState fromCheckpointDict(Map<String, Object> data) {
        if (data == null) {
            return null;
        }
        SkillDevState s = new SkillDevState(String.valueOf(data.getOrDefault("task_id", "")));
        Object stage = data.get("stage");
        if (stage != null) {
            try {
                s.setStage(SkillDevStage.valueOf(stage.toString().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // leave the default
            }
        }
        Object mode = data.get("mode");
        if (mode != null) {
            try {
                s.setMode(SkillDevTaskMode.valueOf(mode.toString().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // leave the default
            }
        }
        Object iter = data.get("iteration");
        if (iter instanceof Number n) {
            s.setIteration(n.intValue());
        }
        Object input = data.get("input");
        if (input instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            s.setInput(typed);
        }
        Object refs = data.get("reference_texts");
        if (refs instanceof List<?> l) {
            @SuppressWarnings("unchecked")
            List<String> typed = (List<String>) l;
            s.setReferenceTexts(typed);
        }
        Object existing = data.get("existing_skill_md");
        if (existing != null) {
            s.setExistingSkillMd(existing.toString());
        }
        Object plan = data.get("plan");
        if (plan instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            s.setPlan(typed);
        }
        Object planConfirmedAt = data.get("plan_confirmed_at");
        if (planConfirmedAt != null) {
            s.setPlanConfirmedAt(planConfirmedAt.toString());
        }
        Object evals = data.get("evals");
        if (evals instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            s.setEvals(typed);
        }
        Object evalResults = data.get("eval_results");
        if (evalResults instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            s.setEvalResults(typed);
        }
        Object feedback = data.get("feedback_history");
        if (feedback instanceof List<?> l) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> typed = (List<Map<String, Object>>) l;
            s.setFeedbackHistory(typed);
        }
        Object desc = data.get("desc_optimize_result");
        if (desc instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            s.setDescOptimizeResult(typed);
        }
        Object zipPath = data.get("zip_path");
        if (zipPath != null) {
            s.setZipPath(zipPath.toString());
        }
        Object zipSize = data.get("zip_size");
        if (zipSize instanceof Number n) {
            s.setZipSize(n.intValue());
        }
        Object createdAt = data.get("created_at");
        if (createdAt != null) {
            s.createdAt = createdAt.toString();
        }
        Object updatedAt = data.get("updated_at");
        if (updatedAt != null) {
            s.updatedAt = updatedAt.toString();
        }
        Object error = data.get("error");
        if (error != null) {
            s.setError(error.toString());
        }
        Object attempt = data.get("attempt");
        if (attempt instanceof Number number) {
            s.setAttempt(number.intValue());
        }
        Object eventSequence = data.get("event_sequence");
        if (eventSequence instanceof Number number) {
            s.eventSequence = Math.max(0, number.longValue());
        }
        s.setCancelled(Boolean.TRUE.equals(data.get("cancelled")));
        return s;
    }

    private static String nowIso() {
        return OffsetDateTime.now(ZONE).toString();
    }
}
