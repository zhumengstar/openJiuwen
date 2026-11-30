/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.recommendation;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Proactive recommendation building blocks: decision types, skill discovery,
 * rate limiting, cooldown, and LLM analysis helpers.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.proactive_actions}.
 *
 * <p>Prompts are in {@link ProactivePrompts}; the tick loop is in
 * {@link ProactiveEngine}; situation report in {@link SituationReport}.
 * This file provides the building blocks those modules call.
 */
public final class ProactiveActions {

    private static final Logger LOG = LoggerFactory.getLogger(ProactiveActions.class);

    private ProactiveActions() {
    }

    // ---- Rate limiting ----

    private static final Object DAILY_LOCK = new Object();
    private static final Map<String, Integer> DAILY_COUNTS = new ConcurrentHashMap<>();

    private static String todayKey() {
        return Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    }

    public static int todayRecommendCount() {
        synchronized (DAILY_LOCK) {
            return DAILY_COUNTS.getOrDefault(todayKey(), 0);
        }
    }

    public static int incrementDailyCount() {
        synchronized (DAILY_LOCK) {
            String key = todayKey();
            DAILY_COUNTS.merge(key, 1, Integer::sum);
            return DAILY_COUNTS.get(key);
        }
    }

    public static void pruneDailyCounts() {
        String cutoff = Instant.now().minusSeconds(2 * 86400L).atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        synchronized (DAILY_LOCK) {
            DAILY_COUNTS.keySet().removeIf(k -> k.compareTo(cutoff) < 0);
        }
    }

    // ---- Cooldown ----

    static final int COOLDOWN_HOURS = 24;
    static final long COOLDOWN_SECONDS = COOLDOWN_HOURS * 3600L;

    /**
     * Check if target is cooled down, using persisted cooldown records from profile.
     *
     * @param target  recommendation target
     * @param profile profile object with a {@code cooldownRecords} map
     * @param hours   cooldown window in hours
     * @return {@code true} if the target is cooled down
     */
    @SuppressWarnings("unchecked")
    public static boolean isCooledDown(String target, Object profile, int hours) {
        Map<String, Object> cooldownRecords = getCooldownRecords(profile);
        if (cooldownRecords == null) {
            return true;
        }
        Object lastObj = cooldownRecords.get(target);
        if (lastObj == null) {
            return true;
        }
        double last = toDouble(lastObj, 0.0);
        return (System.currentTimeMillis() / 1000.0 - last) >= hours * 3600.0;
    }

    /** Overload with default cooldown. */
    public static boolean isCooledDown(String target, Object profile) {
        return isCooledDown(target, profile, COOLDOWN_HOURS);
    }

    @SuppressWarnings("unchecked")
    public static void markRecommended(String target, Object profile) {
        Map<String, Object> cooldownRecords = getOrCreateCooldownRecords(profile);
        if (cooldownRecords != null) {
            cooldownRecords.put(target, System.currentTimeMillis() / 1000.0);
        }
    }

