/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步执行结果聚合器：从 DA 事件信封流聚合 DA /run 同源结果
 * （output 取 complete 事件、turnsUsed 计轮次边界事件、usage 累加 turn_usage、code 取 error 事件）。
 *
 * <p>线程纪律：单消费者（同步收集循环）串行回调，不做并发保护。
 * compactionEvents 与 estimatedCostUsd 无 core 事件源，不聚合（偏差见 L2）。</p>
 *
 * @since 0.1.1
 */
public class DaSyncAggregator {
    private final List<Map<String, Object>> toolCalls = new ArrayList<>();
    private String output = "";
    private String error = "";
    private String code = "";
    private String status = "";
    private int turnsUsed;
    private long inputTokens;
    private long outputTokens;

    /**
     * 消费一个事件信封（if-return 链：未知事件不聚合，直接返回）。
     *
     * @param envelope 事件信封
     */
    public void accept(DaEventEnvelope envelope) {
        if ("complete".equals(envelope.event())) {
            acceptComplete(envelope.data());
            return;
        }
        if ("turn".equals(envelope.event())) {
            turnsUsed++;
            return;
        }
        if ("turn_usage".equals(envelope.event())) {
            acceptUsage(envelope.data());
            return;
        }
        if ("error".equals(envelope.event())) {
            acceptError(envelope.data());
            return;
        }
        if ("done".equals(envelope.event())) {
            acceptDone(envelope.data());
        }
    }

    /**
     * 是否已见终态（done）。
     *
     * @return 终态已见返回 true
     */
    public boolean isTerminal() {
        return !status.isEmpty();
    }

    /**
     * 是否失败终态。
     *
     * @return 失败返回 true
     */
    public boolean isFailed() {
        return "failed".equals(status) || "cancelled".equals(status);
    }

    /**
     * 最终输出。
     *
     * @return 输出
     */
    public String getOutput() {
        return output;
    }

    /**
     * 错误文本。
     *
     * @return 错误
     */
    public String getError() {
        return error;
    }

    /**
     * 失败错误码（error 事件信封携带的 ENGINE_xxx，由 DaErrorCodes 单次派生；未见 error 事件为空串）。
     *
     * @return 错误码
     */
    public String getCode() {
        return code;
    }

    /**
     * 轮次数。
     *
     * @return 轮次
     */
    public int getTurnsUsed() {
        return turnsUsed;
    }

    /**
     * 工具调用清单（complete 事件物化）。
     *
     * @return 工具调用
     */
    public List<Map<String, Object>> getToolCalls() {
        return toolCalls;
    }

    /**
     * 用量合计（turn_usage 累加）。
     *
     * @return usage 对象
     */
    public Map<String, Object> getUsage() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("input_tokens", inputTokens);
        usage.put("output_tokens", outputTokens);
        usage.put("total_tokens", inputTokens + outputTokens);
        return usage;
    }

    private void acceptComplete(Object data) {
        if (!(data instanceof Map<?, ?> map)) {
            return;
        }
        if (map.get("output") != null) {
            output = String.valueOf(map.get("output"));
        }
        if (map.get("toolCalls") instanceof List<?> calls) {
            for (Object call : calls) {
                if (call instanceof Map<?, ?> callMap) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    callMap.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    toolCalls.add(copy);
                }
            }
        }
    }

    private void acceptUsage(Object data) {
        if (!(data instanceof Map<?, ?> map) || !(map.get("usage") instanceof Map<?, ?> usage)) {
            return;
        }
        inputTokens += numberOf(usage.get("input_tokens"));
        outputTokens += numberOf(usage.get("output_tokens"));
    }

    private void acceptError(Object data) {
        if (data instanceof Map<?, ?> map && map.get("code") != null) {
            code = String.valueOf(map.get("code"));
        }
    }

    private void acceptDone(Object data) {
        if (data instanceof Map<?, ?> map) {
            status = map.get("status") == null ? "completed" : String.valueOf(map.get("status"));
            if (map.get("error") != null) {
                error = String.valueOf(map.get("error"));
            }
            if (output.isEmpty() && map.get("output") != null) {
                output = String.valueOf(map.get("output"));
            }
        } else {
            status = "completed";
        }
    }

    private static long numberOf(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
