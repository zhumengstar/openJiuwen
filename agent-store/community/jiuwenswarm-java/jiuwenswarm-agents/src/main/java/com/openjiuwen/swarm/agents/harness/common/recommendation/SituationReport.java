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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Situation report builder — aggregates multi-session history, user profile,
 * recommendation history, and pending commitments into a single LLM-ready
 * context.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.situation_report}.
 */
public final class SituationReport {

    private static final Logger LOG = LoggerFactory.getLogger(SituationReport.class);

    private SituationReport() {
    }

    // ── Data structures ──────────────────────────────────────────

    /**
     * Summary of a single session for the situation report.
     */
    public static final class SessionSummary {

        private final String sessionId;
        private String channelId = "default";
        private String title = "";
        private double lastMessageAt = 0.0;
        private int messageCount = 0;
        private String compressedHistory = "";
        private Map<String, Object> deliveryContext;

        public SessionSummary(String sessionId) {
            this.sessionId = sessionId;
        }

        public String getSessionId() {
            return sessionId;
        }

        public String getChannelId() {
            return channelId;
        }

        public void setChannelId(String v) {
            this.channelId = v;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String v) {
            this.title = v;
        }

        public double getLastMessageAt() {
            return lastMessageAt;
        }

        public void setLastMessageAt(double v) {
            this.lastMessageAt = v;
        }

        public int getMessageCount() {
            return messageCount;
        }

        public void setMessageCount(int v) {
            this.messageCount = v;
        }

        public String getCompressedHistory() {
            return compressedHistory;
        }

        public void setCompressedHistory(String v) {
            this.compressedHistory = v;
        }

        public Map<String, Object> getDeliveryContext() {
            return deliveryContext;
        }

        public void setDeliveryContext(Map<String, Object> v) {
            this.deliveryContext = v;
        }
    }

    /**
     * Aggregated context for the proactive engine's LLM tick.
     */
    public static final class Report {

        private List<SessionSummary> sessions = new ArrayList<>();
        private String recommendationHistorySummary = "";
        private String skillsSummary = "";
        private List<Map<String, Object>> calendarEvents = new ArrayList<>();

        public List<SessionSummary> getSessions() {
            return sessions;
        }

        public void setSessions(List<SessionSummary> v) {
            this.sessions = v;
        }

        public String getRecommendationHistorySummary() {
            return recommendationHistorySummary;
        }

        public void setRecommendationHistorySummary(String v) {
            this.recommendationHistorySummary = v;
        }

        public String getSkillsSummary() {
            return skillsSummary;
        }

        public void setSkillsSummary(String v) {
            this.skillsSummary = v;
        }

        public List<Map<String, Object>> getCalendarEvents() {
            return calendarEvents;
        }

        public void setCalendarEvents(List<Map<String, Object>> v) {
            this.calendarEvents = v;
        }

        /** True when there is no conversation content to analyze. */
        public boolean isEmpty() {
            return sessions.stream().noneMatch(s -> !s.getCompressedHistory().isEmpty());
        }

        /** Return the session with the latest activity for push delivery. */
        public SessionSummary mostRecentActiveSession() {
            List<SessionSummary> active = new ArrayList<>();
            for (SessionSummary s : sessions) {
                if (s.getLastMessageAt() > 0) {
                    active.add(s);
                }
            }
            if (active.isEmpty()) {
                return null;
            }
            return Collections.max(active, Comparator.comparingDouble(SessionSummary::getLastMessageAt));
        }

        /** Return the most recent active session on the given channel. */
        public SessionSummary findSessionForChannel(String channel) {
            if (channel == null || channel.isEmpty()) {
                return mostRecentActiveSession();
            }
            String target = channel.strip().toLowerCase();
            List<SessionSummary> active = new ArrayList<>();
            for (SessionSummary s : sessions) {
                String cid = s.getChannelId() != null ? s.getChannelId() : "";
                if (cid.strip().toLowerCase().equals(target) && s.getLastMessageAt() > 0) {
                    active.add(s);
                }
            }
            if (active.isEmpty()) {
                return null;
            }
            return Collections.max(active, Comparator.comparingDouble(SessionSummary::getLastMessageAt));
        }

