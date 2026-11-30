/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Generic Agent/Code debug trace logger.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/stream_logger.py}.
 * Aggregates token-streamed model output, categorises tool calls and
 * results, writes human-readable timestamped text records, and never
 * lets logging break the run (best-effort throughout).
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Per-request writer opened in append mode; construction
 *       failures set {@code _disabled} so all subsequent public
 *       methods are no-ops.</li>
 *   <li>Chunk classification mirrors the Python {@code _classify}
 *       table; the categories (text, reasoning, tool_call, tool_result,
 *       tool_update, context_usage, controller_output, message, todo,
 *       other) and their log levels are pinned.</li>
 *   <li>Secret-key masking reuses
 *       {@link SensitiveDataFilter#sanitizeValue(Object)} for the
 *       recursive key-aware mask; the file-write path additionally
 *       calls {@link SensitiveDataFilter#sanitize(String)} for
 *       value-pattern sanitization (Bearer tokens, etc.).</li>
 *   <li>Subagent dispatch helpers (begin/feed/end) live in
 *       {@link DebugTraceSubagentBridge}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class DebugStreamLogger {

    private static final Logger LOG = LoggerFactory.getLogger(DebugStreamLogger.class);

    // ── chunk type vocabulary (mirrors interface_deep in-loop switch) ──
    public static final String CHUNK_LLM_OUTPUT = "llm_output";
    public static final String CHUNK_LLM_REASONING = "llm_reasoning";
    public static final String CHUNK_LLM_USAGE = "llm_usage";
    public static final String CHUNK_ANSWER = "answer";
    public static final String CHUNK_TOOL_CALL = "tool_call";
    public static final String CHUNK_TOOL_UPDATE = "tool_update";
    public static final String CHUNK_TOOL_RESULT = "tool_result";

    private static final List<String> ACCUMULATING_TYPES =
            List.of(CHUNK_LLM_OUTPUT, CHUNK_LLM_REASONING);

    private static final Map<String, String> CATEGORY_LEVEL = new LinkedHashMap<>();
    static {
        CATEGORY_LEVEL.put("text", "INFO");
        CATEGORY_LEVEL.put("reasoning", "DEBUG");
        CATEGORY_LEVEL.put("tool_call", "DEBUG");
        CATEGORY_LEVEL.put("tool_result", "DEBUG");
        CATEGORY_LEVEL.put("tool_update", "DEBUG");
        CATEGORY_LEVEL.put("context_usage", "DEBUG");
        CATEGORY_LEVEL.put("interaction", "WARN");
        CATEGORY_LEVEL.put("controller_output", "WARN");
        CATEGORY_LEVEL.put("message", "INFO");
        CATEGORY_LEVEL.put("todo", "INFO");
        CATEGORY_LEVEL.put("other", "INFO");
    }

    // secret-like dict keys whose values are masked even without full redaction.
    // Tokenised on non-alphanumerics so token COUNTS (tokens_used, total_tokens)
    // are NOT mistaken for secrets, while genuine secret names
    // (access_token, api_key, password ...) still match.
    private static final List<String> SECRET_TOKENS = List.of(
            "token", "password", "passwd", "pwd", "secret", "apikey",
            "authorization", "authorisation", "cookie");

    private static final Pattern KEY_TOKEN_SPLIT = Pattern.compile("[^a-z0-9]+");
    private static final String UNKNOWN = "<unknown>";

    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final String mode;
    private final String sessionId;
    private final String requestId;
    private final Integer roundId;
    private final DebugTraceSettings settings;
    private final Path filePath;

    private BufferedWriter writer;
    private boolean disabled;
    private boolean started;
    private boolean ended;
    private long startMonotonicNanos = -1L;
    private long chunkCount;

    private RunAccumulator currentRun;

    public DebugStreamLogger(Path filePath,
                             String mode,
                             String sessionId,
                             String requestId,
                             Integer roundId,
                             DebugTraceSettings settings) {
        this.mode = mode == null ? "" : mode;
        this.sessionId = sessionId == null ? "" : sessionId;
        this.requestId = requestId;
        this.roundId = roundId;
        this.settings = settings;
        this.filePath = filePath;

        try {
            if (filePath != null && filePath.getParent() != null) {
                Files.createDirectories(filePath.getParent());
            }
            this.writer = Files.newBufferedWriter(
                    filePath,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException exc) {
            LOG.warn("[DebugTrace] disabled for session={} mode={}: open failed: {}",
                    this.sessionId, this.mode, exc.toString());
            this.disabled = true;
        }
    }

    // ── public API ─────────────────────────────────────────────────────

    public void startRun(String inputText, String otelTraceId, String otelSpanId) {
        if (disabled || started) {
            return;
        }
        started = true;
        startMonotonicNanos = System.nanoTime();
        try {
            List<String> lines = new ArrayList<>();
            lines.add("========== run start ==========");
            lines.add("timestamp=" + nowTs());
            lines.add("mode=" + (mode.isEmpty() ? UNKNOWN : mode));
            lines.add("session_id=" + (sessionId.isEmpty() ? UNKNOWN : sessionId));
            lines.add("request_id=" + (requestId == null ? UNKNOWN : requestId));
            if (roundId != null) {
                lines.add("round_id=" + roundId);
            }
            lines.add("otel_trace_id=" + (otelTraceId == null ? "" : otelTraceId));
            lines.add("otel_span_id=" + (otelSpanId == null ? "" : otelSpanId));
            String preview = truncate(inputText, settings.genericPayloadMaxChars());
            lines.add("input=" + preview);
            writeRaw(String.join("\n", lines));
        } catch (RuntimeException exc) {
            safeWarn("start_run error: " + exc);
        }
    }

    public boolean capturesSubagentFlow() {
        return !disabled && settings.includeSubagentFlow();
    }

    public void feed(Object chunk) {
        feedSafe(chunk, "main");
    }

    public void feedSubagent(String source, Object chunk) {
        if (disabled || !settings.includeSubagentFlow()) {
            return;
        }
        feedSafe(chunk, source);
    }

    public void beginSubagent(String source, String prompt) {
        if (disabled) {
            return;
        }
        try {
            flushRun();
            writeRaw(String.join("\n", List.of(
                    "========== subagent start ==========",
                    "timestamp=" + nowTs(),
                    "source=" + source,
                    "prompt=" + truncate(prompt == null ? "" : prompt,
                            settings.genericPayloadMaxChars()))));
        } catch (RuntimeException exc) {
            safeWarn("begin_subagent error: " + exc);
        }
    }

    public void endSubagent(String source, String status) {
        if (disabled) {
            return;
        }
        try {
            flushRun();
            writeRaw("========== subagent end ==========\n"
                    + "timestamp=" + nowTs() + "\nsource=" + source + "\nstatus=" + status);
        } catch (RuntimeException exc) {
            safeWarn("end_subagent error: " + exc);
        }
    }

    private void feedSafe(Object chunk, String source) {
        if (disabled) {
            return;
        }
        try {
            feedChunk(chunk, source);
        } catch (RuntimeException exc) {
            safeWarn("feed error: " + exc);
        }
    }

    public void endRun(String status, Throwable error, String errorType, String errorMessage) {
        if (disabled || ended) {
            return;
        }
        ended = true;
        try {
            flushRun();
            long elapsed = startMonotonicNanos < 0L
                    ? 0L
                    : (System.nanoTime() - startMonotonicNanos) / 1_000_000L;
            List<String> lines = new ArrayList<>();
            lines.add("========== run end ==========");
            lines.add("timestamp=" + nowTs());
            lines.add("status=" + status);
            lines.add("elapsed_ms=" + elapsed);
            lines.add("chunks=" + chunkCount);
            if (error != null) {
                lines.add("error_type=" + error.getClass().getSimpleName());
                lines.add("error=" + error);
            } else if (errorType != null || errorMessage != null) {
                if (errorType != null) {
                    lines.add("error_type=" + errorType);
                }
                if (errorMessage != null) {
                    lines.add("error=" + errorMessage);
                }
            }
            writeRaw(String.join("\n", lines));
        } catch (RuntimeException exc) {
            safeWarn("end_run error: " + exc);
        }
    }

    public void flush() {
        if (disabled) {
            return;
        }
        try {
            flushRun();
            if (writer != null) {
                writer.flush();
            }
        } catch (RuntimeException | IOException exc) {
            LOG.debug("[DebugTrace] flush error: {}", exc.toString());
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException exc) {
                    LOG.debug("[DebugTrace] close error: {}", exc.toString());
                }
                writer = null;
            }
        }
    }

    public Path getFilePath() {
        return filePath;
    }

    // ── internals ──────────────────────────────────────────────────────

    private void feedChunk(Object chunk, String source) {
        chunkCount++;
        Unpacked unpacked = unpack(chunk);
        String ctype = unpacked.type;
        Object payload = unpacked.payload;
        if (ctype == null) {
            // Dict / untyped chunk: record as 'other' for visibility.
            flushRun();
            emit("other", source, truncate(safeStr(chunk), settings.genericPayloadMaxChars()));
            return;
        }
        String category = classify(ctype, payload);
        RunAccumulator run = currentRun;
        // `answer` duplicates already-streamed llm_output — drop if seen.
        if (CHUNK_ANSWER.equals(ctype) && run != null && run.llmOutputSeen) {
            return;
        }
        if (ACCUMULATING_TYPES.contains(ctype)) {
            if (CHUNK_LLM_OUTPUT.equals(ctype) && !settings.includeModelOutput()) {
                return;
            }
            if (CHUNK_LLM_REASONING.equals(ctype) && !settings.includeReasoning()) {
                return;
            }
            String content = extractContent(payload);
            if (content.isEmpty()) {
                return;
            }
            // Flush if the pending run is for a different category OR source.
            if (run != null && (!run.category.equals(category) || !run.source.equals(source))) {
                flushRun();
                run = currentRun;
            }
            if (run == null) {
                run = new RunAccumulator(category, source);
                currentRun = run;
            }
            run.buf.add(content);
            if (CHUNK_LLM_OUTPUT.equals(ctype)) {
                run.llmOutputSeen = true;
            }
            return;
        }
        // Discrete chunk: flush pending text, then emit a summary now.
        flushRun();
        String summary = discreteSummary(ctype, category, payload);
        if (summary != null && !summary.isEmpty()) {
            emit(category, source, summary);
        }
    }

    private Unpacked unpack(Object chunk) {
        if (chunk == null) {
            return new Unpacked(null, null);
        }
        Object ctype = invokeGetter(chunk, "getType");
        Object payload = invokeGetter(chunk, "getPayload");
        if (ctype == null && chunk instanceof Map<?, ?> m) {
            ctype = m.get("type");
            if (ctype == null) {
                ctype = m.get("event_type");
            }
            payload = m.get("payload");
            if (payload == null) {
                payload = m.get("data");
            }
            if (payload == null) {
                payload = m;
            }
        }
        return new Unpacked(ctype == null ? null : String.valueOf(ctype), payload);
    }

    private String discreteSummary(String ctype, String category, Object payload) {
        DebugTraceSettings s = settings;
        switch (category) {
            case "tool_call":
                return toolCallSummary(payload, s.toolArgsMaxChars());
            case "tool_result":
                return toolResultSummary(payload, s.toolResultMaxChars());
            case "tool_update":
                return toolUpdateSummary(payload, s.toolArgsMaxChars());
            case "context_usage":
                return usageSummary(payload);
            default:
                String content = extractContent(payload);
                if (!content.isEmpty()) {
                    return truncate(content, s.genericPayloadMaxChars());
                }
                return truncate(safeStr(maskSecrets(asDict(payload))), s.genericPayloadMaxChars());
        }
    }

    private String toolCallSummary(Object payload, int argsLimit) {
        Object info = payload instanceof Map ? ((Map<?, ?>) payload).get("tool_call") : null;
        if (info == null) {
            info = payload;
        }
        Object masked = maskSecrets(info);
        if (!(masked instanceof Map)) {
            return truncate(safeStr(masked), settings.genericPayloadMaxChars());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) masked;
        String name = stringOrEmpty(m.get("name"));
        if (name.isEmpty()) {
            name = stringOrEmpty(m.get("tool_name"));
        }
        String callId = stringOrEmpty(m.get("id"));
        if (callId.isEmpty()) {
            callId = stringOrEmpty(m.get("tool_call_id"));
        }
        Object argsRaw = m.get("arguments");
        if (argsRaw == null) {
            argsRaw = m.get("args");
        }
        if (argsRaw == null) {
            argsRaw = m.get("tool_args");
        }
        if (argsRaw == null) {
            argsRaw = "";
        }
        if (!settings.includeToolArgs()) {
            argsRaw = "<redacted>";
        } else {
            argsRaw = maskArguments(argsRaw);
        }
        String args = truncate(stringify(argsRaw), argsLimit);
        return "tool_name=" + name + " tool_call_id=" + callId + "\narguments=" + args;
    }

    private String toolResultSummary(Object payload, int resultLimit) {
        Object info = payload instanceof Map ? ((Map<?, ?>) payload).get("tool_result") : null;
        if (info == null) {
            info = payload;
        }
        Object masked = maskSecrets(info);
        if (!(masked instanceof Map)) {
            return truncate(safeStr(masked), settings.genericPayloadMaxChars());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) masked;
        String name = stringOrEmpty(m.get("tool_name"));
        if (name.isEmpty()) {
            name = stringOrEmpty(m.get("name"));
        }
        String callId = stringOrEmpty(m.get("tool_call_id"));
        if (callId.isEmpty()) {
            callId = stringOrEmpty(m.get("id"));
        }
        List<String> lines = new ArrayList<>();
        lines.add("tool_name=" + name + " tool_call_id=" + callId);
        Object isError = m.get("is_error");
        Object errorValue = m.get("error");
        if (Boolean.TRUE.equals(isError) || (isError != null && !isError.toString().isEmpty())
                || errorValue != null) {
            lines.add("is_error=True error=" + truncate(stringify(errorValue), resultLimit));
        }
        Object status = m.get("status");
        if (status != null && !status.toString().isEmpty()) {
            lines.add("status=" + status);
        }
        if (settings.includeToolResult()) {
            Object resultRaw = m.get("result");
            if (resultRaw == null) {
                resultRaw = m.get("raw_output");
            }
            if (resultRaw == null) {
                resultRaw = "";
            }
            lines.add("result: " + truncate(stringify(resultRaw), resultLimit));
        }
        return String.join("\n", lines);
    }

    private String toolUpdateSummary(Object payload, int argsLimit) {
        Object update = payload instanceof Map ? ((Map<?, ?>) payload).get("tool_update") : null;
        if (update == null) {
            update = payload;
        }
        Object masked = maskSecrets(update);
        if (!(masked instanceof Map)) {
            return truncate(safeStr(masked), settings.genericPayloadMaxChars());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) masked;
        String name = stringOrEmpty(m.get("tool_name"));
        if (name.isEmpty()) {
            name = stringOrEmpty(m.get("name"));
        }
        String status = stringOrEmpty(m.get("status"));
        String callId = stringOrEmpty(m.get("tool_call_id"));
        if (callId.isEmpty()) {
            callId = stringOrEmpty(m.get("id"));
        }
        Object argsRaw = m.get("arguments");
        if (argsRaw == null) {
            argsRaw = "";
        }
        if (!settings.includeToolArgs()) {
            argsRaw = "<redacted>";
        } else {
            argsRaw = maskArguments(argsRaw);
        }
        String args = truncate(stringify(argsRaw), argsLimit);
        return "tool_name=" + name + " status=" + status
                + " tool_call_id=" + callId + "\narguments=" + args;
    }

    private String usageSummary(Object payload) {
        Object meta = payload instanceof Map ? ((Map<?, ?>) payload).get("usage_metadata") : null;
        if (meta == null) {
            meta = payload;
        }
        if (!(meta instanceof Map)) {
            return truncate(safeStr(payload), settings.genericPayloadMaxChars());
        }
        Map<String, Object> m = (Map<String, Object>) meta;
        List<String> parts = new ArrayList<>();
        for (String key : List.of("input_tokens", "output_tokens", "total_tokens")) {
            if (m.containsKey(key)) {
                parts.add(key + "=" + m.get(key));
            }
        }
        for (String key : List.of("model_name")) {
            Object v = m.get(key);
            if (v != null && !v.toString().isEmpty()) {
                parts.add(key + "=" + v);
            }
        }
        if (parts.isEmpty()) {
            return truncate(safeStr(payload), settings.genericPayloadMaxChars());
        }
        return String.join(" ", parts);
    }

    private void flushRun() {
        RunAccumulator run = currentRun;
        currentRun = null;
        if (run == null || run.buf.isEmpty()) {
            return;
        }
        String text = String.join("", run.buf);
        Integer limit = "text".equals(run.category) ? settings.maxModelOutputChars() : null;
        emit(run.category, run.source, truncate(text, limit));
    }

    private void emit(String category, String source, String content) {
        if (content == null || content.isEmpty()) {
            return;
        }
        String level = CATEGORY_LEVEL.getOrDefault(category, "INFO");
        String header = "[" + level + "] mode=" + (mode.isEmpty() ? UNKNOWN : mode)
                + " source=" + source + " category=" + category;
        StringBuilder prefixed = new StringBuilder();
        String[] lines = content.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                prefixed.append('\n');
            }
            prefixed.append("  | ").append(lines[i]);
        }
        writeRaw(header + "\n" + prefixed);
    }

    private void writeRaw(String body) {
        if (writer == null) {
            return;
        }
        try {
            String masked = body == null ? "" : SensitiveDataFilter.sanitize(body);
            writer.write(masked);
            writer.write("\n");
            writer.flush();
        } catch (IOException | RuntimeException exc) {
            LOG.debug("[DebugTrace] write failed: {}", exc.toString());
        }
    }

    private void safeWarn(String msg) {
        LOG.warn("[DebugTrace] {} (session={})", msg, sessionId);
        if (writer != null) {
            try {
                writeRaw(nowTs() + " [WARN] " + msg);
            } catch (RuntimeException exc) {
                LOG.debug("[DebugTrace] failed to write warning to dump file: {}", exc.toString());
            }
        }
    }

    // ── helpers (mirrors Python module-level functions) ───────────────

    private static String nowTs() {
        return ZonedDateTime.now().format(TIMESTAMP_FORMAT);
    }

    private static String truncate(String text, Integer limit) {
        if (text == null) {
            return "";
        }
        if (limit == null || limit <= 0) {
            return text;
        }
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "... (truncated, original_chars=" + text.length() + ")";
    }

    private static boolean looksSecret(String key) {
        if (key == null) {
            return false;
        }
        List<String> tokens = new ArrayList<>();
        for (String t : KEY_TOKEN_SPLIT.split(key.toLowerCase(Locale.ROOT))) {
            if (!t.isEmpty()) {
                tokens.add(t);
            }
        }
        if (tokens.isEmpty()) {
            return false;
        }
        if (tokens.contains("tokens")) {
            return false; // plural = token counts
        }
        for (String secret : SECRET_TOKENS) {
            if (tokens.contains(secret)) {
                return true;
            }
        }
        return tokens.contains("api") && tokens.contains("key");
    }

    private static String maskedWithFp(Object value) {
        return "******(fp:" + shortFingerprint(value) + ")";
    }

    private static String shortFingerprint(Object value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String text = value == null ? "" : value.toString();
            byte[] hash = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException nsa) {
            return "00000000";
        }
    }

    @SuppressWarnings("unchecked")
    static Object maskSecrets(Object value) {
        if (value instanceof Map) {
            Map<String, Object> src = (Map<String, Object>) value;
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : src.entrySet()) {
                if (looksSecret(e.getKey())) {
                    out.put(e.getKey(), maskedWithFp(e.getValue()));
                } else {
                    Object nested = maskSecrets(e.getValue());
                    out.put(e.getKey(), nested);
                }
            }
            return out;
        }
        if (value instanceof List) {
            List<Object> src = (List<Object>) value;
            List<Object> out = new ArrayList<>(src.size());
            for (Object v : src) {
                out.add(maskSecrets(v));
            }
            return out;
        }
        return value;
    }

    /** Mask secret keys inside tool-call arguments, tolerating JSON-string shape. */
    static Object maskArguments(Object value) {
        if (value instanceof String s) {
            String stripped = s.strip();
            if (stripped.startsWith("{") || stripped.startsWith("[")) {
                try {
                    Object parsed = com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader.read(s);
                    if (parsed instanceof Map || parsed instanceof List) {
                        return stringify(maskSecrets(parsed));
                    }
                } catch (RuntimeException ignored) {
                    return s;
                }
            }
            return s;
        }
        if (value instanceof Map || value instanceof List) {
            Object masked = maskSecrets(value);
            return stringify(masked);
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static String extractContent(Object payload) {
        if (payload instanceof Map) {
            Object v = ((Map) payload).get("content");
            if (v == null) {
                v = ((Map) payload).get("output");
            }
            if (v == null) {
                return "";
            }
            return v instanceof String ? (String) v : v.toString();
        }
        if (payload instanceof String s) {
            return s;
        }
        return payload == null ? "" : payload.toString();
    }

    private static String classify(String ctype, Object payload) {
        if (CHUNK_LLM_OUTPUT.equals(ctype) || CHUNK_ANSWER.equals(ctype)) {
            return "text";
        }
        if (CHUNK_LLM_REASONING.equals(ctype)) {
            return "reasoning";
        }
        if (CHUNK_LLM_USAGE.equals(ctype)) {
            return "context_usage";
        }
        if (CHUNK_TOOL_CALL.equals(ctype)) {
            return "tool_call";
        }
        if (CHUNK_TOOL_RESULT.equals(ctype)) {
            return "tool_result";
        }
        if (CHUNK_TOOL_UPDATE.equals(ctype)) {
            return "tool_update";
        }
        if ("controller_output".equals(ctype)) {
            return "controller_output";
        }
        if ("message".equals(ctype)) {
            return "message";
        }
        if ("todo.updated".equals(ctype)) {
            return "todo";
        }
        return "other";
    }

    private static Object asDict(Object value) {
        return value instanceof Map ? value : (value == null ? Map.of() : value);
    }

    private static String stringify(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        try {
            return com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter.toJson(value);
        } catch (RuntimeException ex) {
            return value.toString();
        }
    }

    private static String safeStr(Object value) {
        try {
            return stringify(value);
        } catch (RuntimeException ex) {
            return String.valueOf(value);
        }
    }

    private static String stringOrEmpty(Object value) {
        return value == null ? "" : value.toString();
    }

    private static Object invokeGetter(Object target, String name) {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private record Unpacked(String type, Object payload) {
    }

    /** A pending accumulation of token-streamed chunks (single source). */
    private static final class RunAccumulator {
        final String category;
        final String source;
        final List<String> buf = new ArrayList<>();
        boolean llmOutputSeen;

        RunAccumulator(String category, String source) {
            this.category = category;
            this.source = source;
        }
    }
}
