/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.da.ownstore.DaWorkflowLogRow;
import com.openjiuwen.service.spec.dto.QueryChunk;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * chunk→workflow_logs 事件行映射（FEAT-069 §5.2）。
 *
 * <p>词汇按翻译泵实证（DaEventTranslator:99-224）：外层
 * {@code QueryChunk.getType()}（TYPE_ERROR/TYPE_INTERRUPT/TYPE_CHUNK…），
 * TYPE_CHUNK 时 {@code getData()} 为 {@code {type,index,payload}} Map，
 * 内层 type 词汇含 answer/llm_reasoning/llm_output/tool_call/tool_result
 * 等；context.compression_state 不落 logs（会话记忆观察者消费）。未知
 * 内层 type 照原样记录（前向兼容，不丢弃）。</p>
 *
 * <p>载荷 JSON 写入前消毒：剔除 NUL 与孤立代理对（PG TEXT/JSONB 均拒
 * 收——TS session-memory.ts:10 实证），毒行防线在源头不在 SQL 层。</p>
 *
 * @since 0.1.4
 */
public class DaChunkEventMapper {
    /** 会话记忆观察者消费的压缩状态 chunk（不落 logs）。 */
    public static final String COMPRESSION_STATE_TYPE = "context.compression_state";

    /** 单 Agent 路径的行作者标识（TS 013 agent_id NOT NULL——主 Agent 口径）。 */
    public static final String MAIN_AGENT_ID = "main";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 映射一个 chunk 为事件行（不映射的 chunk 返回空）。
     *
     * @param chunk 规范化 chunk
     * @param workflowId 所属 workflows 行 id
     * @return 事件行（TYPE_CHUNK 外层类型与 compression_state 返回空）
     */
    public Optional<DaWorkflowLogRow> map(final QueryChunk chunk, final String workflowId) {
        if (chunk == null || chunk.getData() == null) {
            return Optional.empty();
        }
        if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            return Optional.of(DaWorkflowLogRow.of(workflowId, MAIN_AGENT_ID, "error",
                    toJson(Map.of("message", String.valueOf(chunk.getData()))).orElse(null), null));
        }
        if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
            return Optional.of(DaWorkflowLogRow.of(workflowId, MAIN_AGENT_ID, "interaction",
                    toJson(Map.of("payload", chunk.getData())).orElse(null), null));
        }
        if (!(chunk.getData() instanceof Map<?, ?> data)) {
            return Optional.empty();
        }
        Object innerType = data.get("type");
        if (!(innerType instanceof String eventType) || COMPRESSION_STATE_TYPE.equals(eventType)) {
            return Optional.empty();
        }
        // 交互事件的内层到达形态（a2a ConfirmationWire 线形态）——归一
        // canonical interaction（同一语义一个记录身份，不随传输形态分叉）
        String canonical = "__interaction__".equals(eventType) ? "interaction" : eventType;
        Integer turn = data.get("index") instanceof Number number ? number.intValue() : null;
        Object payload = data.get("payload");
        return Optional.of(new DaWorkflowLogRow(java.util.UUID.randomUUID().toString(),
                workflowId, MAIN_AGENT_ID, null, turn,
                sanitize(canonical).orElse(null),
                extractToolName(eventType, payload).flatMap(DaChunkEventMapper::sanitize)
                        .orElse(null),
                toJson(payload).flatMap(DaChunkEventMapper::sanitize).orElse(null),
                null, null, extractTokensIn(eventType, payload).orElse(null),
                extractTokensOut(eventType, payload).orElse(null)));
    }

    /**
     * 内层事件类型读取（skill 遥测等消费面的共通入口）。
     *
     * @param chunk chunk
     * @return 内层 type（非 TYPE_CHUNK/无内层 type 为空）
     */
    public Optional<String> innerType(final QueryChunk chunk) {
        if (chunk == null || !(chunk.getData() instanceof Map<?, ?> data)) {
            return Optional.empty();
        }
        return data.get("type") instanceof String type ? Optional.of(type) : Optional.empty();
    }

    /**
     * 内层 payload 读取（skill 名提取等消费面）。
     *
     * @param chunk chunk
     * @return payload 对象（无为空）
     */
    public Optional<Object> innerPayload(final QueryChunk chunk) {
        if (chunk == null || !(chunk.getData() instanceof Map<?, ?> data)) {
            return Optional.empty();
        }
        return Optional.ofNullable(data.get("payload"));
    }

    private static java.util.Optional<Integer> extractTokensIn(final String eventType,
            final Object payload) {
        // 生产者词汇（ReActAgent/DaEventTranslator.appendUsage 实证）：
        // usage_metadata.prompt_tokens / completion_tokens
        return "llm_usage".equals(eventType) && payload instanceof Map<?, ?> map
                && map.get("usage_metadata") instanceof Map<?, ?> usage
                && usage.get("prompt_tokens") instanceof Number tokens
                ? java.util.Optional.of(tokens.intValue()) : java.util.Optional.empty();
    }

    private static java.util.Optional<Integer> extractTokensOut(final String eventType,
            final Object payload) {
        return "llm_usage".equals(eventType) && payload instanceof Map<?, ?> map
                && map.get("usage_metadata") instanceof Map<?, ?> usage
                && usage.get("completion_tokens") instanceof Number tokens
                ? java.util.Optional.of(tokens.intValue()) : java.util.Optional.empty();
    }

    private static java.util.Optional<String> extractToolName(final String eventType,
            final Object payload) {
        if (!("tool_call".equals(eventType) || "tool_result".equals(eventType))) {
            return java.util.Optional.empty();
        }
        if (payload instanceof Map<?, ?> map) {
            Object candidate = map.get("tool_name");
            if (!(candidate instanceof String bySnake) || bySnake.isBlank()) {
                candidate = map.get("toolName");
            }
            if (candidate instanceof String byCamel && !byCamel.isBlank()) {
                return java.util.Optional.of(byCamel);
            }
        }
        return java.util.Optional.empty();
    }

    private static java.util.Optional<String> toJson(final Object value) {
        if (value == null) {
            return java.util.Optional.empty();
        }
        try {
            // 序列化前递归消毒：Jackson 会把字面 NUL 转义成 \u0000（PG jsonb
            // 拒收该转义）——序列化后 sanitize 抓不到；故在入参对象树上先行剥除
            return java.util.Optional.of(MAPPER.writeValueAsString(sanitizeTree(value)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return java.util.Optional.ofNullable(sanitize(String.valueOf(value)).orElse(null));
        }
    }

    /**
     * 对象树递归消毒（Map/List/String 深度剥除 NUL 与孤立代理对）。
     *
     * @param value 原值
     * @return 消毒后的等价树
     */
    public static Object sanitizeTree(final Object value) {
        if (value instanceof String text) {
            return sanitize(text).orElse(text);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new java.util.LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(
                    k instanceof String s ? sanitize(s).orElse(s) : k, sanitizeTree(v)));
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            // 数组面经反射承载（char[]/Object[] 等任意数组——先例
            // readTextArray；不落数组类型字面）
            int length = java.lang.reflect.Array.getLength(value);
            java.util.List<Object> copy = new java.util.ArrayList<>(length);
            for (int index = 0; index < length; index++) {
                Object element = java.lang.reflect.Array.get(value, index);
                copy.add(element instanceof Character c
                        ? sanitize(String.valueOf(c)).orElse(String.valueOf(c)) : sanitizeTree(element));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            java.util.List<Object> copy = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(sanitizeTree(item));
            }
            return copy;
        }
        return value;
    }

    /**
     * PG 载体消毒：剔除 NUL 字节与孤立 UTF-16 代理对（TEXT 与 JSONB 列
     * 共同限制）。
     *
     * @param text 原文本
     * @return 消毒后文本
     */
    public static java.util.Optional<String> sanitize(final String text) {
        if (text == null) {
            return java.util.Optional.empty();
        }
        StringBuilder safe = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\u0000') {
                continue;
            }
            if (Character.isHighSurrogate(current)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    safe.append(current).append(text.charAt(i + 1));
                    i++;
                }
                continue;
            }
            if (Character.isLowSurrogate(current)) {
                continue;
            }
            safe.append(current);
        }
        return java.util.Optional.of(safe.toString());
    }
}
