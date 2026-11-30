/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * custom-rest SSE 流断言基建：data: 行解析（对齐前端只读 data: 行）+ 前端事件过滤。
 *
 * @since 0.1.0
 */
final class SseStreams {
    /**
     * 前端事件线名，包括列表展示和单项执行生命周期。
     */
    static final Set<String> FRONTEND_EVENTS = Set.of(
            "think_chunk", "think_end", "todolist_start", "todolist_item", "todolist_end",
            "todo_start", "todo_end", "todo_skipped", "todo_blocked", "interrupt_start", "final_answer_chunk");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SseStreams() {
    }

    /**
     * 提取 SSE 体中全部 data: 行并 JSON 解析（忽略 event: 行，对齐前端 SSETransport）。
     *
     * @param body 完整的 SSE 响应体
     * @return 按接收顺序解析的数据帧列表，无数据时为空列表
     */
    static List<Map<String, Object>> dataFrames(String body) {
        List<Map<String, Object>> frames = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return frames;
        }
        for (String line : body.split("\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            String json = line.substring("data:".length()).trim();
            if (json.isEmpty()) {
                continue;
            }
            try {
                frames.add(MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
                }));
            } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
                throw new IllegalStateException("SSE data 行解析失败: " + json, exception);
            }
        }
        return frames;
    }

    /**
     * 帧内 custom_rsp_data.event（无 custom_rsp_data 的帧返回空字符串）。
     *
     * @param frame 单条已解析的 SSE 数据帧
     * @return 数据帧的事件名称，缺失时为空字符串
     */
    static String eventOf(Map<String, Object> frame) {
        Object custom = frame.get("custom_rsp_data");
        if (custom instanceof Map<?, ?> map && map.get("event") != null) {
            return String.valueOf(map.get("event"));
        }
        return "";
    }

    /**
     * 全部帧的 event 名序列（含 task_*、llm_* 等框架与状态事件，缺失记 "?"）。
     *
     * @param frames 按接收顺序排列的 SSE 数据帧
     * @return 按帧顺序排列的事件名称，缺失项使用问号占位
     */
    static List<String> allEvents(List<Map<String, Object>> frames) {
        return frames.stream().map(frame -> {
            String event = eventOf(frame);
            return !event.isEmpty() ? event : "?";
        }).toList();
    }

    /**
     * 只保留前端 7 事件的名序列（断言主口径——只有自研 rail 发这 7 个名字，确定性序列）。
     *
     * @param frames 按接收顺序排列的 SSE 数据帧
     * @return 按接收顺序筛选的前端交互事件名称
     */
    static List<String> frontendEvents(List<Map<String, Object>> frames) {
        return allEvents(frames).stream().filter(FRONTEND_EVENTS::contains).toList();
    }

    /**
     * 取首个 event==name 的帧的 custom_rsp_data map。
     *
     * @param frames 按接收顺序排列的 SSE 数据帧
     * @param name 工具或前端事件名称
     * @return 首个匹配事件的负载；不存在时抛出断言错误
     */
    static Map<String, Object> firstFrame(List<Map<String, Object>> frames, String name) {
        for (Map<String, Object> frame : frames) {
            if (name.equals(eventOf(frame)) && frame.get("custom_rsp_data") instanceof Map<?, ?> map) {
                Map<String, Object> result = new LinkedHashMap<>();
                map.forEach((key, value) -> result.put(String.valueOf(key), value));
                return result;
            }
        }
        throw new AssertionError("SSE 流中未找到事件 " + name);
    }

    /**
     * custom_rsp_data 的 content 字段（null 归空串）。
     *
     * @param customRspData 前端协议中的事件负载
     * @return 事件正文，缺失时为空字符串
     */
    static String contentOf(Map<String, Object> customRspData) {
        Object content = customRspData.get("content");
        return content == null ? "" : String.valueOf(content);
    }

    static String quote(String value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("quote 序列化失败", exception);
        }
    }
}
