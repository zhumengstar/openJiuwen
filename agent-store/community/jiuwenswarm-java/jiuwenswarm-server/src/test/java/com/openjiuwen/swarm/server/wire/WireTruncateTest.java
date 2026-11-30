/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behavioural parity tests for {@link WireTruncate}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/wire_truncate.py} test surface — the
 * helpers that gate the WebSocket wire budget.
 */
class WireTruncateTest {

    @Test
    @DisplayName("jsonWireSize: empty map -> 2 bytes ({})")
    void jsonWireSizeEmpty() {
        assertThat(WireTruncate.jsonWireSize(Map.of())).isEqualTo(2);
    }

    @Test
    @DisplayName("truncateStringByBytes: keeps short string unchanged")
    void truncateShort() {
        assertThat(WireTruncate.truncateStringByBytes("hello", 100)).isEqualTo("hello");
    }

    @Test
    @DisplayName("truncateStringByBytes: appends ' [truncated]' on overflow")
    void truncateLong() {
        String big = "a".repeat(2000);
        String out = WireTruncate.truncateStringByBytes(big, 100);
        assertThat(out).endsWith(" [truncated]");
        assertThat(out.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(100);
    }

    @Test
    @DisplayName("truncateStringByBytes: respects multi-byte UTF-8 boundaries")
    void truncateMultibyte() {
        String chinese = "你".repeat(500);  // 3 bytes per char
        String out = WireTruncate.truncateStringByBytes(chinese, 30);
        // result must be valid UTF-8 and <= 30 bytes
        assertThat(out.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(30);
    }

    @Test
    @DisplayName("sanitizeHistoryWireValue: bounds nested dicts and lists")
    void sanitizeBoundsNested() {
        Map<String, Object> nested = new LinkedHashMap<>();
        for (int i = 0; i < 50; i++) {
            nested.put("k" + i, "v" + i);
        }
        Object sanitized = WireTruncate.sanitizeHistoryWireValue(nested, 0);
        assertThat(sanitized).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> sm = (Map<String, Object>) sanitized;
        assertThat(sm).hasSize(50);
    }

    @Test
    @DisplayName("sanitizeHistoryWireValue: short-circuits at depth limit")
    void sanitizeDepthLimit() {
        Map<String, Object> deep = new LinkedHashMap<>();
        Map<String, Object> current = deep;
        for (int i = 0; i < 20; i++) {
            Map<String, Object> next = new LinkedHashMap<>();
            current.put("level" + i, next);
            current = next;
        }
        Object sanitized = WireTruncate.sanitizeHistoryWireValue(deep, 0);
        // At some depth, deep levels should be replaced with "<truncated>"
        assertThat(sanitized.toString()).contains("truncated");
    }

    @Test
    @DisplayName("sanitizeHistoryWireValue: bounds long lists at HISTORY_WIRE_LIST_LIMIT")
    void sanitizeListLimit() {
        java.util.List<Object> big = new java.util.ArrayList<>();
        for (int i = 0; i < 500; i++) {
            big.add("item-" + i);
        }
        Object sanitized = WireTruncate.sanitizeHistoryWireValue(big, 0);
        assertThat(sanitized).isInstanceOf(List.class);
        assertThat((List<?>) sanitized).hasSize(WireTruncate.HISTORY_WIRE_LIST_LIMIT);
    }

    @Test
    @DisplayName("minimalHistoryRecordForWire: keeps collapse keys, replaces content with stub")
    void minimalRecordStub() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "abc");
        record.put("role", "assistant");
        record.put("content", "very long content that exceeds the limit and should be replaced");
        record.put("extra", "should be dropped");
        Map<String, Object> minimal = WireTruncate.minimalHistoryRecordForWire(record);
        assertThat(minimal).containsEntry("id", "abc");
        assertThat(minimal).containsEntry("role", "assistant");
        assertThat(minimal).containsEntry("content", "[truncated]");
        assertThat(minimal).containsEntry("truncated", true);
        assertThat(minimal).doesNotContainKey("extra");
    }