        /** Render the full report as LLM-readable markdown. */
        public String renderForLlm() {
            List<String> parts = new ArrayList<>();

            List<SessionSummary> active = new ArrayList<>();
            for (SessionSummary s : sessions) {
                if (!s.getCompressedHistory().isEmpty()) {
                    active.add(s);
                }
            }
            if (!active.isEmpty()) {
                SessionSummary current = active.get(0);
                String channelLabel = current.getChannelId() != null && !current.getChannelId().isEmpty()
                        ? current.getChannelId() : "default";
                parts.add("## 当前对话（所有推荐基于此）");
                String title = (current.getTitle() != null && !current.getTitle().isEmpty())
                        ? current.getTitle()
                        : (current.getSessionId().length() >= 16
                                ? current.getSessionId().substring(0, 16)
                                : current.getSessionId());
                parts.add("### 会话: " + title + " (channel: " + channelLabel + ")");
                parts.add(current.getCompressedHistory());
                parts.add("");
            }

            parts.add("## 历史推荐记录（系统生成，非用户表达，禁止提取进画像）");
            parts.add(recommendationHistorySummary.isEmpty() ? "（无推荐历史）"
                    : recommendationHistorySummary);

            if (!calendarEvents.isEmpty()) {
                parts.add("");
                parts.add("## 即将到来的日程");
                for (Map<String, Object> ev : calendarEvents) {
                    String title = String.valueOf(ev.getOrDefault("title", ""));
                    String start = String.valueOf(ev.getOrDefault("start", ""));
                    String end = String.valueOf(ev.getOrDefault("end", ""));
                    String location = String.valueOf(ev.getOrDefault("location", ""));
                    String line = "- " + start + " ~ " + end + " " + title;
                    line = line.stripTrailing();
                    if (!location.isEmpty()) {
                        line += " @ " + location;
                    }
                    parts.add(line);
                }
            }

            if (!skillsSummary.isEmpty()) {
                parts.add("");
                parts.add("## 候选 Skill");
                parts.add(skillsSummary);
            }

            return String.join("\n", parts);
        }
    }

    // ── Session scanning ─────────────────────────────────────────

    /**
     * Filter sessions by their {@code mode} field (prefix match).
     *
     * <p>Defaults to "agent" — only scan agent-type sessions.
     */
    static boolean matchSessionMode(Map<String, Object> meta, String modePrefix) {
        if (modePrefix == null) {
            return true;
        }
        Object modeObj = meta.get("mode");
        String sessionMode = modeObj != null ? String.valueOf(modeObj).strip() : "";
        if (sessionMode.isEmpty()) {
            return false;
        }
        return sessionMode.startsWith(modePrefix);
    }

