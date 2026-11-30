/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory.dreaming;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Dreaming Sweeper: Scan + Compression + LLM Extraction + Promotion (unified pipeline).
 *
 * <p>Translates {@code dreaming/sweeper.py::Sweeper}. The orchestrator calls
 * {@link #runSweep()} on an interval; the sweeper scans session directories for
 * new/updated conversations, compresses them, asks an LLM to extract durable
 * knowledge, and promotes the result to markdown files ({@code DREAMING.md}
 * for agent mode, {@code consolidated_*.md} for code mode).
 *
 * @since 0.2.5
 */
public class Sweeper {

    private static final Logger LOG = LoggerFactory.getLogger(Sweeper.class);

    // ── Constants (parameters not configurable externally) ───────────────
    private static final int MIN_SESSION_ROUNDS = 4;
    private static final int MAX_SESSIONS_PER_SWEEP = 10;
    private static final int MAX_SESSION_AGE_DAYS = 30;
    private static final int MAX_COMPRESS_TOKENS = 30000;
    private static final int MAX_ENTRIES_AGENT = 50;
    private static final int MAX_PROMOTIONS_PER_SESSION = 5;
    private static final int MIN_NEW_SESSIONS = 3;
    private static final int MIN_SESSION_AGE_BYPASS_DAYS = 7;

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    // ── UI text i18n ────────────────────────────────────────────────────
    private static final Map<String, Map<String, String>> UI_TEXT = new HashMap<>();

    static {
        Map<String, String> zh = new HashMap<>();
        zh.put("empty_summary", "(空)");
        zh.put("dreaming_header", "# Dreaming 记忆\n");
        zh.put("truncate_rounds", "[... 前 {keep_from} 轮对话已省略 ...]\n\n");
        zh.put("truncate_hard", "[... 内容过长，已截断 ...]\n\n");
        UI_TEXT.put("zh", zh);

        Map<String, String> en = new HashMap<>();
        en.put("empty_summary", "(None)");
        en.put("dreaming_header", "# Dreaming Memories\n");
        en.put("truncate_rounds", "[... First {keep_from} rounds omitted ...]\n\n");
        en.put("truncate_hard", "[... Content too long, truncated ...]\n\n");
        UI_TEXT.put("en", en);
    }

    private final String sessionsDir;
    private final String outputDir;
    private final String mode;
    private final String language;
    private final Path dreamsDir;
    final Map<String, Map<String, Object>> scannedSessions = new LinkedHashMap<>();

    private final Map<String, String> promptMap = new HashMap<>();
    private final Map<String, String> sysMsgMap = new HashMap<>();

    public Sweeper(String sessionsDir, String outputDir, String mode, String language) {
        this.sessionsDir = sessionsDir;
        this.outputDir = outputDir;
        this.mode = mode != null ? mode : "code";
        this.language = language != null ? language : "zh";
        this.dreamsDir = Path.of(outputDir, ".dreams");

        promptMap.put("code" + "|" + "zh", PROMPT_CODE);
        promptMap.put("code" + "|" + "en", PROMPT_CODE_EN);
        promptMap.put("agent" + "|" + "zh", PROMPT_AGENT);
        promptMap.put("agent" + "|" + "en", PROMPT_AGENT_EN);

        sysMsgMap.put("code" + "|" + "zh", "你是技术经验提取助手。严格输出 JSON 数组。");
        sysMsgMap.put("code" + "|" + "en", "You are a technical knowledge extractor. Output JSON array strictly.");
        sysMsgMap.put("agent" + "|" + "zh", "你是记忆整理助手。严格输出 JSON 数组。");
        sysMsgMap.put("agent" + "|" + "en", "You are a memory organizer. Output JSON array strictly.");
    }

    public Sweeper(String sessionsDir, String outputDir, String mode) {
        this(sessionsDir, outputDir, mode, "zh");
    }

    /** Create directories and load the checkpoint. */
    public void init() {
        try {
            Files.createDirectories(dreamsDir);
            Files.createDirectories(Path.of(outputDir));
        } catch (IOException e) {
            LOG.warn("[Sweeper] init dirs failed: {}", e.getMessage());
        }
        Map<String, Object> cp = loadCheckpoint();
        Object raw = cp.get("scanned_sessions");
        scannedSessions.clear();
        if (raw instanceof List<?> list) {
            for (Object sid : list) {
                scannedSessions.put(String.valueOf(sid), new HashMap<>());
            }
        } else if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> val = e.getValue() instanceof Map<?, ?> v
                        ? castToStringObjMap(v) : new HashMap<>();
                scannedSessions.put(String.valueOf(e.getKey()), val);
            }
        }
    }

    /** Complete pipeline. Called by the orchestrator. */
    public void runSweep() {
        long sweepStart = System.nanoTime();

        // ── Scan + Pre-filter + Compression ──
        List<Map<String, Object>> sessions;
        try {
            sessions = scanNewSessions();
        } catch (Exception e) {
            LOG.warn("[Sweeper] Scan stage failed", e);
            return;
        }
        if (sessions.isEmpty()) {
            LOG.debug("[Sweeper] No eligible session found");
            return;
        }

        // ── LLM Extraction ──
        String existingSummary = loadExistingSummary();
        List<Map<String, Object>> allKnowledge = new ArrayList<>();
        List<String> succeededIds = new ArrayList<>();
        List<String> failedIds = new ArrayList<>();

        for (Map<String, Object> s : sessions) {
            String sid = (String) s.get("session_id");
            try {
                List<Map<String, Object>> items = extractViaLlm(
                        (String) s.get("compressed_text"), existingSummary);
                for (Map<String, Object> item : items) {
                    item.put("source_session_id", sid);
                }
                allKnowledge.addAll(items);
                succeededIds.add(sid);
            } catch (Exception e) {
                LOG.warn("[Sweeper] LLM Extraction for session {} failed", sid, e);
                failedIds.add(sid);
            }
        }

        // ── Promotion ──
        if (!succeededIds.isEmpty()) {
            Path sessionsRoot = Path.of(sessionsDir);
            for (String sid : succeededIds) {
                double historyMtime = getSessionHistoryMtime(sid).orElse(0.0);
                List<Map<String, Object>> events = parseHistory(sessionsRoot.resolve(sid));
                List<int[]> rounds = detectRounds(events);
                Map<String, Object> snap = new HashMap<>();
                snap.put("history_mtime", historyMtime);
                snap.put("round_count", rounds.size());
                scannedSessions.put(sid, snap);
            }
            saveCheckpoint();
        }

        int promoted = 0;
        for (Map<String, Object> k : allKnowledge) {
            try {
                String result = promote(
                        strOr(k.get("title"), ""),
                        strOr(k.get("content"), ""),
                        strOr(k.get("source_session_id"), ""));
                if (result != null) {
                    promoted++;
                }
            } catch (Exception e) {
                LOG.warn("[Sweeper] Promotion failed: {}", k.getOrDefault("title", ""), e);
            }
        }

        double duration = (System.nanoTime() - sweepStart) / 1e9;
        LOG.info("[Sweeper] sweep completed: duration={}s sessions={} llm_succeeded={} llm_failed={} "
                        + "extracted={} promoted={}",
                String.format(Locale.ROOT, "%.1f", duration), sessions.size(),
                succeededIds.size(), failedIds.size(), allKnowledge.size(), promoted);
    }

    // =====================================================================
    // Scan + Compression
    // =====================================================================

    /** Incremental scan session directories; return new/updated sessions with compressed text. */
    public List<Map<String, Object>> scanNewSessions() {
        Path sessionsRoot = Path.of(sessionsDir);
        if (!Files.isDirectory(sessionsRoot)) {
            return List.of();
        }

        // all_ids: directory names not starting with "heartbeat"
        java.util.Set<String> allIds = new java.util.LinkedHashSet<>();
        try (Stream<Path> stream = Files.list(sessionsRoot)) {
            stream.filter(Files::isDirectory)
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (!name.startsWith("heartbeat")) {
                            allIds.add(name);
                        }
                    });
        } catch (IOException e) {
            LOG.warn("[Sweeper] list sessions dir failed: {}", e.getMessage());
            return List.of();
        }

        java.util.Set<String> scannedIds = scannedSessions.keySet();
        java.util.Set<String> brandNew = new java.util.LinkedHashSet<>(allIds);
        brandNew.removeAll(scannedIds);
        java.util.Set<String> newIds = new java.util.LinkedHashSet<>(brandNew);

        for (String sid : allIds) {
            if (!scannedIds.contains(sid)) {
                continue;
            }
            java.util.OptionalDouble mtimeOpt = getSessionHistoryMtime(sid);
            if (!mtimeOpt.isPresent()) {
                continue;
            }
            double currentMtime = mtimeOpt.getAsDouble();
            if (currentMtime <= 0) {
                continue;
            }
            Map<String, Object> snapshot = scannedSessions.get(sid);
            double prevMtime = snapshot instanceof Map ? numOr(snapshot.get("history_mtime"), 0.0) : 0.0;
            if (currentMtime <= prevMtime) {
                continue;
            }
            newIds.add(sid);
        }

        if (newIds.size() < MIN_NEW_SESSIONS) {
            double ageBypass = MIN_SESSION_AGE_BYPASS_DAYS * 86400.0;
            boolean hasOld = false;
            for (String sid : newIds) {
                Path dir = sessionsRoot.resolve(sid);
                if (Files.exists(dir)) {
                    try {
                        double mtime = Files.getLastModifiedTime(dir).toInstant().getEpochSecond();
                        if (Instant.now().getEpochSecond() - mtime > ageBypass) {
                            hasOld = true;
                            break;
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
            if (!hasOld) {
                LOG.info("[Sweeper] {} new sessions < {} and no expired sessions, skipping",
                        newIds.size(), MIN_NEW_SESSIONS);
                return List.of();
            }
        }

        List<Map<String, Object>> results = new ArrayList<>();
        long now = Instant.now().getEpochSecond();
        double maxAge = MAX_SESSION_AGE_DAYS * 86400.0;

        List<String> sorted = new ArrayList<>(newIds);
        sorted.sort(null);

        for (String sessionId : sorted) {
            Path sessionDir = sessionsRoot.resolve(sessionId);
            double mtime;
            try {
                mtime = Files.getLastModifiedTime(sessionDir).toInstant().getEpochSecond();
            } catch (IOException e) {
                continue;
            }
            if (now - mtime > maxAge) {
                scannedSessions.put(sessionId, new HashMap<>());
                continue;
            }

            boolean isIncremental = scannedSessions.containsKey(sessionId)
                    && !scannedSessions.get(sessionId).isEmpty();

            if (!matchSessionMode(sessionId)) {
                continue;
            }

            try {
                List<Map<String, Object>> events = parseHistory(sessionDir);
                if (events.isEmpty()) {
                    continue;
                }
                List<int[]> rounds = detectRounds(events);
                String compressed;
                if (isIncremental) {
                    int lastCount = intOr(scannedSessions.get(sessionId).get("round_count"), 0);
                    int newRounds = rounds.size() - lastCount;
                    if (newRounds <= 0) {
                        continue;
                    }
                    if (newRounds < MIN_SESSION_ROUNDS) {
                        continue;
                    }
                    int startIdx = rounds.get(lastCount)[0];
                    List<Map<String, Object>> incremental = events.subList(startIdx, events.size());
                    compressed = compress(incremental, 0);
                } else {
                    if (rounds.size() < MIN_SESSION_ROUNDS) {
                        continue;
                    }
                    compressed = compress(events, 0);
                }
                if (compressed == null || compressed.isBlank()) {
                    continue;
                }
                Map<String, Object> entry = new HashMap<>();
                entry.put("session_id", sessionId);
                entry.put("compressed_text", compressed);
                results.add(entry);
                if (results.size() >= MAX_SESSIONS_PER_SWEEP) {
                    break;
                }
            } catch (Exception e) {
                LOG.warn("[Sweeper] Scan session {} failed: {}", sessionId, e.getMessage());
            }
        }
        return results;
    }

    private boolean matchSessionMode(String sessionId) {
        Path metaPath = Path.of(sessionsDir, sessionId, "metadata.json");
        try {
            String text = Files.readString(metaPath, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            String sessionMode = strOr(data.get("mode"), "").strip();
            return !sessionMode.isEmpty() && sessionMode.startsWith(this.mode);
        } catch (Exception e) {
            return false;
        }
    }

    java.util.OptionalDouble getSessionHistoryMtime(String sessionId) {
        Path sessionDir = Path.of(sessionsDir, sessionId);
        Path jsonl = sessionDir.resolve("history.jsonl");
        Path json = sessionDir.resolve("history.json");
        Path historyPath = Files.exists(jsonl) ? jsonl : json;
        if (!Files.exists(historyPath)) {
            return java.util.OptionalDouble.empty();
        }
        try {
            return java.util.OptionalDouble.of(
                    Files.getLastModifiedTime(historyPath).toInstant().getEpochSecond());
        } catch (IOException e) {
            return java.util.OptionalDouble.empty();
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> parseHistory(Path sessionDir) {
        Path jsonl = sessionDir.resolve("history.jsonl");
        Path json = sessionDir.resolve("history.json");
        List<Map<String, Object>> data;
        try {
            if (Files.exists(jsonl)) {
                data = readHistoryJsonl(jsonl);
            } else {
                String text = Files.readString(json, StandardCharsets.UTF_8);
                List<Map<String, Object>> parsed = Json.parseList(text);
                data = parsed;
            }
        } catch (Exception e) {
            return List.of();
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map<String, Object> e : data) {
            if (shouldKeep(e)) {
                kept.add(e);
            }
        }
        return kept;
    }

    private static boolean shouldKeep(Map<String, Object> e) {
        String role = strOr(e.get("role"), "");
        if ("user".equals(role)) {
            return true;
        }
        String eventType = strOr(e.get("event_type"), "");
        if ("chat.final".equals(eventType)) {
            return true;
        }
        return "assistant".equals(role) && !e.containsKey("event_type");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> readHistoryJsonl(Path path) {
        List<Map<String, Object>> records = new ArrayList<>();
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            // JSONL: split on \n only (NOT splitlines — see Python comment re U+2028)
            int lineno = 0;
            for (String rawLine : text.split("\n")) {
                lineno++;
                String line = rawLine.replaceFirst("\\r$", "").strip();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    Map<String, Object> item = Json.parseMap(line);
                    records.add(item);
                } catch (Exception e) {
                    LOG.warn("[session] read history.jsonl line {} failed, skipped: {}", lineno, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("[session] read history.jsonl failed: {}", e.getMessage());
            return List.of();
        }
        return records;
    }

    static List<int[]> detectRounds(List<Map<String, Object>> events) {
        int currentUser = -1;
        List<int[]> pairs = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            Map<String, Object> e = events.get(i);
            String role = strOr(e.get("role"), "");
            if ("user".equals(role)) {
                currentUser = i;
            } else if ("assistant".equals(role) && currentUser != -1) {
                pairs.add(new int[]{currentUser, i});
                currentUser = -1;
            }
        }
        return pairs;
    }

    String compress(List<Map<String, Object>> events, int depth) {
        int maxRecurse = 5;
        boolean isCode = (this.mode != null) && this.mode.startsWith("code");

        List<String> parts = new ArrayList<>();
        for (Map<String, Object> e : events) {
            String role = strOr(e.get("role"), "");
            String content = String.valueOf(e.getOrDefault("content", ""));
            if ("user".equals(role)) {
                parts.add("[User]: " + truncate(content, 2000));
            } else if (!isCode && "assistant".equals(role) && !content.isBlank()) {
                parts.add("[Assistant]: " + truncate(content, 3000));
            }
        }
        String result = String.join("\n\n", parts);

        int estTokens = result.length() / 2;
        if (estTokens > MAX_COMPRESS_TOKENS) {
            if (depth < maxRecurse) {
                List<int[]> rounds = detectRounds(events);
                if (rounds.size() > 2) {
                    int keepFrom = rounds.size() / 3;
                    List<Map<String, Object>> trimmed = events.subList(rounds.get(keepFrom)[0], events.size());
                    String prefix = uiText("truncate_rounds").replace("{keep_from}", String.valueOf(keepFrom));
                    return prefix + compress(trimmed, depth + 1);
                }
            }
            int maxChars = MAX_COMPRESS_TOKENS * 2;
            String suffix = result.substring(Math.max(0, result.length() - maxChars));
            result = uiText("truncate_hard") + suffix;
        }
        return result;
    }

    // =====================================================================
    // LLM Extraction
    // =====================================================================

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> extractViaLlm(String compressedText, String existingSummary) {
        List<Map<String, Object>> entries = Config.getDefaultModels(null);
        if (entries == null || entries.isEmpty()) {
            LOG.warn("[Sweeper] No default models configured");
            return List.of();
        }

        Map<String, Object> entry = entries.get(0);
        Map<String, Object> mcc = entry.get("model_client_config") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new HashMap<>();

        ModelClientConfig.Builder mccBuilder = ModelClientConfig.builder();
        if (mcc.get("client_provider") instanceof String s) mccBuilder.clientProvider(s);
        if (mcc.get("api_key") instanceof String s) mccBuilder.apiKey(s);
        if (mcc.get("api_base") instanceof String s) mccBuilder.apiBase(s);
        Object verifySsl = mcc.get("verify_ssl");
        if (verifySsl instanceof Boolean b) mccBuilder.verifySsl(b);
        Object timeout = mcc.get("timeout");
        if (timeout instanceof Number n) mccBuilder.timeout(n.doubleValue());

        String modelName = strOr(mcc.get("model_name"), "");
        ModelRequestConfig mrc = ModelRequestConfig.builder()
                .modelName(modelName)
                .temperature(0.3)
                .build();

        Model model;
        try {
            model = new Model(mccBuilder.build(), mrc);
        } catch (Exception e) {
            LOG.warn("[Sweeper] model construction failed: {}", e.getMessage());
            return List.of();
        }

        String key = this.mode + "|" + this.language;
        String promptTemplate = promptMap.getOrDefault(key, PROMPT_CODE);
        String prompt = promptTemplate
                .replace("{existing_knowledge}", existingSummary)
                .replace("{compressed_session}", compressedText)
                .replace("{max_items}", String.valueOf(MAX_PROMOTIONS_PER_SESSION));
        String sysMsg = sysMsgMap.getOrDefault(key, sysMsgMap.get("code|zh"));

        try {
            List<BaseMessage> messages = List.of(
                    new SystemMessage(sysMsg),
                    new UserMessage(prompt));
            AssistantMessage resp = model.invoke(messages, null, 0.3f, null, null, null, null, null, null, null);
            String content = extractContentStr(resp.getContent());

            // Extract JSON from ```json ... ``` fence, or ``` ... ``` fence, or raw
            Matcher m = Pattern.compile("```json\\s*\\n?(.*?)\\n?```", Pattern.DOTALL).matcher(content);
            String jsonStr;
            if (m.find()) {
                jsonStr = m.group(1);
            } else {
                Matcher m2 = Pattern.compile("```\\s*\\n?(.*?)\\n?```", Pattern.DOTALL).matcher(content);
                jsonStr = m2.find() ? m2.group(1) : content;
            }
            List<Map<String, Object>> parsed = Json.parseList(jsonStr.strip());
            return parsed;
        } catch (Exception e) {
            LOG.warn("[Sweeper] LLM call failed: {}", e.getMessage());
            return List.of();
        }
    }

    static String extractContentStr(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof String s) {
                    parts.add(s);
                } else if (item instanceof Map<?, ?> map) {
                    parts.add(strOr(map.get("text"), ""));
                }
            }
            return String.join("\n", parts);
        }
        return String.valueOf(content);
    }

    String loadExistingSummary() {
        String emptyLabel = uiText("empty_summary");
        Path output = Path.of(outputDir);
        if (!Files.exists(output)) {
            return emptyLabel;
        }

        if ("agent".equals(this.mode)) {
            Path dreamingPath = output.resolve("DREAMING.md");
            if (!Files.exists(dreamingPath)) {
                return emptyLabel;
            }
            try {
                String text = Files.readString(dreamingPath, StandardCharsets.UTF_8);
                List<String> titles = new ArrayList<>();
                Matcher m = Pattern.compile("^## (.+)$", Pattern.MULTILINE).matcher(text);
                while (m.find()) {
                    titles.add(m.group(1));
                }
                return titles.isEmpty() ? emptyLabel
                        : titles.stream().map(t -> "- " + t).reduce((a, b) -> a + "\n" + b).orElse(emptyLabel);
            } catch (Exception e) {
                return emptyLabel;
            }
        }

        List<String> lines = new ArrayList<>();
        try (Stream<Path> stream = Files.list(output)) {
            stream.filter(p -> p.getFileName().toString().startsWith("consolidated_"))
                    .filter(p -> p.toString().endsWith(".md"))
                    .sorted()
                    .forEach(f -> {
                        try {
                            String text = Files.readString(f, StandardCharsets.UTF_8);
                            Matcher m = Pattern.compile("^name:\\s*(.+)$", Pattern.MULTILINE).matcher(text);
                            if (m.find()) {
                                lines.add("- " + m.group(1).strip());
                            } else {
                                lines.add("- " + stripExt(f.getFileName().toString()));
                            }
                        } catch (Exception e) {
                            LOG.warn("[dreaming] failed to read consolidated file {}: {}", f, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            LOG.warn("[dreaming] list output dir failed: {}", e.getMessage());
        }
        return lines.isEmpty() ? emptyLabel : String.join("\n", lines);
    }

    // =====================================================================
    // Promotion
    // =====================================================================

    String promote(String title, String content, String sessionId) {
        if (title == null || title.isEmpty() || content == null || content.isEmpty()) {
            return null;
        }
        if ("agent".equals(this.mode)) {
            return promoteAgent(title, content, sessionId);
        }
        return promoteCode(title, content, sessionId);
    }

    String promoteAgent(String title, String content, String sessionId) {
        Path dreamingPath = Path.of(outputDir, "DREAMING.md");
        String header = uiText("dreaming_header");

        String existing;
        if (Files.exists(dreamingPath)) {
            try {
                existing = Files.readString(dreamingPath, StandardCharsets.UTF_8);
            } catch (IOException e) {
                existing = header;
            }
        } else {
            existing = header;
        }

        List<Map<String, String>> entries = parseDreamingEntries(existing);
        for (Map<String, String> e : entries) {
            if (title.equals(e.get("title"))) {
                return null;
            }
        }

        String today = TS_FMT.format(Instant.now());
        Map<String, String> entry = new HashMap<>();
        entry.put("title", title);
        entry.put("source", "_source: " + sessionId + " | " + today + "_");
        entry.put("content", content);
        entries.add(entry);

        if (entries.size() > MAX_ENTRIES_AGENT) {
            entries = new ArrayList<>(entries.subList(entries.size() - MAX_ENTRIES_AGENT, entries.size()));
        }

        List<String> parts = new ArrayList<>();
        parts.add(header);
        for (Map<String, String> e : entries) {
            parts.add("\n## " + e.get("title"));
            if (e.get("source") != null && !e.get("source").isEmpty()) {
                parts.add(e.get("source"));
            }
            parts.add("\n" + e.get("content") + "\n");
        }
        try {
            Files.writeString(dreamingPath, String.join("\n", parts), StandardCharsets.UTF_8);
            return dreamingPath.toString();
        } catch (IOException e) {
            LOG.warn("[Sweeper] write DREAMING.md failed: {}", e.getMessage());
            return null;
        }
    }

    static List<Map<String, String>> parseDreamingEntries(String text) {
        List<Map<String, String>> entries = new ArrayList<>();
        // Split on lines starting with "## " and skip the first empty segment
        String[] segments = text.split("(?m)^## ");
        for (int i = 1; i < segments.length; i++) {
            String part = segments[i].strip();
            String[] lines = part.split("\\r?\\n", -1);
            if (lines.length == 0 || lines[0].isEmpty()) {
                continue;
            }
            String title = lines[0].strip();
            String source = "";
            List<String> contentLines = new ArrayList<>();
            for (int j = 1; j < lines.length; j++) {
                String line = lines[j];
                if (line.startsWith("_source:") && line.endsWith("_")) {
                    source = line;
                } else {
                    contentLines.add(line);
                }
            }
            Map<String, String> entry = new HashMap<>();
            entry.put("title", title);
            entry.put("source", source);
            entry.put("content", String.join("\n", contentLines).strip());
            entries.add(entry);
        }
        return entries;
    }

    String promoteCode(String title, String content, String sessionId) {
        String contentHash = sha256(content).substring(0, 12);
        String filename = "consolidated_" + contentHash + ".md";
        Path outputPath = Path.of(outputDir, filename);
        if (Files.exists(outputPath)) {
            return null;
        }
        String today = TS_FMT.format(Instant.now());
        String body = "---\n"
                + "name: " + title + "\n"
                + "source_session: " + sessionId + "\n"
                + "created_at: " + today + "\n"
                + "---\n\n"
                + content + "\n";
        try {
            Files.writeString(outputPath, body, StandardCharsets.UTF_8);
            return outputPath.toString();
        } catch (IOException e) {
            LOG.warn("[Sweeper] write consolidated file failed: {}", e.getMessage());
            return null;
        }
    }

    // =====================================================================
    // checkpoint
    // =====================================================================

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadCheckpoint() {
        Path path = dreamsDir.resolve("ingestion-checkpoint.json");
        try {
            if (Files.exists(path)) {
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                if (!raw.isBlank()) {
                    Map<String, Object> data = Json.parseMap(raw);
                    return data;
                }
            }
        } catch (Exception e) {
            LOG.warn("[dreaming] failed to load checkpoint {}: {}", path, e.getMessage());
        }
        return new HashMap<>();
    }

    void saveCheckpoint() {
        Path path = dreamsDir.resolve("ingestion-checkpoint.json");
        try {
            Files.createDirectories(dreamsDir);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("scanned_sessions", scannedSessions);
            data.put("last_scan_ts", TS_FMT.format(Instant.now()));
            Files.writeString(path, Json.stringifyPretty(data), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("[Sweeper] checkpoint save failed: {}", e.getMessage());
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    private String uiText(String key) {
        return UI_TEXT.getOrDefault(this.language, UI_TEXT.get("zh")).get(key);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String stripExt(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String strOr(Object o, String def) {
        if (o == null) return def;
        if (o instanceof String s) return s.isEmpty() ? def : s;
        return String.valueOf(o);
    }

    private static double numOr(Object o, double def) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    private static int intOr(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castToStringObjMap(Map<?, ?> m) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    // =====================================================================
    // LLM Prompt Templates (verbatim from sweeper.py)
    // =====================================================================

    static final String PROMPT_CODE = """
            你是技术经验提取助手。下面是开发者与 AI 编程助手的对话（已压缩）。

            目标：提取**只有亲历这次任务才能得到**的经验、踩坑、结论，帮用户在未来类似任务中少走弯路。
            绝大多数对话沉淀不了知识，输出 [] 是常态，不要凑数。

            ## 值得提取（必须带"为什么/教训"，不是平铺事实）

            - 踩坑根因：症状 X，常规思路 W 为何不通，真正根因 Y，解法 Z
            - 被验证的非显而易见行为：API / 库 / 工具在边界情况下与文档或直觉不符的实际表现
            - 设计决策的"为什么"：在哪些约束下选 A 不选 B，放弃 B 的代价
            - 项目隐含约定：跨模块契约、不可违反的不变量、grep 难发现的命名 / 结构规则
            - 环境 / 部署 / 工具链的坑：版本组合、平台差异、CI 行为
            - 被否决的方案及原因

            ## 严禁提取

            - AI 助手自身运行机制：内置工具行为、系统提示规则、记忆 / 钩子 / 技能等内部机制
            - 通用编程常识：入门资料里都有的内容
            - 对话流水账：做了什么的过程描述，而非沉淀出的结论
            - 静态可查事实：grep / 看代码立即可得的信息
            - 一次性任务状态：PR 编号、当前进度、临时调试目标
            - 已在下方"已有知识库"中记录过的

            ## 自检三问（每条候选都过一遍）

            1. 一周后做类似任务，没这条会怎样？看代码 / 查文档能想起的 → 丢弃
            2. 这是关于用户的代码 / 项目 / 领域，还是关于 AI 助手的工具 / 机制？后者一律丢弃
            3. 能否写成"因为 X 所以 Y / 不要 Z"或"X 出过问题，根因是 Y"？只能写成平铺事实 → 丢弃

            ## 已有知识库

            {existing_knowledge}

            ## 对话记录

            注：仅含用户提问和助手最终回复，无工具调用细节。无法判断时宁可不提取。

            {compressed_session}

            ## 输出

            JSON 数组。**绝大多数情况输出 []**。最多 {max_items} 条。

            ```json
            [
              {
                "title": "简洁标题（10-30 字，点明经验 / 教训）",
                "content": "背景 + 现象 + 根因 / 为什么 + 结论 / 做法，含具体示例，脱离对话上下文可独立阅读"
              }
            ]
            ```

            """;

    static final String PROMPT_AGENT = """
            你是一个记忆整理助手。下面是一个用户与 AI 助手的对话记录（已压缩）。

            请从中提取值得长期记住的信息。每条记忆应当脱离原始对话语境后仍然可读、可用。

            ## 提取标准

            值得提取的：
            - 用户明确表达的偏好（回复风格、语言习惯、关注重点等）
            - 用户的个人背景信息（职业、技术栈、所在团队/公司、角色等）
            - 用户提到的重要事实（项目名称、截止日期、关键人物等）
            - 用户关心的领域知识或专业话题
            - 用户纠正助手的地方（说明助手之前的认知有误）
            - 反复出现的交互模式

            不值得提取的：
            - 一次性的事务请求
            - 对话中的寒暄、确认、感谢
            - 已在下方"已有记忆"中记录过的内容

            ## 已有记忆

            {existing_knowledge}

            ## 对话记录

            {compressed_session}

            ## 输出格式

            输出 JSON 数组，每个元素是一条独立记忆。无值得提取的信息则输出 []。最多 {max_items} 条。

            ```json
            [
              {
                "title": "简洁的标题（10-30字）",
                "content": "完整的记忆描述，用陈述句描述事实，脱离对话上下文后可独立阅读"
              }
            ]
            ```

            要求：每条记忆独立成篇，宁缺毋滥。
            """;

    static final String PROMPT_CODE_EN = """
            You are a technical experience extraction assistant. Below is a compressed conversation between a developer and an AI coding assistant.

            Goal: Extract experiences, pitfalls, and conclusions that can **only be gained by personally going through this task**, helping the user avoid detours in similar future tasks.
            Most conversations yield no extractable knowledge — outputting [] is normal, don't force entries.

            ## Worth Extracting (must include "why/lesson learned", not just plain facts)

            - Pitfall root causes: symptom X, why the obvious approach W didn't work, actual root cause Y, solution Z
            - Verified non-obvious behaviors: actual behavior of API/library/tool in edge cases that contradicts docs or intuition
            - Design decision rationale: why choose A over B under what constraints, what is sacrificed by not choosing B
            - Project implicit conventions: cross-module contracts, inviolable invariants, naming/structure rules hard to find via grep
            - Environment/deployment/toolchain pitfalls: version combinations, platform differences, CI behaviors
            - Rejected approaches and reasons

            ## Strictly Forbidden

            - AI assistant's own operating mechanisms: built-in tool behaviors, system prompt rules, internal mechanisms like memory/hooks/skills
            - General programming common sense: content readily available in introductory materials
            - Conversation logs: process descriptions of what was done, rather than distilled conclusions
            - Statically searchable facts: information immediately obtainable by grep/reading code
            - One-time task state: PR numbers, current progress, temporary debugging goals
            - Content already recorded in the "Existing Knowledge Base" below

            ## Self-check Three Questions (run each candidate through)

            1. A week from now doing a similar task, what if this entry were missing? If you could figure it out from code/docs → discard
            2. Is this about the user's code/project/domain, or about the AI assistant's tools/mechanisms? The latter → always discard
            3. Can you phrase it as "Because X, therefore Y / Don't do Z" or "X caused problems, root cause was Y"? If it can only be plain facts → discard

            ## Existing Knowledge Base

            {existing_knowledge}

            ## Conversation Log

            Note: Contains only user questions and assistant final responses, no tool call details. When in doubt, don't extract.

            {compressed_session}

            ## Output

            JSON array. **Most cases output []**. Max {max_items} entries.

            ```json
            [
              {
                "title": "Concise title (10-30 chars, highlighting experience/lesson)",
                "content": "Background + phenomenon + root cause / why + conclusion / approach, with concrete examples, readable independently from conversation context"
              }
            ]
            ```

            """;

    static final String PROMPT_AGENT_EN = """
            You are a memory organization assistant. Below is a compressed conversation between a user and an AI assistant.

            Please extract information worth remembering long-term. Each memory entry should be readable and usable independently from the original conversation context.

            ## Extraction Criteria

            Worth extracting:
            - User's explicitly expressed preferences (response style, language habits, focus areas, etc.)
            - User's personal background information (profession, tech stack, team/company, role, etc.)
            - Important facts mentioned by the user (project names, deadlines, key people, etc.)
            - Domain knowledge or professional topics the user cares about
            - Places where the user corrected the assistant (indicating the assistant's previous understanding was wrong)
            - Recurring interaction patterns

            Not worth extracting:
            - One-time transactional requests
            - Small talk, acknowledgments, thanks in conversation
            - Content already recorded in "Existing Memories" below

            ## Existing Memories

            {existing_knowledge}

            ## Conversation Log

            {compressed_session}

            ## Output Format

            Output a JSON array, each element is an independent memory entry. Output [] if nothing worth extracting. Max {max_items} entries.

            ```json
            [
              {
                "title": "Concise title (10-30 characters)",
                "content": "Complete memory description in declarative sentences, describing facts, readable independently from conversation context"
              }
            ]
            ```

            Requirements: Each memory entry is self-contained. Better to have nothing than to force entries.
            """;
}