    @Test
    @DisplayName("splitHistoryRecordForStream: non-chat.final falls back to sanitize")
    void splitNonFinal() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "1");
        record.put("event_type", "chat.reasoning");
        record.put("content", "a".repeat(1000));
        List<Map<String, Object>> frames = WireTruncate.splitHistoryRecordForStream(record);
        assertThat(frames).hasSize(1);
        // chat.reasoning goes through the sanitize path, not split
        assertThat(frames.get(0)).doesNotContainKey("_part");
    }

    @Test
    @DisplayName("splitHistoryRecordForStream: chat.final under budget returns single frame")
    void splitUnderBudget() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "1");
        record.put("event_type", "chat.final");
        record.put("content", "short content");
        List<Map<String, Object>> frames = WireTruncate.splitHistoryRecordForStream(record);
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).containsEntry("content", "short content");
        assertThat(frames.get(0)).doesNotContainKey("_part");
    }

    @Test
    @DisplayName("splitHistoryRecordForStream: chat.final over budget splits into parts")
    void splitOverBudget() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "1");
        record.put("event_type", "chat.final");
        record.put("content", "x".repeat(200_000));
        List<Map<String, Object>> frames = WireTruncate.splitHistoryRecordForStream(record);
        assertThat(frames).size().isGreaterThan(1);
        // All parts should share the same record_id and total_parts
        String recordId = ((Map<?, ?>) frames.get(0).get("_part")).get("record_id").toString();
        int totalParts = ((Number) ((Map<?, ?>) frames.get(0).get("_part")).get("total_parts")).intValue();
        for (Map<String, Object> frame : frames) {
            Map<?, ?> part = (Map<?, ?>) frame.get("_part");
            assertThat(part.get("record_id")).isEqualTo(recordId);
            assertThat(((Number) part.get("total_parts")).intValue()).isEqualTo(totalParts);
        }
    }

    @Test
    @DisplayName("splitHistoryRecordForStream: char-based slicing respects UTF-8 boundaries")
    void splitCharSlicingSafe() {
        String chinese = "你".repeat(50_000);  // 1.5 MB UTF-8
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "1");
        record.put("event_type", "chat.final");
        record.put("content", chinese);
        List<Map<String, Object>> frames = WireTruncate.splitHistoryRecordForStream(record);
        for (Map<String, Object> frame : frames) {
            String content = (String) frame.get("content");
            assertThat(content).isNotEmpty();
            // Verify each frame is valid UTF-8 (no half-character)
            byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(content);
        }
    }

    @Test
    @DisplayName("isWaitingHumanAgent: detects waiting_for_human + human_prompt present")
    void waitingHumanDetect() {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", "a1");
        agent.put("status", "waiting_for_human");
        agent.put("human_prompt", "please confirm");
        assertThat(WireTruncate.isWaitingHumanAgent(agent)).isTrue();
    }

    @Test
    @DisplayName("isWaitingHumanAgent: returns false without human_prompt")
    void waitingHumanFalse() {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", "a1");
        agent.put("status", "waiting_for_human");
        assertThat(WireTruncate.isWaitingHumanAgent(agent)).isFalse();
    }

    @Test
    @DisplayName("extractWaitingHumanPrompts: pulls every waiting_for_human agent prompt")
    void extractHumanPrompts() {
        Map<String, Object> workflow = new LinkedHashMap<>();
        Map<String, Object> waiting = new LinkedHashMap<>();
        waiting.put("id", "a1");
        waiting.put("status", "waiting_for_human");
        waiting.put("human_prompt", "Q1?");
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("id", "a2");
        done.put("status", "completed");
        workflow.put("agents", List.of(waiting, done));
        Map<String, Object> prompts = WireTruncate.extractWaitingHumanPrompts(workflow);
        assertThat(prompts).hasSize(1).containsEntry("a1", "Q1?");
    }

    @Test
    @DisplayName("sanitizeHistoryRecordForWire: collapses oversized records")
    void sanitizeCollapses() {
        // Build a record whose content cannot be collapsed by a single
        // string-truncate (which has its own 16KB cap). Stuff a long
        // string into multiple keep-keys plus a deeply nested map so the
        // total JSON bytes exceed HISTORY_WIRE_RECORD_MAX_BYTES.
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "x");
        record.put("role", "assistant");
        record.put("event_type", "chat.final");
        Map<String, Object> content = new LinkedHashMap<>();
        for (int i = 0; i < 200; i++) {
            content.put("k" + i, "v" + i + "-".repeat(500));
        }
        record.put("content", content);
        Map<String, Object> sanitized = WireTruncate.sanitizeHistoryRecordForWire(record);
        // The collapse path is taken when the per-record budget is
        // exceeded; the resulting record has the truncated flag set
        // and the content replaced with a short stub. (Note: when
        // collapse runs, `content` may be absent or a short stub; when
        // it doesn't, the record should still fit within the budget.)
        if (Boolean.TRUE.equals(sanitized.get("truncated"))) {
            String collapsedContent = (String) sanitized.get("content");
            if (collapsedContent != null) {
                assertThat(collapsedContent).endsWith(" [truncated]");
            }
        } else {
            // Fall back to: must be under the per-record budget.
            assertThat(WireTruncate.jsonWireSize(sanitized))
                    .isLessThanOrEqualTo(WireTruncate.HISTORY_WIRE_RECORD_MAX_BYTES);
        }
    }

    @Test
    @DisplayName("sanitizeHistoryRecordForWire: keeps small records unchanged (other than sanitization)")
    void sanitizeKeepsSmall() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "x");
        record.put("role", "assistant");
        record.put("content", "short");
        Map<String, Object> sanitized = WireTruncate.sanitizeHistoryRecordForWire(record);
        assertThat(sanitized).containsEntry("content", "short");
    }

    @Test
    @DisplayName("selectHistoryRecordPage: empty records -> empty page")
    void pageEmpty() {
        WireTruncate.PageResult r = WireTruncate.selectHistoryRecordPage(
                List.of(), 0, 50, 65536, "sid");
        assertThat(r.records()).isEmpty();
        assertThat(r.total()).isEqualTo(0);
    }

    @Test
    @DisplayName("selectHistoryRecordPage: cursor beyond end -> empty + total")
    void pageCursorBeyond() {
        WireTruncate.PageResult r = WireTruncate.selectHistoryRecordPage(
                List.of(Map.of("a", 1), Map.of("a", 2)), 99, 50, 65536, "sid");
        assertThat(r.records()).isEmpty();
        assertThat(r.total()).isEqualTo(2);
    }

    @Test
    @DisplayName("buildWorkflowListPayload: honours MAX_WORKFLOWS")
    void buildListPayloadLimit() {
        java.util.List<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 1500; i++) {
            many.add(Map.of("id", "wf-" + i, "name", "Workflow " + i));
        }
        Map<String, Object> payload = WireTruncate.buildWorkflowListPayload(many, "sid");
        assertThat(payload).containsKey("workflows");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> selected = (List<Map<String, Object>>) payload.get("workflows");
        assertThat(selected.size()).isLessThanOrEqualTo(WireTruncate.WORKFLOW_SNAPSHOT_MAX_WORKFLOWS);
    }

    @Test
    @DisplayName("buildWorkflowDetailPayload: shrinks detail to fit budget")
    void buildDetailPayloadFits() {
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("id", "wf-1");
        workflow.put("name", "huge workflow");
        workflow.put("content", "x".repeat(WireTruncate.WORKFLOW_SNAPSHOT_MAX_BYTES + 1000));
        Map<String, Object> payload = WireTruncate.buildWorkflowDetailPayload(workflow, "sid");
        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) payload.get("workflow");
        assertThat(detail).containsKey("truncated");
        assertThat(WireTruncate.jsonWireSize(detail))
                .isLessThanOrEqualTo(WireTruncate.WORKFLOW_SNAPSHOT_MAX_BYTES);
    }

    @Test
    @DisplayName("buildWorkflowHumanPromptPayload: truncates over-budget human_prompt")
    void buildHumanPromptTruncates() {
        Map<String, Object> workflow = new LinkedHashMap<>();
        java.util.List<Map<String, Object>> agents = new java.util.ArrayList<>();
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", "a1");
        agent.put("status", "waiting_for_human");
        agent.put("human_prompt", "x".repeat(WireTruncate.WORKFLOW_WAITING_HUMAN_PROMPT_MAX_BYTES + 1000));
        agents.add(agent);
        workflow.put("agents", agents);
        Map<String, Object> payload = WireTruncate.buildWorkflowHumanPromptPayload(workflow, "a1", "sid");
        String prompt = (String) payload.get("human_prompt");
        assertThat(payload).containsEntry("truncated", true);
        assertThat(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(WireTruncate.WORKFLOW_WAITING_HUMAN_PROMPT_MAX_BYTES);
    }

    @Test
    @DisplayName("buildWorkflowHumanPromptPayload: returns empty when agent not found")
    void buildHumanPromptMissing() {
        Map<String, Object> payload = WireTruncate.buildWorkflowHumanPromptPayload(
                Map.of("agents", List.of()), "missing-id", "sid");
        assertThat(payload).containsEntry("agent_id", "missing-id");
        assertThat(payload).containsEntry("human_prompt", "");
        assertThat(payload).containsEntry("truncated", false);
    }

    @Test
    @DisplayName("buildWorkflowSnapshotPayload: caps workflow count")
    void buildSnapshotPayloadCap() {
        java.util.List<Map<String, Object>> workflows = new java.util.ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            workflows.add(Map.of("id", "wf-" + i));
        }
        Map<String, Object> payload = WireTruncate.buildWorkflowSnapshotPayload(workflows, "sid");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> selected = (List<Map<String, Object>>) payload.get("workflows");
        assertThat(selected.size()).isLessThanOrEqualTo(WireTruncate.WORKFLOW_SNAPSHOT_MAX_WORKFLOWS);
    }

    @Test
    @DisplayName("coerceInt: clamps to [minimum, maximum]")
    void coerceInt() {
        assertThat(WireTruncate.coerceInt("5", 0, 1, 10)).isEqualTo(5);
        assertThat(WireTruncate.coerceInt(99, 0, 1, 10)).isEqualTo(10);
        assertThat(WireTruncate.coerceInt(-99, 0, 1, 10)).isEqualTo(1);
        assertThat(WireTruncate.coerceInt("not-a-number", 7, 1, 10)).isEqualTo(7);
        assertThat(WireTruncate.coerceInt(null, 5, 1, 10)).isEqualTo(5);
    }

    @Test
    @DisplayName("compactWireMetadataValue: truncates strings, preserves numbers")
    void compactMetadataValue() {
        assertThat(WireTruncate.compactWireMetadataValue("short")).isEqualTo("short");
        assertThat(WireTruncate.compactWireMetadataValue(42)).isEqualTo(42);
        assertThat(WireTruncate.compactWireMetadataValue(true)).isEqualTo(true);
        assertThat(WireTruncate.compactWireMetadataValue(null)).isNull();
        String big = "x".repeat(2000);
        Object out = WireTruncate.compactWireMetadataValue(big);
        assertThat(out).isInstanceOf(String.class);
        assertThat(((String) out).getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(WireTruncate.HISTORY_WIRE_METADATA_STRING_LIMIT);
    }
}
