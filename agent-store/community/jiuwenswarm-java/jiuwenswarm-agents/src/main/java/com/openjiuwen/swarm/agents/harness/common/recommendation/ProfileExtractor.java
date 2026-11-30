/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.recommendation;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Recommendation state persistence for the proactive recommendation engine.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.profile_extractor}.
 *
 * <p>Only stores engine runtime state — cooldown records + recommendation
 * history. User profile (preferences/goals/interests/commitments) is
 * deprecated; all recommendations are now based on the current conversation.
 *
 * <p>Storage: {@code <agent_workspace_dir>/recommendation.json}
 */
public final class ProfileExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileExtractor.class);

    private ProfileExtractor() {
    }

    // ── RecommendationState ──────────────────────────────────────

    /**
     * Persistent state for the proactive recommendation engine.
     */
    public static final class RecommendationState {

        /** Past recommendations with type, target, reason, timestamp (max 20). */
        private List<Map<String, Object>> recommendationHistory = new ArrayList<>();

        /** Cooldown records: target → last recommended timestamp. */
        private Map<String, Object> cooldownRecords = new LinkedHashMap<>();

        private String lastUpdated = "";

        public List<Map<String, Object>> getRecommendationHistory() {
            return recommendationHistory;
        }

        public void setRecommendationHistory(List<Map<String, Object>> v) {
            this.recommendationHistory = v != null ? v : new ArrayList<>();
        }

        public Map<String, Object> getCooldownRecords() {
            return cooldownRecords;
        }

        public void setCooldownRecords(Map<String, Object> v) {
            this.cooldownRecords = v != null ? v : new LinkedHashMap<>();
        }

        public String getLastUpdated() {
            return lastUpdated;
        }

        public void setLastUpdated(String v) {
            this.lastUpdated = v;
        }

        /** Append a recommendation record and cap at 20 entries. */
        public void addRecommendation(Map<String, Object> rec) {
            recommendationHistory.add(rec);
            if (recommendationHistory.size() > 20) {
                recommendationHistory = new ArrayList<>(
                        recommendationHistory.subList(recommendationHistory.size() - 20,
                                recommendationHistory.size()));
            }
        }

        /** Update lastUpdated timestamp. */
        public void touch() {
            this.lastUpdated = Instant.now().atOffset(ZoneOffset.UTC)
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        }
    }

    // ── File helpers ─────────────────────────────────────────────

    private static Path defaultStatePath() {
        return Paths.getAgentWorkspaceDir().resolve("recommendation.json");
    }

    /**
     * Load state from disk, returning empty state on missing/corrupt file.
     */
    @SuppressWarnings("unchecked")
    public static RecommendationState loadRecommendationState(Path path) {
        Path statePath = path != null ? path : defaultStatePath();
        if (!Files.isRegularFile(statePath) || fileSize(statePath) == 0) {
            return new RecommendationState();
        }
        try {
            String text = Files.readString(statePath);
            Map<String, Object> rawMap = Json.parseMap(text);
            if (rawMap == null) {
                return new RecommendationState();
            }
            RecommendationState state = new RecommendationState();

            Object histObj = rawMap.get("recommendation_history");
            if (histObj instanceof List<?> l) {
                List<Map<String, Object>> history = new ArrayList<>();
                for (Object h : l) {
                    if (h instanceof Map<?, ?> hm) {
                        history.add((Map<String, Object>) (Map<?, ?>) hm);
                    }
                }
                state.recommendationHistory = history;
            }

            Object cdObj = rawMap.get("cooldown_records");
            if (cdObj instanceof Map<?, ?> cdm) {
                Map<String, Object> cd = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : cdm.entrySet()) {
                    cd.put(String.valueOf(e.getKey()), e.getValue());
                }
                state.cooldownRecords = cd;
            }

            Object lu = rawMap.get("last_updated");
            state.lastUpdated = lu != null ? String.valueOf(lu) : "";

            return state;
        } catch (Exception e) {
            LOG.warn("[RecommendationState] load failed: {}", e.getMessage());
            return new RecommendationState();
        }
    }

    public static RecommendationState loadRecommendationState() {
        return loadRecommendationState(null);
    }

    /**
     * Persist state to disk.
     */
    public static void saveRecommendationState(RecommendationState state, Path path) {
        Path statePath = path != null ? path : defaultStatePath();
        try {
            Files.createDirectories(statePath.getParent());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("recommendation_history", state.recommendationHistory);
            data.put("cooldown_records", state.cooldownRecords);
            data.put("last_updated", state.lastUpdated);
            Files.writeString(statePath, Json.stringify(data), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("[RecommendationState] save failed: {}", e.getMessage());
        }
    }

    public static void saveRecommendationState(RecommendationState state) {
        saveRecommendationState(state, null);
    }

    private static long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }
}