    @SuppressWarnings("unchecked")
    public static void pruneCooldownRecords(Object profile) {
        Map<String, Object> cooldownRecords = getCooldownRecords(profile);
        if (cooldownRecords == null) {
            return;
        }
        double cutoff = System.currentTimeMillis() / 1000.0 - COOLDOWN_SECONDS;
        cooldownRecords.entrySet().removeIf(e -> toDouble(e.getValue(), 0.0) < cutoff);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getCooldownRecords(Object profile) {
        if (profile == null) {
            return null;
        }
        try {
            java.lang.reflect.Field f = profile.getClass().getDeclaredField("cooldownRecords");
            f.setAccessible(true);
            Object v = f.get(profile);
            return v instanceof Map<?, ?> m ? (Map<String, Object>) (Map<?, ?>) m : null;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getOrCreateCooldownRecords(Object profile) {
        if (profile == null) {
            return null;
        }
        try {
            java.lang.reflect.Field f = profile.getClass().getDeclaredField("cooldownRecords");
            f.setAccessible(true);
            Object v = f.get(profile);
            if (v == null) {
                Map<String, Object> m = new LinkedHashMap<>();
                f.set(profile, m);
                return m;
            }
            return v instanceof Map<?, ?> m ? (Map<String, Object>) (Map<?, ?>) m : null;
        } catch (Exception e) {
            LOG.debug("[ProactiveEngine] profile has no cooldownRecords field");
            return null;
        }
    }

    // ---- Recommendation decision ----

    /**
     * What the engine decided to proactively tell the user.
     */
    public static final class RecommendationDecision {
        private final String type;
        private final String target;
        private final String reason;
        private final double urgency;

        public RecommendationDecision(String type, String target, String reason, double urgency) {
            this.type = type;
            this.target = target;
            this.reason = reason;
            this.urgency = urgency;
        }

        public String getType() {
            return type;
        }

        public String getTarget() {
            return target;
        }

        public String getReason() {
            return reason;
        }

        public double getUrgency() {
            return urgency;
        }

        @Override
        public String toString() {
            return type + ":" + target;
        }
    }

    /**
     * Output from the unified LLM analysis call.
     */
    public static final class AnalysisResult {
        private final RecommendationDecision decision;

        public AnalysisResult() {
            this(null);
        }

        public AnalysisResult(RecommendationDecision decision) {
            this.decision = decision;
        }

        public RecommendationDecision getDecision() {
            return decision;
        }
    }

    /**
     * Parse urgency to double in [0,1]; return default on failure.
     */
    static double safeUrgency(Object value, double defaultValue) {
        double f = toDouble(value, Double.NaN);
        if (Double.isNaN(f) || f < 0.0) {
            return defaultValue;
        }
        return Math.min(f, 1.0);
    }

    private static double toDouble(Object value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    // ---- Skill discovery ----

    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile(
            "^---\\s*\\n(.*?)\\n---\\s*\\n?(.*)", Pattern.DOTALL);
    private static final Pattern KV_LINE = Pattern.compile("^(\\w[\\w_-]*)\\s*:\\s*(.*)");

    /**
     * Parse a SKILL.md file's YAML frontmatter into a metadata map.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseSkillMd(Path mdPath) {
        String text;
        try {
            text = Files.readString(mdPath);
        } catch (Exception e) {
            return null;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Matcher fmMatch = FRONTMATTER_PATTERN.matcher(text);
        if (fmMatch.find()) {
            String body = fmMatch.group(2).strip();
            // Simple YAML line parser (no external YAML dependency)
            for (String line : fmMatch.group(1).split("\\n")) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                Matcher m = KV_LINE.matcher(trimmed);
                if (m.find()) {
                    String val = m.group(2).strip();
                    val = stripQuotes(val);
                    meta.put(m.group(1), val);
                }
            }
            if (!meta.containsKey("name")) {
                meta.put("name", fileNameWithoutExt(mdPath));
            }
            meta.putIfAbsent("description", body.length() > 500 ? body.substring(0, 500) : body);
        } else {
            meta.put("name", fileNameWithoutExt(mdPath));
            meta.put("description", text.length() > 500 ? text.substring(0, 500) : text);
        }
        return meta;
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '\'' || first == '"') && first == last) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    private static String fileNameWithoutExt(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /**
     * Discover available skills by scanning disk, filtered to "usable now".
     *
     * @return array of [installedNames set, skills list]
     */
    public static Object[] getAllSkills() {
        Set<String> installedNames = new HashSet<>();
        List<Map<String, Object>> skills = new ArrayList<>();
        try {
            Path skillsDir = getAgentSkillsDir();
            Path builtinDir = getBuiltinSkillsDir();

            Set<String> seen = new HashSet<>();
            for (Object[] entry : new Object[][]{
                    {skillsDir, "local", true},
                    {builtinDir, "builtin", false},
            }) {
                Path childDir = (Path) entry[0];
                String source = (String) entry[1];
                boolean isInstalled = (boolean) entry[2];
                if (childDir == null || !Files.isDirectory(childDir)) {
                    continue;
                }
                try (Stream<Path> stream = Files.list(childDir)) {
                    stream.filter(Files::isDirectory)
                            .filter(p -> !p.getFileName().toString().startsWith("_"))
                            .forEach(child -> {
                                Path mdPath = child.resolve("SKILL.md");
                                if (!Files.isRegularFile(mdPath)) {
                                    return;
                                }
                                Map<String, Object> meta = parseSkillMd(mdPath);
                                if (meta == null) {
                                    return;
                                }
                                Object nameObj = meta.get("name");
                                String name = nameObj != null ? String.valueOf(nameObj) : child.getFileName().toString();
                                if (seen.contains(name)) {
                                    return;
                                }
                                seen.add(name);
                                meta.putIfAbsent("name", child.getFileName().toString());
                                meta.put("installed", isInstalled);
                                meta.putIfAbsent("source", source);
                                meta.putIfAbsent("description", meta.getOrDefault("body", ""));
                                meta.remove("body");
                                skills.add(meta);
                                if (isInstalled) {
                                    installedNames.add(name);
                                }
                            });
                }
            }

            // Only keep installed skills
            skills.removeIf(s -> !Boolean.TRUE.equals(s.get("installed")));

            // Cross-check disabled skills
            Set<String> disabled = loadExecutionDisabledSkills();
            if (!disabled.isEmpty()) {
                skills.removeIf(s -> disabled.contains(String.valueOf(s.get("name"))));
            }

            installedNames.clear();
            for (Map<String, Object> s : skills) {
                if (s.get("name") != null) {
                    installedNames.add(String.valueOf(s.get("name")));
                }
            }
        } catch (Exception e) {
            LOG.warn("[ProactiveEngine] skill list load failed: {}", e.getMessage());
        }
        return new Object[]{installedNames, skills};
    }

    private static Path getAgentSkillsDir() {
        try {
            return com.openjiuwen.swarm.common.Paths.getAgentSkillsDir();
        } catch (Exception e) {
            return null;
        }
    }

    private static Path getBuiltinSkillsDir() {
        // TODO: get_builtin_skills_dir not yet in common.Paths; return null for now
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> loadExecutionDisabledSkills() {
        // TODO: Wire jiuwenswarm.server.runtime.skill.skilldev.load_execution_disabled_skills
        // via SPI once server module implements it. Returns empty set for now.
        return new HashSet<>();
    }

    // ---- LLM helpers ----

    /**
     * Extract the model's text output from a DeepAgent.invoke result.
     */
    @SuppressWarnings("unchecked")
    public static String extractOutputText(Object invokeResult) {
        if (invokeResult == null) {
            return "";
        }
        if (invokeResult instanceof String s) {
            return s;
        }
        if (invokeResult instanceof Map<?, ?> m) {
            Object out = m.get("output");
            if (out instanceof String s) {
                return s;
            }
            if (out instanceof List<?> l) {
                StringBuilder sb = new StringBuilder();
                for (Object o : l) {
                    if (o instanceof String s) {
                        if (sb.length() > 0) {
                            sb.append("\n");
                        }
                        sb.append(s);
                    }
                }
                return sb.toString();
            }
            return "";
        }
        return "";
    }

    private static final Pattern FENCE_PATTERN = Pattern.compile("```(?:json)?\\s*\\n(.*?)\\n```", Pattern.DOTALL);
    private static final Pattern BRACE_PATTERN = Pattern.compile("\\{.*\\}", Pattern.DOTALL);

    /**
     * Extract JSON from an LLM response (fenced or bare).
     */
    public static String extractJsonFromResponse(String text) {
        Matcher fence = FENCE_PATTERN.matcher(text);
        if (fence.find()) {
            return fence.group(1).strip();
        }
        Matcher brace = BRACE_PATTERN.matcher(text);
        if (brace.find()) {
            return brace.group(0).strip();
        }
        return "";
    }

    // ---- Unified analysis ----

    /**
     * Single call via the proactive agent: update profile + decide whether to recommend.
     *
     * @param reportText     fully rendered situation report
     * @param profile        user profile (for cooldown checks)
     * @param skills         candidate skills list
     * @param proactiveAgent the proactive DeepAgent (single-round, no tools)
     * @return analysis result containing the decision (or null if no decision)
     */
    @SuppressWarnings("unchecked")
    public static AnalysisResult analyzeAndDecide(
            String reportText, Object profile,
            List<Map<String, Object>> skills, Object proactiveAgent) {

        String prompt = String.format(ProactivePrompts.UNIFIED_ANALYSIS_PROMPT, reportText);
        String convId = "proactive_analysis_" + System.currentTimeMillis();

        try {
            // TODO: Wire proactive_agent.invoke({"query": prompt, "conversation_id": convId})
            // once SDK agent is available. For now, return empty result.
            LOG.warn("[ProactiveEngine] analyzeAndDecide stubbed: proactiveAgent not yet wired");
            return new AnalysisResult();
        } catch (Exception e) {
            LOG.warn("[ProactiveEngine] LLM analysis failed: {}", e.getMessage());
            return new AnalysisResult();
        }
    }

    /**
     * Trigger the main agent to run one round and generate the recommendation message.
     *
     * @param sessionId       target session ID
     * @param channelId       channel ID (may be null)
     * @param decision        the recommendation decision
     * @param triggerCallback callback that drives processMessageStream (injected by app_agentserver)
     * @param onDelivered     callback fired when the background task actually completes
     * @return {@code true} if the main agent was triggered, {@code false} if busy or failed
     */
    public static boolean triggerMainAgent(
            String sessionId, String channelId,
            RecommendationDecision decision,
            Object triggerCallback, Object onDelivered) {

        // DIRECTIVE_PROMPT uses %s for rec_type, target, reason, target, target, target
        String query = String.format(ProactivePrompts.DIRECTIVE_PROMPT,
                decision.getType(), decision.getTarget(), decision.getReason(),
                decision.getTarget(), decision.getTarget(), decision.getTarget());

        try {
            // TODO: Wire trigger_callback(session_id, channel_id, query, decision, on_delivered=on_delivered)
            LOG.warn("[ProactiveEngine] triggerMainAgent stubbed: triggerCallback not yet wired");
            return false;
        } catch (Exception e) {
            LOG.warn("[ProactiveEngine] trigger_main_agent failed: {}", e.getMessage(), e);
            return false;
        }
    }
}
