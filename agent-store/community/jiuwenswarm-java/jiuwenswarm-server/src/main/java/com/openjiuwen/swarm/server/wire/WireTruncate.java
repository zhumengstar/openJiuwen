/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.e2a.E2AConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wire-payload truncation for the AgentWebSocketServer.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/wire_truncate.py} (908 LoC). Centralizes
 * every byte-budget / shrink-and-collapse helper that prepares team
 * history records and swarmflow workflow snapshots for the WebSocket
 * wire. Two phases share one set of low-level tools:
 *
 * <ul>
 *   <li><b>History records</b> — {@link #sanitizeHistoryRecordForWire} /
 *       {@link #selectHistoryRecordPage} paginate a session's history
 *       under a byte budget, collapsing oversized records down to a
 *       metadata stub.
 *   <li><b>Workflow snapshots</b> — {@link #buildWorkflowListPayload} /
 *       {@link #buildWorkflowDetailPayload} shape swarmflow runs for
 *       the {@code command.workflows} RPC, with a HITL carve-out that
 *       always preserves a {@code waiting_for_human} node's
 *       {@code human_prompt}.
 * </ul>
 *
 * <p>Everything is pure: given an input dict and a byte budget,
 * return a wire-safe dict. The only I/O is the caller's. Sized via
 * {@link #jsonWireSize(Object)} (UTF-8 bytes of the JSON encoding) —
 * never character count.
 *
 * @since 0.2.5
 */
public final class WireTruncate {

    private static final Logger LOG = LoggerFactory.getLogger(WireTruncate.class);

    private WireTruncate() {
    }

    // ── Wire byte budgets (mirrors Python module constants) ─────────────
    static final int HISTORY_PAGE_SIZE = 50;
    static final int HISTORY_WIRE_STRING_LIMIT = 16 * 1024;
    static final int HISTORY_WIRE_METADATA_STRING_LIMIT = 256;
    static final int HISTORY_WIRE_LIST_LIMIT = 100;
    static final int HISTORY_WIRE_DEPTH_LIMIT = 8;
    static final int HISTORY_WIRE_RECORD_MAX_BYTES = 64 * 1024;
    /** Per-frame byte budget for split chunks. */
    static final int HISTORY_WIRE_RECORD_PART_BYTES = 32 * 1024;
    /** Only these event_types are eligible for split-stream. */
    static final Set<String> HISTORY_SPLIT_EVENT_TYPES = Set.of("chat.final");

    static final int TEAM_HISTORY_DEFAULT_LIMIT = 500;
    static final int TEAM_HISTORY_MAX_LIMIT = 1000;
    static final int TEAM_HISTORY_DEFAULT_MAX_BYTES = 2 * 1024 * 1024;
    static final int TEAM_HISTORY_MIN_MAX_BYTES = 2048;
    static final int TEAM_HISTORY_MAX_MAX_BYTES = 6 * 1024 * 1024;
    static final int TEAM_HISTORY_FRAME_OVERHEAD_BYTES = 1024;

    static final int WORKFLOW_SNAPSHOT_MAX_BYTES = 6 * 1024 * 1024;
    static final int WORKFLOW_SNAPSHOT_FRAME_OVERHEAD_BYTES = 2048;
    static final int WORKFLOW_SNAPSHOT_MAX_WORKFLOWS = 1000;
    static final int WORKFLOW_LIST_SUMMARY_STRING_LIMIT = 256;
    static final int WORKFLOW_COLLAPSED_AGENT_TEXT_LIMIT = 512;
    static final int WORKFLOW_WAITING_HUMAN_PROMPT_MAX_BYTES = 512 * 1024;

    static final String TRUNCATE_SUFFIX = " [truncated]";

    /** Event types whose records can be restored from split parts. */
    static final Set<String> HISTORY_RESTORABLE_ASSISTANT_EVENT_TYPES = Set.of(
            "chat.reasoning", "chat.final", "chat.tool_call", "chat.tool_result",
            "chat.usage_summary", "chat.file", "team.message",
            "context.compact_boundary", "context.compact_summary",
            "context.rewind_summary");

    static final Set<String> HISTORY_COLLAPSE_KEEP_KEYS = Set.of(
            "id", "role", "request_id", "channel_id", "session_id", "timestamp",
            "event_type", "mode", "member_name", "member_id", "source_member",
            "name", "status", "goal_id", "is_goal_objective_message",
            "is_goal_completed_message", "evidence");

    static final List<String> WORKFLOW_SNAPSHOT_KEEP_KEYS = List.of(
            "id", "name", "status", "agent_count", "completed_agent_count",
            "started_at", "completed_at", "duration_ms", "token_count",
            "estimated_token_count", "budget");

    static final List<String> WORKFLOW_LIST_SUMMARY_KEEP_KEYS = List.of(
            "id", "name", "status", "agent_count", "completed_agent_count",
            "started_at", "completed_at", "duration_ms", "token_count",
            "estimated_token_count", "budget");

    /** Shared JSON mapper; thread-safe after configuration. */
    private static final ObjectMapper MAPPER = Json.MAPPER;

    // ── Low-level sizing / truncation ───────────────────────────────────

    /**
     * UTF-8 byte length of {@code value}'s JSON wire encoding.
     * Mirrors Python {@code _json_wire_size}.
     */
    public static int jsonWireSize(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value).length;
        } catch (JsonProcessingException ex) {
            return String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }
    }

    /**
     * Coerce a request param to a clamped int (default on parse failure).
     * Mirrors Python {@code _coerce_int}.
     */
    public static int coerceInt(Object value, int defaultValue, int minimum, int maximum) {
        int parsed;
        try {
            parsed = Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ex) {
            parsed = defaultValue;
        }
        return Math.max(minimum, Math.min(maximum, parsed));
    }

    /**
     * Truncate {@code value} to at most {@code maxBytes} UTF-8 bytes.
     * Appends {@code " [truncated]"} and decodes the byte slice with
     * {@code errors="ignore"} so a split multi-byte character is
     * dropped rather than producing invalid UTF-8.
     */
    public static String truncateStringByBytes(String value, int maxBytes) {
        if (value == null) {
            return "";
        }
        byte[] raw = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) {
            return value;
        }
        int budget = Math.max(0, maxBytes - TRUNCATE_SUFFIX.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        return new String(raw, 0, budget, java.nio.charset.StandardCharsets.UTF_8) + TRUNCATE_SUFFIX;
    }

    /** Compact a metadata scalar to a short wire-safe string. */
    public static Object compactWireMetadataValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return truncateStringByBytes(s, HISTORY_WIRE_METADATA_STRING_LIMIT);
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        return truncateStringByBytes(String.valueOf(value), HISTORY_WIRE_METADATA_STRING_LIMIT);
    }

    /**
     * Recursively bound a value for the wire: strings, lists, depth.
     * Mirrors Python {@code _sanitize_history_wire_value}.
     */
    public static Object sanitizeHistoryWireValue(Object value, int depth) {
        if (depth > HISTORY_WIRE_DEPTH_LIMIT) {
            return "<truncated>";
        }
        if (value instanceof String s) {
            return truncateStringByBytes(s, HISTORY_WIRE_STRING_LIMIT);
        }
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), sanitizeHistoryWireValue(e.getValue(), depth + 1));
            }
            return out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            int count = 0;
            for (Object item : l) {
                if (count >= HISTORY_WIRE_LIST_LIMIT) {
                    break;
                }
                out.add(sanitizeHistoryWireValue(item, depth + 1));
                count++;
            }
            return out;
        }
        if (value instanceof Object[] arr) {
            List<Object> out = new ArrayList<>();
            int count = 0;
            for (Object item : arr) {
                if (count >= HISTORY_WIRE_LIST_LIMIT) {
                    break;
                }
                out.add(sanitizeHistoryWireValue(item, depth + 1));
                count++;
            }
            return out;
        }
        return value;
    }

    public static Object sanitizeHistoryWireValue(Object value) {
        return sanitizeHistoryWireValue(value, 0);
    }

    // ── History record shaping ─────────────────────────────────────────

    /**
     * Collapse a too-large history record to a metadata stub + short
     * content. Mirrors Python {@code _collapse_oversized_history_record}.
     */
    public static Map<String, Object> collapseOversizedHistoryRecord(Map<String, Object> record) {
        Map<String, Object> collapsed = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : record.entrySet()) {
            if (HISTORY_COLLAPSE_KEEP_KEYS.contains(e.getKey())) {
                collapsed.put(e.getKey(), sanitizeHistoryWireValue(e.getValue()));
            }
        }
        Object content = record.get("content");
        if (content instanceof String s && !s.strip().isEmpty()) {
            collapsed.put("content", truncateStringByBytes(s, 512));
        }
        Object event = record.get("event");
        if (event instanceof Map<?, ?> em) {
            Map<String, Object> sanitized = new LinkedHashMap<>();
            for (String k : List.of("type", "member_id", "task_id", "id", "status", "new_status", "team_id")) {
                if (em.containsKey(k)) {
                    sanitized.put(k, sanitizeHistoryWireValue(em.get(k)));
                }
            }
            collapsed.put("event", sanitized);
        }
        collapsed.put("truncated", true);
        return collapsed;
    }

    /** Smallest history record stub: metadata only, content replaced. */
    public static Map<String, Object> minimalHistoryRecordForWire(Map<String, Object> record) {
        Map<String, Object> minimal = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : record.entrySet()) {
            if (HISTORY_COLLAPSE_KEEP_KEYS.contains(e.getKey())) {
                minimal.put(e.getKey(), compactWireMetadataValue(e.getValue()));
            }
        }
        minimal.put("content", "[truncated]");
        minimal.put("truncated", true);
        return minimal;
    }

    /**
     * Sanitize one history record, collapsing if it exceeds the
     * per-record budget. Mirrors Python {@code _sanitize_history_record_for_wire}.
     */
    public static Map<String, Object> sanitizeHistoryRecordForWire(Object record) {
        if (!(record instanceof Map<?, ?> rawMap)) {
            Map<String, Object> stub = new LinkedHashMap<>();
            stub.put("content", sanitizeHistoryWireValue(record));
            stub.put("truncated", true);
            return stub;
        }
        Map<String, Object> sanitized;
        Object sanitizedObj = sanitizeHistoryWireValue(rawMap);
        if (!(sanitizedObj instanceof Map<?, ?> sm)) {
            Map<String, Object> stub = new LinkedHashMap<>();
            stub.put("content", String.valueOf(sanitizedObj));
            stub.put("truncated", true);
            return stub;
        }
        sanitized = toStringObjectMap(sm);
        if (jsonWireSize(sanitized) <= HISTORY_WIRE_RECORD_MAX_BYTES) {
            return sanitized;
        }
        return collapseOversizedHistoryRecord(sanitized);
    }

    /**
     * Split a single record into one or more stream-friendly frames.
     * Mirrors Python {@code split_history_record_for_stream}. Only
     * event types in {@link #HISTORY_SPLIT_EVENT_TYPES} (chat.final
     * only today) get the split treatment; other event types fall
     * back to {@link #sanitizeHistoryRecordForWire}.
     */
    public static List<Map<String, Object>> splitHistoryRecordForStream(Object record) {
        return splitHistoryRecordForStream(record, HISTORY_WIRE_RECORD_PART_BYTES);
    }

    public static List<Map<String, Object>> splitHistoryRecordForStream(Object record, int partBytes) {
        if (!(record instanceof Map<?, ?> rawMap)) {
            return List.of(sanitizeHistoryRecordForWire(record));
        }
        Map<String, Object> recordMap = toStringObjectMap(rawMap);
        Object eventType = recordMap.get("event_type");
        if (!(eventType instanceof String et) || !HISTORY_SPLIT_EVENT_TYPES.contains(et)) {
            return List.of(sanitizeHistoryRecordForWire(recordMap));
        }
        Object content = recordMap.get("content");
        if (!(content instanceof String s) || s.isEmpty()) {
            return List.of(sanitizeHistoryRecordForWire(recordMap));
        }
        // Metadata sanitized; content preserved verbatim so splitting has signal.
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : recordMap.entrySet()) {
            if (!"content".equals(e.getKey())) {
                metadata.put(e.getKey(), sanitizeHistoryWireValue(e.getValue()));
            }
        }
        Map<String, Object> full = new LinkedHashMap<>(metadata);
        full.put("content", s);

        if (jsonWireSize(full) <= HISTORY_WIRE_RECORD_MAX_BYTES) {
            return List.of(full);
        }
        String recordId = (String) full.get("id");
        if (recordId == null || recordId.isEmpty()) {
            recordId = (String) full.get("request_id");
        }
        if (recordId == null || recordId.isEmpty()) {
            recordId = "hist-" + System.identityHashCode(full);
        }

        // Slice by character count (UTF-8 safe) instead of byte offset.
        int charsPerPart = Math.max(256, partBytes / 4);
        int total = Math.max(1, (s.length() + charsPerPart - 1) / charsPerPart);
        List<Map<String, Object>> chunks = new ArrayList<>(total);
        for (int idx = 0; idx < total; idx++) {
            int start = idx * charsPerPart;
            int end = Math.min(start + charsPerPart, s.length());
            String slice = s.substring(start, end);
            Map<String, Object> chunk = new LinkedHashMap<>(metadata);
            chunk.put("content", slice);
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("record_id", recordId);
            part.put("part_idx", idx);
            part.put("total_parts", total);
            chunk.put("_part", part);
            chunks.add(chunk);
        }
        return chunks;
    }

    /**
     * Select a byte-bounded page of history records from {@code cursor}.
     * Mirrors Python {@code _select_history_record_page}. Returns
     * {@code [selectedRecords, totalRecords]}.
     */
    public static PageResult selectHistoryRecordPage(List<Map<String, Object>> records,
                                                   int cursor,
                                                   int limit,
                                                   int maxBytes,
                                                   String sessionId) {
        int total = records.size();
        if (cursor >= total) {
            return new PageResult(List.of(), total);
        }
        int budget = Math.max(TEAM_HISTORY_MIN_MAX_BYTES, maxBytes - TEAM_HISTORY_FRAME_OVERHEAD_BYTES);
        int effectiveLimit = Math.max(1, Math.min(limit, HISTORY_PAGE_SIZE));
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("records", new ArrayList<>());
        base.put("session_id", sessionId);
        base.put("cursor", cursor);
        base.put("limit", effectiveLimit);
        base.put("has_more", false);
        base.put("total", total);
        int baseSize = jsonWireSize(base);
        int remaining = budget - baseSize;
        if (remaining <= 0) {
            return new PageResult(List.of(), total);
        }
        int end = Math.min(records.size(), cursor + effectiveLimit);
        List<Map<String, Object>> selected = new ArrayList<>();
        for (int i = cursor; i < end; i++) {
            Map<String, Object> record = records.get(i);
            int size = jsonWireSize(record);
            if (size > remaining) {
                if (jsonWireSize(collapseOversizedHistoryRecord(record)) > remaining) {
                    record = minimalHistoryRecordForWire(record);
                } else {
                    record = collapseOversizedHistoryRecord(record);
                }
                size = jsonWireSize(record);
            }
            if (size > remaining) {
                break;
            }
            selected.add(record);
            remaining -= size;
        }
        return new PageResult(selected, total);
    }

    /** Result of {@link #selectHistoryRecordPage}: records + total. */
    public record PageResult(List<Map<String, Object>> records, int total) {
    }

    // ── Workflow HITL helpers ───────────────────────────────────────────

    /** True if the agent dict represents a "waiting for human" HITL node. */
    public static boolean isWaitingHumanAgent(Map<String, Object> agent) {
        if (agent == null) {
            return false;
        }
        Object status = agent.get("status");
        if (!"waiting_for_human".equals(stringValue(status))) {
            return false;
        }
        return agent.get("human_prompt") != null;
    }

    /**
     * Pull every {@code waiting_for_human} agent's {@code human_prompt}
     * out of {@code workflow} so it can survive the workflow-list
     * summary collapse.
     */
    public static Map<String, Object> extractWaitingHumanPrompts(Map<String, Object> workflow) {
        Map<String, Object> out = new HashMap<>();
        if (workflow == null) {
            return out;
        }
        Object agents = workflow.get("agents");
        if (!(agents instanceof Iterable<?> iter)) {
            return out;
        }
        for (Object item : iter) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> agent = toStringObjectMap(m);
                if (isWaitingHumanAgent(agent)) {
                    String id = stringValue(agent.get("id"));
                    String prompt = stringValue(agent.get("human_prompt"));
                    if (!id.isEmpty() && !prompt.isEmpty()) {
                        out.put(id, prompt);
                    }
                }
            }
        }
        return out;
    }

    /** Re-inject the preserved {@code human_prompt} values into a collapsed item. */
    public static void restoreWaitingHumanPrompts(Map<String, Object> item, Map<String, Object> prompts) {
        if (item == null || prompts == null || prompts.isEmpty()) {
            return;
        }
        Object agents = item.get("agents");
        if (!(agents instanceof List<?> list)) {
            return;
        }
        for (Object item2 : list) {
            if (!(item2 instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> agent = toStringObjectMap(m);
            if (isWaitingHumanAgent(agent)) {
                String id = stringValue(agent.get("id"));
                Object preserved = prompts.get(id);
                if (preserved != null) {
                    agent.put("human_prompt", preserved);
                }
            }
        }
    }

    // ── Workflow snapshot shaping ───────────────────────────────────────

    /** Returns a stripped-down agent dict for collapse (mirrors Python). */
    public static Map<String, Object> workflowAgentForCollapse(Map<String, Object> agent) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : List.of("id", "name", "status", "role", "member_name", "agent_id")) {
            if (agent.containsKey(k)) {
                out.put(k, agent.get(k));
            }
        }
        return out;
    }

    public static Map<String, Object> collapseOversizedWorkflowSnapshotItem(Map<String, Object> item) {
        Map<String, Object> collapsed = new LinkedHashMap<>();
        for (String k : WORKFLOW_SNAPSHOT_KEEP_KEYS) {
            if (item.containsKey(k)) {
                collapsed.put(k, item.get(k));
            }
        }
        Object agents = item.get("agents");
        if (agents instanceof List<?> list) {
            List<Map<String, Object>> slimmed = new ArrayList<>();
            for (Object a : list) {
                if (a instanceof Map<?, ?> m) {
                    slimmed.add(workflowAgentForCollapse(toStringObjectMap(m)));
                }
            }
            collapsed.put("agents", slimmed);
        }
        collapsed.put("truncated", true);
        return collapsed;
    }

    public static Map<String, Object> minimalWorkflowSnapshotItemForWire(Map<String, Object> item) {
        Map<String, Object> minimal = new LinkedHashMap<>();
        for (String k : WORKFLOW_SNAPSHOT_KEEP_KEYS) {
            if (item.containsKey(k)) {
                Object v = item.get(k);
                if (v instanceof String s) {
                    minimal.put(k, truncateStringByBytes(s, WORKFLOW_COLLAPSED_AGENT_TEXT_LIMIT));
                } else {
                    minimal.put(k, v);
                }
            }
        }
        minimal.put("agents", List.of());
        minimal.put("truncated", true);
        return minimal;
    }

    public static Map<String, Object> minimalWorkflowDetailPreservingWaitingHuman(Map<String, Object> item) {
        Map<String, Object> prompts = extractWaitingHumanPrompts(item);
        Map<String, Object> minimal = minimalWorkflowSnapshotItemForWire(item);
        if (!prompts.isEmpty()) {
            List<Map<String, Object>> agents = new ArrayList<>();
            for (Map.Entry<String, Object> e : prompts.entrySet()) {
                Map<String, Object> stub = new LinkedHashMap<>();
                stub.put("id", e.getKey());
                stub.put("status", "waiting_for_human");
                stub.put("human_prompt", e.getValue());
                agents.add(stub);
            }
            minimal.put("agents", agents);
        }
        return minimal;
    }

    public static Map<String, Object> sanitizeWorkflowSnapshotItemForWire(Object item) {
        if (!(item instanceof Map<?, ?> raw)) {
            return minimalWorkflowSnapshotItemForWire(Map.of());
        }
        Map<String, Object> map = toStringObjectMap(raw);
        if (jsonWireSize(map) <= WORKFLOW_SNAPSHOT_MAX_BYTES) {
            return map;
        }
        Map<String, Object> collapsed = collapseOversizedWorkflowSnapshotItem(map);
        if (jsonWireSize(collapsed) <= WORKFLOW_SNAPSHOT_MAX_BYTES) {
            restoreWaitingHumanPrompts(collapsed, extractWaitingHumanPrompts(map));
            return collapsed;
        }
        Map<String, Object> minimal = minimalWorkflowDetailPreservingWaitingHuman(map);
        if (jsonWireSize(minimal) <= WORKFLOW_SNAPSHOT_MAX_BYTES) {
            return minimal;
        }
        // Worst case: drop human prompts too to fit budget.
        return minimalWorkflowSnapshotItemForWire(map);
    }

    // ── Workflow detail / list / snapshot payload builders ────────────

    public static Map<String, Object> fitWorkflowDetailToBudget(Map<String, Object> workflow) {
        if (workflow == null) {
            return new LinkedHashMap<>();
        }
        int budget = WORKFLOW_SNAPSHOT_MAX_BYTES - WORKFLOW_SNAPSHOT_FRAME_OVERHEAD_BYTES;
        if (jsonWireSize(workflow) <= budget) {
            return workflow;
        }
        Map<String, Object> collapsed = collapseOversizedWorkflowSnapshotItem(workflow);
        if (jsonWireSize(collapsed) <= budget) {
            restoreWaitingHumanPrompts(collapsed, extractWaitingHumanPrompts(workflow));
            return collapsed;
        }
        return minimalWorkflowDetailPreservingWaitingHuman(workflow);
    }

    public static Map<String, Object> workflowListSummaryPhase(Map<String, Object> phase) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : WORKFLOW_LIST_SUMMARY_KEEP_KEYS) {
            if (phase.containsKey(k)) {
                Object v = phase.get(k);
                if (v instanceof String s) {
                    out.put(k, truncateStringByBytes(s, WORKFLOW_LIST_SUMMARY_STRING_LIMIT));
                } else {
                    out.put(k, v);
                }
            }
        }
        return out;
    }

    public static Map<String, Object> workflowListSummaryItem(Map<String, Object> item) {
        Map<String, Object> out = new LinkedHashMap<>(workflowListSummaryPhase(item));
        Object agents = item.get("agents");
        if (agents instanceof List<?> list) {
            List<Map<String, Object>> slim = new ArrayList<>();
            for (Object a : list) {
                if (a instanceof Map<?, ?> m) {
                    Map<String, Object> agent = toStringObjectMap(m);
                    Map<String, Object> sa = new LinkedHashMap<>();
                    for (String k : List.of("id", "name", "status", "role")) {
                        if (agent.containsKey(k)) {
                            sa.put(k, agent.get(k));
                        }
                    }
                    slim.add(sa);
                }
            }
            out.put("agents", slim);
        }
        return out;
    }

    public static Map<String, Object> minimalWorkflowListItem(Map<String, Object> item) {
        Map<String, Object> minimal = new LinkedHashMap<>();
        for (String k : WORKFLOW_LIST_SUMMARY_KEEP_KEYS) {
            if (item.containsKey(k)) {
                minimal.put(k, item.get(k));
            }
        }
        return minimal;
    }

    public static Map<String, Object> fitWorkflowListItemForBudget(Map<String, Object> item, int budget) {
        if (budget <= 0) {
            return minimalWorkflowListItem(item);
        }
        if (jsonWireSize(item) <= budget) {
            return item;
        }
        Map<String, Object> summary = workflowListSummaryItem(item);
        if (jsonWireSize(summary) <= budget) {
            return summary;
        }
        return minimalWorkflowListItem(item);
    }

    public static Map<String, Object> buildWorkflowListPayload(Object workflows, String sessionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workflows", new ArrayList<>());
        out.put("session_id", sessionId);
        out.put("kind", "workflow.list");
        int budget = WORKFLOW_SNAPSHOT_MAX_BYTES - WORKFLOW_SNAPSHOT_FRAME_OVERHEAD_BYTES;
        List<Map<String, Object>> selected = new ArrayList<>();
        if (workflows instanceof List<?> list) {
            int count = 0;
            for (Object w : list) {
                if (count >= WORKFLOW_SNAPSHOT_MAX_WORKFLOWS) {
                    break;
                }
                if (!(w instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> summary = workflowListSummaryItem(toStringObjectMap(m));
                if (jsonWireSize(out) + jsonWireSize(summary) > budget) {
                    summary = fitWorkflowListItemForBudget(toStringObjectMap(m), budget - jsonWireSize(out));
                }
                selected.add(summary);
                count++;
            }
        }
        out.put("workflows", selected);
        return out;
    }

    public static Map<String, Object> buildWorkflowDetailPayload(Map<String, Object> workflow, String sessionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workflow", workflow != null ? fitWorkflowDetailToBudget(workflow) : new LinkedHashMap<>());
        out.put("session_id", sessionId);
        out.put("kind", "workflow.detail");
        return out;
    }

    public static Map<String, Object> findWorkflowAgent(Object workflow, String agentId) {
        if (workflow instanceof Map<?, ?> m) {
            Object agents = m.get("agents");
            if (agents instanceof Iterable<?> iter) {
                for (Object a : iter) {
                    if (a instanceof Map<?, ?> am) {
                        Map<String, Object> agent = toStringObjectMap(am);
                        if (agentId.equals(stringValue(agent.get("id")))) {
                            return agent;
                        }
                    }
                }
            }
        }
        return null;
    }

    public static Map<String, Object> buildWorkflowHumanPromptPayload(Map<String, Object> workflow, String agentId, String sessionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> agent = findWorkflowAgent(workflow, agentId);
        if (agent == null) {
            out.put("agent_id", agentId);
            out.put("session_id", sessionId);
            out.put("human_prompt", "");
            out.put("truncated", false);
            out.put("kind", "workflow.human_prompt");
            return out;
        }
        String prompt = stringValue(agent.get("human_prompt"));
        int budget = WORKFLOW_WAITING_HUMAN_PROMPT_MAX_BYTES;
        boolean truncated = false;
        if (prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > budget) {
            prompt = truncateStringByBytes(prompt, budget);
            truncated = true;
        }
        out.put("agent_id", agentId);
        out.put("session_id", sessionId);
        out.put("human_prompt", prompt);
        out.put("truncated", truncated);
        out.put("kind", "workflow.human_prompt");
        return out;
    }

    public static Map<String, Object> buildWorkflowSnapshotPayload(Object workflows, String sessionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> sanitized = new ArrayList<>();
        int count = 0;
        if (workflows instanceof List<?> list) {
            for (Object w : list) {
                if (count >= WORKFLOW_SNAPSHOT_MAX_WORKFLOWS) {
                    break;
                }
                if (w instanceof Map<?, ?>) {
                    sanitized.add(sanitizeWorkflowSnapshotItemForWire(w));
                    count++;
                }
            }
        }
        out.put("workflows", sanitized);
        out.put("session_id", sessionId);
        out.put("kind", "workflow.snapshot");
        return out;
    }

    // ── Helpers ────────────────────────────────────────────────────────

    /** Stringify map keys; pass-through for non-Map inputs. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toStringObjectMap(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