    /**
     * Scan the sessions directory and build summaries for recent active
     * sessions.
     */
    public static List<SessionSummary> scanSessions(int maxSessions, int maxRounds, String modePrefix) {
        Path sessionsDir = Paths.getAgentSessionsDir();
        if (!Files.isDirectory(sessionsDir)) {
            return new ArrayList<>();
        }

        List<SessionSummary> summaries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(sessionsDir)) {
            stream.filter(Files::isDirectory)
                    .forEach(sessionDir -> {
                        String sessionId = sessionDir.getFileName().toString();
                        if (sessionId.startsWith("heartbeat")) {
                            return;
                        }
                        Path metaPath = sessionDir.resolve("metadata.json");
                        if (!Files.isRegularFile(metaPath)) {
                            return;
                        }
                        // history file: getReadHistoryPath(sessionId)
                        Path historyPath = resolveHistoryPath(sessionId);
                        if (!Files.isRegularFile(historyPath)) {
                            return;
                        }

                        Map<String, Object> meta = readMetadata(metaPath);
                        if (meta == null || meta.isEmpty()) {
                            return;
                        }
                        if (!matchSessionMode(meta, modePrefix)) {
                            return;
                        }

                        Object lastMsgObj = meta.get("last_message_at");
                        double lastTs = toDouble(lastMsgObj, 0.0);
                        if (lastTs <= 0) {
                            return;
                        }

                        String compressed = compressHistoryForProfile(sessionId, maxRounds);

                        Map<String, Object> deliveryCtx = null;
                        Object dcObj = meta.get("delivery_context");
                        if (dcObj instanceof Map<?, ?> dcMap) {
                            deliveryCtx = new LinkedHashMap<>();
                            for (String k : new String[]{"channel_id", "route_metadata", "session_id"}) {
                                Object v = dcMap.get(k);
                                if (v != null) {
                                    deliveryCtx.put(k, v);
                                }
                            }
                        }

                        SessionSummary summary = new SessionSummary(sessionId);
                        Object cidObj = meta.get("channel_id");
                        summary.setChannelId(cidObj != null ? String.valueOf(cidObj) : "default");
                        Object titleObj = meta.get("title");
                        summary.setTitle(titleObj != null ? String.valueOf(titleObj) : "");
                        summary.setLastMessageAt(lastTs);
                        Object mcObj = meta.get("message_count");
                        summary.setMessageCount(toInt(mcObj, 0));
                        summary.setCompressedHistory(compressed);
                        summary.setDeliveryContext(deliveryCtx);
                        summaries.add(summary);
                    });
        } catch (IOException e) {
            LOG.debug("[SituationReport] scan_sessions failed: {}", e.getMessage());
            return new ArrayList<>();
        }

