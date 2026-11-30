/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * A2A 驱动的归一化结果：Task 终态 + 原始 SSE 事件 + taskId，并提取最终文本
 * （供 F 族「sandbox unavailable 前缀」等工具结果文案断言）。
 *
 * @since 0.1.2
 */
public final class DriveResult {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TaskState state;
    private final int statusCode;
    private final List<String> events;
    private final String taskId;

    public DriveResult(TaskState state, int statusCode, List<String> events, String taskId) {
        this.state = state;
        this.statusCode = statusCode;
        this.events = events;
        this.taskId = taskId;
    }

    public TaskState state() {
        return state;
    }

    public int statusCode() {
        return statusCode;
    }

    public List<String> events() {
        return events;
    }

    public String taskId() {
        return taskId;
    }

    /**
     * 拼接 SSE artifactUpdate 中所有 text part（用于工具结果文案断言）。
     *
     * @return 按出现顺序拼接的文本，用换行分隔
     */
    public String allText() {
        List<String> texts = new ArrayList<>();
        for (String payload : events) {
            texts.addAll(extractTexts(payload));
        }
        return String.join("\n", texts);
    }

    private List<String> extractTexts(String payload) {
        List<String> texts = new ArrayList<>();
        JsonNode event;
        try {
            event = MAPPER.readTree(payload);
        } catch (JsonProcessingException ignored) {
            return texts;
        }
        JsonNode artifact = event.path("result").path("artifactUpdate").path("artifact");
        if (artifact.isMissingNode() || artifact.isNull()) {
            return texts;
        }
        JsonNode parts = artifact.path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                if (part.path("text").isTextual()) {
                    texts.add(part.path("text").asText());
                }
            }
        }
        return texts;
    }

    /**
     * Task 终态枚举。
     */
    public enum TaskState {
        COMPLETED, INPUT_REQUIRED, FAILED, CANCELED, REJECTED, UNKNOWN
    }
}