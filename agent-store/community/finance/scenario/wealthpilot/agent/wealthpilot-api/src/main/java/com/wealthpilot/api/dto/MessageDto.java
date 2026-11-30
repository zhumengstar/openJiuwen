/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import com.fasterxml.jackson.core.type.TypeReference;
import com.wealthpilot.common.json.JsonUtils;
import com.wealthpilot.domain.entity.Message;

import java.util.List;
import java.util.Map;

/**
 * 消息契约 DTO（前端 types.ts ChatMessage：id/session_id/role/content/reasoning/
 * tool_calls/created_at）。
 *
 * <p>tool_calls <b>必须是数组</b>（Python db.py list_messages:
 * {@code d["tool_calls"] = json.loads(d.get("tool_calls") or "[]")}）——实体存 JSON 串，
 * 经 JsonUtils（默认命名策略，内部串专用）解析回数组；解析失败/非数组 → 空数组兜底。</p>
 *
 * @since 0.1.0
 */
public record MessageDto(
        String id,
        String sessionId,
        String role,
        String content,
        String reasoning,
        List<Map<String, Object>> toolCalls,
        String createdAt) {
    private static final TypeReference<List<Map<String, Object>>> TOOL_CALLS_TYPE = new TypeReference<>() {
    };

    /**
     * from.
     *
     * @param message message
     * @return result
     */
    public static MessageDto from(Message message) {
        return new MessageDto(
                message.getId(),
                message.getSessionId(),
                message.getRole(),
                message.getContent(),
                message.getReasoning(),
                parseToolCalls(message.getToolCalls()),
                message.getCreatedAt());
    }

    /**
     * 实体 JSON 串 → 数组；null/空白/坏 JSON/非数组一律空数组（契约：tool_calls 必须是数组）。
     *
     * @param json JSON 串
     * @return tool_calls 数组
     */
    static List<Map<String, Object>> parseToolCalls(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> parsed = JsonUtils.mapper().readValue(json, TOOL_CALLS_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }
}