        summaries.sort(Comparator.comparingDouble(SessionSummary::getLastMessageAt).reversed());
        if (summaries.size() > maxSessions) {
            return new ArrayList<>(summaries.subList(0, maxSessions));
        }
        return summaries;
    }

    private static Path resolveHistoryPath(String sessionId) {
        // Mirrors session_history.get_read_history_path: history.jsonl (new) or history.json (legacy)
        Path sessionDir = Paths.getAgentSessionsDir().resolve(sessionId);
        Path jsonlPath = sessionDir.resolve("history.jsonl");
        if (Files.isRegularFile(jsonlPath)) {
            return jsonlPath;
        }
        return sessionDir.resolve("history.json");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMetadata(Path metaPath) {
        try {
            String text = Files.readString(metaPath);
            Map<String, Object> m = Json.parseMap(text);
            return m;
        } catch (Exception e) {
            LOG.debug("[SituationReport] metadata read failed: {}", e.getMessage());
        }
        return null;
    }

    // ── History compression ─────────────────────────────────────

    /**
     * Read a session's history and compress into [User]/[Assistant] rounds.
     */
    @SuppressWarnings("unchecked")
    static String compressHistoryForProfile(String sessionId, int maxRounds) {
        Path historyPath = resolveHistoryPath(sessionId);
        if (!Files.isRegularFile(historyPath)) {
            return "";
        }
        Object data;
        try {
            String text = Files.readString(historyPath);
            data = Json.parseList(text);
            if (data == null) {
                return "";
            }
        } catch (Exception e) {
            return "";
        }

        List<Object> entries = (List<Object>) data;
        List<String[]> rounds = new ArrayList<>();
        String currentUser = null;
        List<String> assistantBuffer = new ArrayList<>();

        for (Object o : entries) {
            if (!(o instanceof Map<?, ?> entry)) {
                continue;
            }
            Object roleObj = entry.get("role");
            String role = roleObj != null ? String.valueOf(roleObj) : "";
            Object eventTypeObj = entry.get("event_type");
            String eventType = eventTypeObj != null ? String.valueOf(eventTypeObj) : "";

            if ("user".equals(role)) {
                if (currentUser != null && !assistantBuffer.isEmpty()) {
                    rounds.add(new String[]{currentUser, String.join("", assistantBuffer)});
                }
                currentUser = extractText(entry.get("content"));
                assistantBuffer.clear();
            } else if ("assistant".equals(role)
                    && ("chat.delta".equals(eventType) || "chat.final".equals(eventType))) {
                String t = extractText(entry.get("content")).strip();
                if (!t.isEmpty()) {
                    assistantBuffer.add(t);
                }
            }
        }
        if (currentUser != null && !assistantBuffer.isEmpty()) {
            rounds.add(new String[]{currentUser, String.join("", assistantBuffer)});
        }

        if (rounds.size() > maxRounds) {
            rounds = new ArrayList<>(rounds.subList(rounds.size() - maxRounds, rounds.size()));
        }

        List<String> parts = new ArrayList<>();
        for (String[] round : rounds) {
            String userText = round[0];
            String assistantText = round[1];
            parts.add("[User]: " + truncate(userText, 1000));
            parts.add("[Assistant]: " + truncate(assistantText, 3000));
        }
        return String.join("\n\n", parts);
    }

    private static String extractText(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> l) {
            List<String> items = new ArrayList<>();
            for (Object o : l) {
                if (o instanceof String s) {
                    items.add(s);
                }
            }
            return String.join(" ", items);
        }
        return String.valueOf(content);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ── Skills formatting ────────────────────────────────────────

    /**
     * Render skill list for LLM context.
     */
    public static String formatSkillsForLlm(List<Map<String, Object>> skills) {
        if (skills == null || skills.isEmpty()) {
            return "（无候选 skill）";
        }
        List<String> lines = new ArrayList<>();
        for (Map<String, Object> s : skills) {
            String name = String.valueOf(s.getOrDefault("name", ""));
            String desc = String.valueOf(s.getOrDefault("description", ""));
            desc = desc.length() > 80 ? desc.substring(0, 80) : desc;
            Object installedObj = s.get("installed");
            boolean installed = installedObj != null && Boolean.parseBoolean(String.valueOf(installedObj));
            String source = String.valueOf(s.getOrDefault("source", ""));
            String status;
            if (installed) {
                status = "[已安装]";
            } else if ("builtin".equals(source)) {
                status = "[未安装·内置技能]";
            } else {
                status = "[未安装]";
            }
            lines.add("- " + name + " | " + desc + " " + status);
        }
        return String.join("\n", lines);
    }

    // ── Recommendation history formatting ───────────────────────

    /**
     * Render recommendation history for LLM context.
     */
    public static String formatRecommendationHistory(List<Map<String, Object>> history) {
        if (history == null || history.isEmpty()) {
            return "（无推荐历史）";
        }
        List<String> lines = new ArrayList<>();
        int start = Math.max(0, history.size() - 10);
        for (int i = start; i < history.size(); i++) {
            Map<String, Object> r = history.get(i);
            String rtype = String.valueOf(r.getOrDefault("type", "?"));
            String target = String.valueOf(r.getOrDefault("target", "?"));
            lines.add("- [" + rtype + "] " + target);
        }
        return String.join("\n", lines);
    }

    // ── Build ────────────────────────────────────────────────────

    /**
     * Build a SituationReport from the current state of sessions and profile.
     */
    public static Report buildSituationReport(int maxRounds,
                                              List<Map<String, Object>> skills,
                                              String modePrefix) {
        // 1. Scan sessions
        List<SessionSummary> sessions = scanSessions(10, maxRounds, modePrefix);

        // 2. Recommendation history (from state, not profile)
        ProfileExtractor.RecommendationState state = ProfileExtractor.loadRecommendationState();
        List<Map<String, Object>> recHistory = state.getRecommendationHistory();
        String recSummary = formatRecommendationHistory(recHistory);

        // 3. Skills
        String skillsSummary = skills != null ? formatSkillsForLlm(skills) : "";

        // 4. Calendar events (MCP calendar server; [] if unconfigured/unreachable)
        List<Map<String, Object>> calendarEvents = CalendarSource.fetchCalendarEvents();

        Report report = new Report();
        report.setSessions(sessions);
        report.setRecommendationHistorySummary(recSummary);
        report.setSkillsSummary(skillsSummary);
        report.setCalendarEvents(calendarEvents);
        return report;
    }

    // ── Numeric helpers ─────────────────────────────────────────

    private static double toDouble(Object v, double def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int toInt(Object v, int def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
