/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * /v1/query SSE 流的终态答案帧判据（A2A 面 E2E 消费）。独立成类＝不受 E2E 类级 env 门控
 * 影响，可被普通单测直锁帧形态。
 *
 * <p>线上行为为 {@code data:data: {...}} 双前缀（runtime 的 toSseData 预置 "data: " 前缀，
 * spring-webmvc 的 SseEmitter 编码再叠一层 "data:"）——判据以第一个 '{' 起解析 JSON，
 * 不依赖前缀与序列化空格形态。</p>
 *
 * <p>判据：type=answer 且 result_type=answer（payload 优先、顶层回退）且 output 为非空
 * 字符串（payload 优先、顶层回退）。error 形态的 answer 帧 result_type=error（鉴权失败/
 * 采样 400 均落此）不得视为完成；结构化 output（非文本）视为未真实完成——本面为简单问答
 * 形态。</p>
 */
final class SseTerminalAnswer {
    private static final ObjectMapper JSON = new ObjectMapper();

    private SseTerminalAnswer() {
    }

    /**
     * 判定 SSE 行序列中是否出现终态答案帧。
     *
     * @param lines 收到的原始 SSE 行
     * @return 任一行为终态答案帧即为 true
     */
    static boolean hasTerminalAnswer(List<String> lines) {
        for (String line : lines) {
            if (isTerminalAnswerLine(line)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判定单行 SSE 是否为终态答案帧（判据见类 javadoc）。
     *
     * @param line 原始 SSE 行（可带任意前缀）
     * @return 终态答案帧为 true；非 JSON 行或不满足判据为 false
     */
    static boolean isTerminalAnswerLine(String line) {
        int start = line.indexOf('{');
        if (start < 0) {
            return false;
        }
        try {
            JsonNode frame = JSON.readTree(line.substring(start));
            JsonNode payload = frame.path("payload");
            String resultType = payload.path("result_type").asText(frame.path("result_type").asText(""));
            JsonNode output = payload.path("output").isTextual() ? payload.path("output")
                    : frame.path("output");
            return "answer".equals(frame.path("type").asText()) && "answer".equals(resultType)
                    && output.isTextual() && !output.asText().isEmpty();
        } catch (JsonProcessingException ex) {
            return false;
        }
    }
}
