/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.execution_guard;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * CircuitBreakerRail - Agent loop detection circuit breaker.
 *
 * <p>Translates {@code rails/execution_guard/circuit_breaker_rail.py::CircuitBreakerRail}.
 *
 * <p>Detection types:
 * <ul>
 *   <li>{@code generic_repeat}: same tool + args repeated (WARNING &ge; 10)</li>
 *   <li>{@code unknown_tool_repeat}: error tool called in a row (CRITICAL &ge; 10)</li>
 *   <li>{@code global_breaker}: tool made no progress fallback interrupt (CRITICAL &ge; 30)</li>
 *   <li>{@code ping_pong}: two tools alternating in a loop, tail with no-progress rounds
 *       (WARNING &ge; 10, CRITICAL &ge; 20)</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class CircuitBreakerRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(CircuitBreakerRail.class);

    private static final int PRIORITY = 95;

    private static final String SID_KEY = "__jiuwenswarm_cb_session_id__";
    private static final String STREAM_SID_KEY = "__jiuwenswarm_session_id__";

    private static final String DEFAULT_LANGUAGE = "cn";

    /** Per-thread invoke session id, mirroring Python's {@code contextvars.ContextVar}. */
    private static final ThreadLocal<String> INVOKE_SID = new ThreadLocal<>();

    /**
     * Error message templates keyed by language ({@code cn}/{@code en}) then by detector.
     * Placeholders {@code {tool_name}} / {@code {count}} are filled at render time.
     */
    private static final Map<String, Map<String, String>> MESSAGES;

    static {
        Map<String, Map<String, String>> tmp = new LinkedHashMap<>();

        Map<String, String> cn = new LinkedHashMap<>();
        cn.put("global_circuit_breaker", "全局断路器: {tool_name} 连续 {count} 次无进展");
        cn.put("unknown_tool_repeat", "未知工具 {tool_name} 连续调用 {count} 次，停止重试");
        cn.put("ping_pong_critical", "Ping-Pong 循环: {count} 轮交替无进展，阻断");
        cn.put("ping_pong_warning", "Ping-Pong 警告: {count} 轮交替无进展");
        cn.put("generic_repeat", "工具 {tool_name} 已重复调用 {count} 次，请检查是否有效");
        tmp.put("cn", Collections.unmodifiableMap(cn));

        Map<String, String> en = new LinkedHashMap<>();
        en.put("global_circuit_breaker",
                "Circuit breaker: {tool_name} made no progress for {count} consecutive calls");
        en.put("unknown_tool_repeat",
                "Unknown tool {tool_name} called {count} times in a row, stopping retries");
        en.put("ping_pong_critical",
                "Ping-pong loop: {count} alternating calls with no progress, blocked");
        en.put("ping_pong_warning",
                "Ping-pong warning: {count} alternating calls with no progress");
        en.put("generic_repeat",
                "Tool {tool_name} has been repeated {count} times, please verify it is effective");
        tmp.put("en", Collections.unmodifiableMap(en));

        MESSAGES = Collections.unmodifiableMap(tmp);
    }

    /**
     * Top-level metadata-only keys excluded from args hashing, keyed by tool name.
     */
    private static final Map<String, Set<String>> METADATA_ONLY_TOP_LEVEL;

    static {
        Map<String, Set<String>> tmp = new LinkedHashMap<>();
        tmp.put("bash", Set.of("description"));
        tmp.put("powershell", Set.of("description"));
        tmp.put("Agent", Set.of("description"));
        METADATA_ONLY_TOP_LEVEL = Collections.unmodifiableMap(tmp);
    }

    // ==================================================================
    // Configuration & data classes
    // ==================================================================

    /**
     * Circuit breaker thresholds.
     */
    public static final class CircuitBreakerConfig {
        private final int warningThreshold;
        private final int criticalThreshold;
        private final int globalBreakerThreshold;
        private final int unknownToolThreshold;

        public CircuitBreakerConfig() {
            this(10, 20, 30, 10);
        }

        public CircuitBreakerConfig(int warningThreshold, int criticalThreshold,
                int globalBreakerThreshold, int unknownToolThreshold) {
            this.warningThreshold = warningThreshold;
            this.criticalThreshold = criticalThreshold;
            this.globalBreakerThreshold = globalBreakerThreshold;
            this.unknownToolThreshold = unknownToolThreshold;
        }

        public int getWarningThreshold() {
            return warningThreshold;
        }

        public int getCriticalThreshold() {
            return criticalThreshold;
        }

        public int getGlobalBreakerThreshold() {
            return globalBreakerThreshold;
        }

        public int getUnknownToolThreshold() {
            return unknownToolThreshold;
        }

        /** History window size derived from the thresholds. */
        public int getHistorySize() {
            return Math.max(
                    Math.max(4 * criticalThreshold, 2 * globalBreakerThreshold),
                    2 * unknownToolThreshold);
        }
    }

    /** Single tool call record kept in the per-session history. */
    public static final class ToolCallRecord {
        private final String toolName;
        private final String argsHash;
        private final String resultHash;
        private final double timestamp;
        private final boolean hasError;

        public ToolCallRecord(String toolName, String argsHash, String resultHash,
                double timestamp, boolean hasError) {
            this.toolName = toolName;
            this.argsHash = argsHash;
            this.resultHash = resultHash;
            this.timestamp = timestamp;
            this.hasError = hasError;
        }

        public String getToolName() {
            return toolName;
        }

        public String getArgsHash() {
            return argsHash;
        }

        public String getResultHash() {
            return resultHash;
        }

        public double getTimestamp() {
            return timestamp;
        }

        public boolean isHasError() {
            return hasError;
        }
    }

    /** Aggregated detection outcome. */
    public static final class DetectionResult {
        private boolean stuck = false;
        private String level = "";
        private String detector = "";
        private int count = 0;
        private String msgKey = "";
        private String toolName = "";

        public DetectionResult() {
        }

        public DetectionResult(boolean stuck, String level, String detector,
                int count, String msgKey, String toolName) {
            this.stuck = stuck;
            this.level = level != null ? level : "";
            this.detector = detector != null ? detector : "";
            this.count = count;
            this.msgKey = msgKey != null ? msgKey : "";
            this.toolName = toolName != null ? toolName : "";
        }

        public boolean isStuck() {
            return stuck;
        }

        public String getLevel() {
            return level;
        }

        public String getDetector() {
            return detector;
        }

        public int getCount() {
            return count;
        }

        public String getMsgKey() {
            return msgKey;
        }

        public String getToolName() {
            return toolName;
        }
    }

    /** Ping-pong detection outcome. */
    public static final class PingPongResult {
        private int noProgressRounds = 0;
        private String pairedTool = null;
        private boolean noProgress = false;

        public PingPongResult() {
        }

        public PingPongResult(int noProgressRounds, String pairedTool, boolean noProgress) {
            this.noProgressRounds = noProgressRounds;
            this.pairedTool = pairedTool;
            this.noProgress = noProgress;
        }

        public int getNoProgressRounds() {
            return noProgressRounds;
        }

        public String getPairedTool() {
            return pairedTool;
        }

        public boolean isNoProgress() {
            return noProgress;
        }
    }

    // ==================================================================
    // State
    // ==================================================================

    private final CircuitBreakerConfig config;
    private final ConcurrentHashMap<String, List<ToolCallRecord>> histories = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private volatile String language = DEFAULT_LANGUAGE;

    public CircuitBreakerRail() {
        this(null, DEFAULT_LANGUAGE);
    }

    public CircuitBreakerRail(CircuitBreakerConfig config, String language) {
        super();
        this.config = config != null ? config : new CircuitBreakerConfig();
        this.language = normalizeLanguage(language);
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    /** Update the error-message language for the current request. */
    public void setLanguage(String language) {
        this.language = normalizeLanguage(language);
    }

    /** Remove per-session history and lock for {@code sessionId}. */
    public void cleanupSession(String sessionId) {
        String sid = sessionId != null && !sessionId.isEmpty() ? sessionId : "default";
        histories.remove(sid);
        locks.remove(sid);
    }

    // ==================================================================
    // Lifecycle hooks
    // ==================================================================

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof InvokeInputs inputs)) {
            return;
        }
        String rawConvId = inputs.getConversationId() != null ? inputs.getConversationId() : "";
        String sid = rawConvId.isEmpty() ? "default" : rawConvId;
        Map<String, Object> extra = ensureExtra(ctx);
        extra.put(SID_KEY, sid);
        INVOKE_SID.set(sid);
        histories.put(sid, new ArrayList<>());
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        String sid = INVOKE_SID.get();
        if (sid != null && !sid.isEmpty()) {
            cleanupSession(sid);
        }
        INVOKE_SID.remove();
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        String sid = resolveSid(ctx);
        ensureExtra(ctx).put(SID_KEY, sid);
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        ToolCall toolCall = (ToolCall) inputs.getToolCall();
        if (toolCall == null) {
            return;
        }

        String toolName = toolCall.getName() != null ? toolCall.getName() : "";
        Object toolArgs = parseToolArgs(toolCall.getArguments());
        Object toolResult = inputs.getToolResult();

        if (toolName.isEmpty()) {
            return;
        }

        String sid = resolveSid(ctx);
        String argsHash = hashArgs(toolName, toolArgs);
        String resultHash = hashOutcome(toolResult);
        boolean hasError = ToolResultErrorDetector.inferRecordHasError(toolResult, ctx);

        ReentrantLock lock = getLock(sid);
        lock.lock();
        try {
            List<ToolCallRecord> history = getHistory(sid);
            history.add(new ToolCallRecord(toolName, argsHash, resultHash,
                    System.currentTimeMillis() / 1000.0, hasError));
            int maxSize = config.getHistorySize();
            if (history.size() > maxSize) {
                List<ToolCallRecord> trimmed = new ArrayList<>(
                        history.subList(history.size() - maxSize, history.size()));
                histories.put(sid, trimmed);
                history = trimmed;
            }

            DetectionResult result = detect(history, toolName, argsHash);

            if (result.isStuck() && "critical".equals(result.getLevel())) {
                String message = formatMessage(result);
                LOG.error("[CircuitBreaker] {}", message);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("output", message);
                payload.put("result_type", "answer");
                ctx.requestForceFinish(payload);
            } else if (result.isStuck() && "warning".equals(result.getLevel())) {
                LOG.warn("[CircuitBreaker] {}", formatMessage(result));
            }
        } finally {
            lock.unlock();
        }
    }

    // ==================================================================
    // Session id resolution
    // ==================================================================

    private String resolveSid(AgentCallbackContext ctx) {
        String invokeSid = INVOKE_SID.get();
        if (invokeSid != null && !invokeSid.isEmpty()) {
            return invokeSid;
        }

        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            Object sidObj = extra.get(SID_KEY);
            if (sidObj instanceof String s && !s.isEmpty()) {
                return s;
            }

            Object streamSidObj = extra.get(STREAM_SID_KEY);
            if (streamSidObj instanceof String streamSid && !streamSid.isEmpty()) {
                // Only reuse stream sid when it matches the active invoke bucket.
                if (invokeSid == null || streamSid.equals(invokeSid)) {
                    return streamSid;
                }
            }
        }

        return "default";
    }

    private List<ToolCallRecord> getHistory(String sid) {
        return histories.computeIfAbsent(sid, k -> new ArrayList<>());
    }

    private ReentrantLock getLock(String sid) {
        return locks.computeIfAbsent(sid, k -> new ReentrantLock());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> ensureExtra(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null) {
            extra = new LinkedHashMap<>();
            // Best-effort: write back so subsequent reads see the populated map.
            try {
                var setter = ctx.getClass().getMethod("setExtra", Map.class);
                setter.invoke(ctx, extra);
            } catch (Exception ignored) {
                // ctx.getExtra() should normally be non-null; leave as-is otherwise.
            }
        }
        return extra;
    }

    private String formatMessage(DetectionResult result) {
        Map<String, String> table = MESSAGES.get(language);
        if (table == null) {
            table = MESSAGES.get(DEFAULT_LANGUAGE);
        }
        String template = table.get(result.getMsgKey());
        if (template == null) {
            Map<String, String> def = MESSAGES.get(DEFAULT_LANGUAGE);
            template = def != null ? def.getOrDefault(result.getMsgKey(), "") : "";
        }
        if (template == null) {
            template = "";
        }
        return template.replace("{tool_name}", result.getToolName())
                .replace("{count}", Integer.toString(result.getCount()));
    }

    // ==================================================================
    // Detection orchestration
    // ==================================================================

    private DetectionResult detect(List<ToolCallRecord> history, String toolName, String argsHash) {
        int noProgress = getNoProgressStreak(history, toolName, argsHash);
        if (noProgress >= config.getGlobalBreakerThreshold()) {
            return new DetectionResult(true, "critical", "global_circuit_breaker",
                    noProgress, "global_circuit_breaker", toolName);
        }

        int unknownStreak = getUnknownToolStreak(history, toolName);
        if (unknownStreak >= config.getUnknownToolThreshold()) {
            return new DetectionResult(true, "critical", "unknown_tool_repeat",
                    unknownStreak, "unknown_tool_repeat", toolName);
        }

        PingPongResult pingPong = getPingPongStreak(history, argsHash);
        if (pingPong.isNoProgress()
                && pingPong.getNoProgressRounds() >= config.getCriticalThreshold()) {
            return new DetectionResult(true, "critical", "ping_pong",
                    pingPong.getNoProgressRounds(), "ping_pong_critical", toolName);
        }
        if (pingPong.isNoProgress()
                && pingPong.getNoProgressRounds() >= config.getWarningThreshold()) {
            return new DetectionResult(true, "warning", "ping_pong",
                    pingPong.getNoProgressRounds(), "ping_pong_warning", toolName);
        }

        int recent = countRecentSame(history, toolName, argsHash);
        if (recent >= config.getWarningThreshold()) {
            return new DetectionResult(true, "warning", "generic_repeat",
                    recent, "generic_repeat", toolName);
        }

        return new DetectionResult();
    }

    // ==================================================================
    // Hashing helpers
    // ==================================================================

    /** Strip tool-specific metadata keys before args hashing. */
    @SuppressWarnings("unchecked")
    private static Object canonicalizeArgsForHash(String toolName, Object params) {
        if (!(params instanceof Map<?, ?> m)) {
            return params;
        }
        Set<String> excluded = METADATA_ONLY_TOP_LEVEL.get(toolName);
        if (excluded == null || excluded.isEmpty()) {
            return params;
        }
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : m.entrySet()) {
            Object key = entry.getKey();
            String keyStr = key != null ? key.toString() : null;
            if (keyStr == null || !excluded.contains(keyStr)) {
                filtered.put(keyStr, entry.getValue());
            }
        }
        return filtered;
    }

    private static String hashArgs(String toolName, Object params) {
        Object canonical = canonicalizeArgsForHash(toolName, params);
        String canonicalJson = Json.stringify(canonical);
        return sha256(toolName + ":" + canonicalJson);
    }

    private static String hashOutcome(Object result) {
        if (result == null) {
            return null;
        }
        Object normalized = normalizeResult(result);
        return sha256(Json.stringify(normalized));
    }

    @SuppressWarnings("unchecked")
    private static Object normalizeResult(Object result) {
        if (result instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("content", strOrEmpty(m.get("content")).trim());
            out.put("output", strOrEmpty(m.get("output")).trim());
            out.put("error", strOrEmpty(m.get("error")).trim());
            out.put("status", strOrEmpty(m.get("status")));
            return out;
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("raw", String.valueOf(result));
        return raw;
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    // ==================================================================
    // Counting methods
    // ==================================================================

    private int getNoProgressStreak(List<ToolCallRecord> history, String toolName, String argsHash) {
        int streak = 0;
        String latestHash = null;
        for (int i = history.size() - 1; i >= 0; i--) {
            ToolCallRecord record = history.get(i);
            if (!record.getToolName().equals(toolName) || !record.getArgsHash().equals(argsHash)) {
                continue;
            }
            if (record.getResultHash() == null) {
                continue;
            }
            if (latestHash == null) {
                latestHash = record.getResultHash();
                streak = 1;
            } else if (record.getResultHash().equals(latestHash)) {
                streak += 1;
            } else {
                break;
            }
        }
        return streak;
    }

    /** Count consecutive identical {@code resultHash} entries from the tail of {@code records}. */
    private static int getSideTailStreak(List<ToolCallRecord> records) {
        int streak = 0;
        String latestHash = null;
        for (int i = records.size() - 1; i >= 0; i--) {
            ToolCallRecord record = records.get(i);
            if (record.getResultHash() == null) {
                break;
            }
            if (latestHash == null) {
                latestHash = record.getResultHash();
                streak = 1;
            } else if (record.getResultHash().equals(latestHash)) {
                streak += 1;
            } else {
                break;
            }
        }
        return streak;
    }

    private static int computePingPongNoProgressRounds(
            List<ToolCallRecord> sideA, List<ToolCallRecord> sideB) {
        return Math.min(getSideTailStreak(sideA), getSideTailStreak(sideB));
    }

    /**
     * Collect the full alternating streak ending at the tail of {@code history} (inclusive of
     * the last record). Returns the streak in chronological order and the paired tool name.
     */
    private AlternatingStreak collectAlternatingStreak(List<ToolCallRecord> history) {
        if (history.size() < 2) {
            return new AlternatingStreak(new ArrayList<>(), null);
        }
        String lastHash = history.get(history.size() - 1).getArgsHash();
        String otherHash = null;
        String otherName = null;
        for (int i = history.size() - 2; i >= 0; i--) {
            ToolCallRecord record = history.get(i);
            if (!record.getArgsHash().equals(lastHash)) {
                otherHash = record.getArgsHash();
                otherName = record.getToolName();
                break;
            }
        }
        if (otherHash == null) {
            return new AlternatingStreak(new ArrayList<>(), null);
        }

        List<ToolCallRecord> streakRev = new ArrayList<>();
        streakRev.add(history.get(history.size() - 1));
        String expect = otherHash;
        for (int i = history.size() - 2; i >= 0; i--) {
            ToolCallRecord record = history.get(i);
            if (!record.getArgsHash().equals(expect)) {
                break;
            }
            streakRev.add(record);
            expect = expect.equals(otherHash) ? lastHash : otherHash;
        }
        Collections.reverse(streakRev);
        return new AlternatingStreak(streakRev, otherName);
    }

    /** Holder for the alternating streak and its paired tool name. */
    private static final class AlternatingStreak {
        final List<ToolCallRecord> records;
        final String pairedTool;

        AlternatingStreak(List<ToolCallRecord> records, String pairedTool) {
            this.records = records;
            this.pairedTool = pairedTool;
        }
    }

    private PingPongResult getPingPongStreak(List<ToolCallRecord> history, String currentArgsHash) {
        AlternatingStreak alt = collectAlternatingStreak(history);
        List<ToolCallRecord> streak = alt.records;
        if (streak.size() < 2) {
            return new PingPongResult();
        }

        String hashLast = streak.get(streak.size() - 1).getArgsHash();
        String hashOther = null;
        for (ToolCallRecord r : streak) {
            if (!r.getArgsHash().equals(hashLast)) {
                hashOther = r.getArgsHash();
                break;
            }
        }
        if (hashOther == null) {
            return new PingPongResult();
        }

        List<ToolCallRecord> sideLast = new ArrayList<>();
        List<ToolCallRecord> sideOther = new ArrayList<>();
        for (ToolCallRecord r : streak) {
            if (r.getArgsHash().equals(hashLast)) {
                sideLast.add(r);
            } else {
                sideOther.add(r);
            }
        }

        int noProgressRounds = computePingPongNoProgressRounds(sideLast, sideOther);
        boolean noProgress = noProgressRounds >= 2;

        return new PingPongResult(noProgressRounds, alt.pairedTool, noProgress);
    }

    private int countRecentSame(List<ToolCallRecord> history, String toolName, String argsHash) {
        int count = 0;
        for (ToolCallRecord r : history) {
            if (r.getToolName().equals(toolName) && r.getArgsHash().equals(argsHash)) {
                count += 1;
            }
        }
        return count;
    }

    private int getUnknownToolStreak(List<ToolCallRecord> history, String toolName) {
        int streak = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            ToolCallRecord record = history.get(i);
            if (!record.getToolName().equals(toolName)) {
                break;
            }
            if (!record.isHasError()) {
                break;
            }
            streak += 1;
        }
        return streak;
    }

    // ==================================================================
    // Tool-result error detection
    // ==================================================================

    /**
     * Infer from the structured fields of a tool result whether an error occurred.
     *
     * <p>Mirrors {@code ToolResultErrorDetector} from the Python source, kept in the same
     * compilation unit for reuse.
     */
    public static final class ToolResultErrorDetector {

        private static final Set<String> ERROR_STATUSES = Set.of("error", "failed", "failure");
        private static final String[] EXIT_KEYS = {
                "exit_code", "exitCode", "returncode", "return_code"
        };
        private static final Pattern REPR_SUCCESS_FALSE =
                Pattern.compile("^success\\s*=\\s*False\\b", Pattern.CASE_INSENSITIVE);
        private static final Pattern REPR_SUCCESS_TRUE =
                Pattern.compile("^success\\s*=\\s*True\\b", Pattern.CASE_INSENSITIVE);

        private ToolResultErrorDetector() {
        }

        /** Structured fields clearly indicate an error. */
        public static boolean hasError(Object value) {
            Map<String, Object> payload = normalize(value);
            if (payload == null) {
                return false;
            }
            return dictHasError(payload, true);
        }

        /** Structured fields clearly indicate success. */
        public static boolean hasExplicitSuccess(Object value) {
            Map<String, Object> payload = normalize(value);
            if (payload == null || !payload.containsKey("success")) {
                return false;
            }
            return boolishTrue(payload.get("success"));
        }

        /** Infer whether the tool call described by {@code ctx} errored. */
        public static boolean ctxHasError(AgentCallbackContext ctx) {
            if (ctx.getException() != null) {
                return true;
            }
            if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
                return false;
            }
            ToolMessage toolMsg = (ToolMessage) inputs.getToolMsg();
            if (toolMsg != null) {
                return hasError(toolMsg.getContent());
            }
            return false;
        }

        /**
         * Infer whether a single tool call counts toward the {@code unknown_tool} consecutive
         * error streak.
         *
         * <p>When {@code toolResult} can be clearly judged as success/failure it wins; only when
         * the result is unparseable does it fall back to {@code ctx.exception} / {@code toolMsg},
         * so that a successful result is never misjudged as an error by {@code ctx}.
         */
        public static boolean inferRecordHasError(Object toolResult, AgentCallbackContext ctx) {
            if (hasError(toolResult)) {
                return true;
            }
            if (hasExplicitSuccess(toolResult)) {
                return false;
            }
            return ctxHasError(ctx);
        }

        // ---- normalization ----

        @SuppressWarnings("unchecked")
        private static Map<String, Object> normalize(Object value) {
            if (value == null) {
                return null;
            }
            if (value instanceof Map<?, ?> m) {
                return (Map<String, Object>) m;
            }
            // Mirror Python getattr(value, "model_dump"): invoke a no-arg modelDump() if present.
            Map<String, Object> dumped = invokeModelDump(value);
            if (dumped != null) {
                return dumped;
            }
            // Mirror Python hasattr(value, "success") + getattr for success/data/error.
            if (hasReadableField(value, "success")) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", readField(value, "success"));
                out.put("data", readField(value, "data"));
                out.put("error", readField(value, "error"));
                return out;
            }
            if (value instanceof String text) {
                String trimmed = text.trim();
                if (trimmed.isEmpty()) {
                    return null;
                }
                if (trimmed.startsWith("{")) {
                    try {
                        Map<String, Object> parsed = Json.parseMap(trimmed);
                        if (!parsed.isEmpty()) {
                            return parsed;
                        }
                    } catch (Exception ignored) {
                        // fall through to repr-pattern checks
                    }
                }
                if (REPR_SUCCESS_FALSE.matcher(trimmed).find()) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("success", false);
                    return out;
                }
                if (REPR_SUCCESS_TRUE.matcher(trimmed).find()) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("success", true);
                    return out;
                }
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> invokeModelDump(Object value) {
            Method method;
            try {
                method = value.getClass().getMethod("modelDump");
            } catch (NoSuchMethodException noMethod) {
                return null;
            }
            try {
                Object dumped = method.invoke(value);
                if (dumped instanceof Map<?, ?> m) {
                    return (Map<String, Object>) m;
                }
            } catch (Exception ignored) {
                // mirror Python: callable but threw / wrong type → treat as no dump
            }
            return null;
        }

        private static boolean hasReadableField(Object value, String fieldName) {
            String getter = "get" + Character.toUpperCase(fieldName.charAt(0))
                    + fieldName.substring(1);
            try {
                value.getClass().getMethod(getter);
                return true;
            } catch (NoSuchMethodException noGetter) {
                // try direct field access
            }
            try {
                value.getClass().getDeclaredField(fieldName);
                return true;
            } catch (NoSuchFieldException noField) {
                return false;
            }
        }

        private static Object readField(Object value, String fieldName) {
            String getter = "get" + Character.toUpperCase(fieldName.charAt(0))
                    + fieldName.substring(1);
            try {
                Method method = value.getClass().getMethod(getter);
                return method.invoke(value);
            } catch (Exception ignored) {
                // fall through to field access
            }
            try {
                var field = value.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(value);
            } catch (Exception ignored) {
                return null;
            }
        }

        private static boolean dictHasError(Map<String, Object> payload, boolean checkData) {
            if (payload.containsKey("success")) {
                if (boolishFalse(payload.get("success"))) {
                    return true;
                }
                if (boolishTrue(payload.get("success"))) {
                    return false;
                }
            }
            if (boolishTrue(payload.get("is_error")) || boolishTrue(payload.get("isError"))) {
                return true;
            }
            Object status = payload.get("status");
            if (status instanceof String s
                    && ERROR_STATUSES.contains(s.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
            Object resultType = payload.get("result_type");
            if (resultType instanceof String rt && "error".equals(rt.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
            Object err = payload.get("error");
            if (err != null) {
                String errStr = String.valueOf(err).trim();
                if (!errStr.isEmpty() && !"none".equals(errStr.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
            for (String key : EXIT_KEYS) {
                Object code = payload.get(key);
                if (code instanceof Integer i && i != 0) {
                    return true;
                }
                if (code instanceof Number n && n.intValue() != 0) {
                    return true;
                }
            }
            if (checkData) {
                Object data = payload.get("data");
                if (data instanceof Map<?, ?> dm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> dataMap = (Map<String, Object>) data;
                    if (dictHasError(dataMap, false)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static boolean boolishFalse(Object value) {
            if (Boolean.FALSE.equals(value)) {
                return true;
            }
            if (value instanceof String s) {
                String lower = s.trim().toLowerCase(Locale.ROOT);
                return "false".equals(lower) || "0".equals(lower) || "no".equals(lower);
            }
            return false;
        }

        private static boolean boolishTrue(Object value) {
            if (Boolean.TRUE.equals(value)) {
                return true;
            }
            if (value instanceof String s) {
                String lower = s.trim().toLowerCase(Locale.ROOT);
                return "true".equals(lower) || "1".equals(lower) || "yes".equals(lower);
            }
            return false;
        }
    }

    // ==================================================================
    // Misc helpers
    // ==================================================================

    /** Normalize a language key: config uses {@code zh}, the rail internally uses {@code cn}. */
    private static String normalizeLanguage(String language) {
        String lang = language != null ? language.trim().toLowerCase(Locale.ROOT) : "";
        if ("zh".equals(lang)) {
            lang = "cn";
        }
        return MESSAGES.containsKey(lang) ? lang : DEFAULT_LANGUAGE;
    }

    /**
     * Parse the raw tool arguments into a form suitable for hashing/inspection.
     *
     * <p>Java {@link ToolCall#getArguments()} returns a JSON string (unlike Python where it is a
     * dict), so parse it back to a {@code Map<String,Object>} when possible.
     */
    @SuppressWarnings("unchecked")
    private static Object parseToolArgs(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            Map<String, Object> parsed = Json.parseMap(rawArgs);
            return parsed;
        } catch (Exception e) {
            // Cannot parse; return the raw string so hashing stays stable.
            return rawArgs;
        }
    }
}
