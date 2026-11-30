/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.InterruptEvent;
import com.wealthpilot.agent.model.RawEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import com.wealthpilot.common.json.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SDK stream chunk → WealthPilot {@link AgentEvent} 映射（移植 Python backend/app/agent/sse.py
 * 的 {@code map_chunk}，并按 spike 锁定的 task-loop payload 键修正）。
 *
 * <p><b>SDK 0.1.15</b>：OUTPUT 模式流的元素类型从 TraceSchema 换成 {@link OutputSchema}
 * （type/payload 结构不变，字节码实证：ToolTrackingRail 写 {@code new OutputSchema("tool_call"|
 * "tool_result", payload)}，ReActAgent 逐 chunk 写 llm_output/llm_reasoning/llm_usage，
 * 终局 writeStreamResult 写 {@code OutputSchema("answer", {result_type, output, state})}）。
 * TraceSchema / 裸 Map 分支为前向兼容兜底。</p>
 *
 * <p>映射表：</p>
 * <ul>
 * <li>{@code llm_output} → text{content}（空文本帧过滤）</li>
 * <li>{@code llm_reasoning} → reasoning{content}（空文本帧过滤）</li>
 * <li>{@code tool_call} → tool_call{tool:{phase:start,name,args}}（arguments 二次 JSON 解析；
 * 0.1.15 入参键为 tool_args，兼容 arguments）</li>
 * <li>{@code tool_result} → tool_call{tool:{phase:end,name,preview=str(result) 截 2000}}
 * （0.1.15 结果键为 content，兼容 result/error）</li>
 * <li>{@code answer}/{@code message} → 取 output（answer 为 task-loop 终局信封
 * {@code payload.output.rounds[last]}，0.1.15 为 flat {@code payload.{result_type,output}}），
 * result_type=interrupt → interrupt，否则 → final（覆盖语义）</li>
 * <li>{@code error} → error{...}</li>
 * <li>{@code llm_usage} / {@code controller_output} → 忽略（后者与 llm 帧重复，spike 结论）</li>
 * <li>未知类型 → 透传 RawEvent{type:ctype,data:payload}（前向兼容）</li>
 * </ul>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class AgentEventMapper {
    /**
     * tool_result preview 截断长度（Python ToolTrackingRail: str(result)[:2000]）
     */
    static final int PREVIEW_MAX = 2000;

    /**
     * map.
     *
     * @param chunk chunk
     * @return result
     */

    @SuppressWarnings("unchecked")
    public Optional<AgentEvent> map(Object chunk) {
        String ctype;
        Map<String, Object> payload;
        if (chunk instanceof OutputSchema schema) {
            ctype = schema.getType();
            payload = asMap(schema.getPayload());
        } else if (chunk instanceof TraceSchema trace) {
            // 0.1.14 形态，前向兼容兜底
            ctype = trace.getType();
            payload = asMap(trace.getPayload());
        } else if (chunk instanceof Map<?, ?> raw) {
            // 未包装的裸 Map（兜底）：type 键出列，其余为 payload
            Map<String, Object> copy = new LinkedHashMap<>();
            raw.forEach((k, v) -> {
                if (!"type".equals(String.valueOf(k))) {
                    copy.put(String.valueOf(k), v);
                }
            });
            ctype = raw.get("type") == null ? null : String.valueOf(raw.get("type"));
            payload = copy;
        } else {
            return Optional.empty();
        }
        if (ctype == null || ctype.isBlank()) {
            return Optional.empty();
        }

        switch (ctype) {
            case "llm_output" -> {
                return text(content(payload), "text");
            }
            case "llm_reasoning" -> {
                return text(content(payload), "reasoning");
            }
            case "tool_call" -> {
                return Optional.of(toolStart(payload));
            }
            case "tool_result" -> {
                return Optional.of(toolEnd(payload));
            }
            case "answer", "message" -> {
                return Optional.ofNullable(finalOrInterrupt(payload));
            }
            case "error" -> {
                return Optional.of(error(payload));
            }
            case "llm_usage", "controller_output" -> {
                // llm_usage 不透传（对齐 Python map_chunk→None）；controller_output 与 llm 帧重复，忽略
                return Optional.empty();
            }
            default -> {
                // 未知类型带 payload → 透传（前向兼容，对齐 Python 兜底 {"type":ctype,"data":out}）
                RawEvent raw = new RawEvent();
                raw.setType(ctype);
                raw.setData(payload);
                return Optional.of(raw);
            }
        }
    }

    // ---------- text / reasoning ----------

    /**
     * Python: text = out.get("content") or out.get("text") or ""; 空帧过滤（return ... if text else None）
     *
     * @param content content
     * @param type type
     * @return result
     */
    private Optional<AgentEvent> text(String content, String type) {
        if (content == null || content.isEmpty()) {
            return Optional.empty();
        }
        if ("reasoning".equals(type)) {
            ReasoningEvent e = new ReasoningEvent();
            e.setType("reasoning");
            e.setText(content);
            return Optional.of(e);
        }
        TextEvent e = new TextEvent();
        e.setType("text");
        e.setText(content);
        return Optional.of(e);
    }

    private String content(Map<String, Object> payload) {
        // 0.1.15 llm_output 用 content；llm_reasoning 用 llm_reasoning 键（兼容 text）
        Object c = payload.get("content");
        if (c == null) {
            c = payload.get("text");
        }
        if (c == null) {
            c = payload.get("llm_reasoning");
        }
        return c == null ? "" : String.valueOf(c);
    }

    // ---------- tool_call ----------

    private AgentEvent toolStart(Map<String, Object> payload) {
        ToolCallEvent e = new ToolCallEvent();
        e.setType("tool_call");
        e.setPhase("start");
        e.setName(str(payload.get("tool_name")));

        // 0.1.15 入参键为 tool_args（0.1.14 为 arguments），双键兼容
        Object args = payload.get("arguments");
        if (args == null) {
            args = payload.get("tool_args");
        }
        e.setArgs(parseArgs(args));
        return e;
    }

    private AgentEvent toolEnd(Map<String, Object> payload) {
        ToolCallEvent e = new ToolCallEvent();
        e.setType("tool_call");
        e.setPhase("end");
        e.setName(str(payload.get("tool_name")));

        // 0.1.15 结果键为 content（0.1.14 为 result/error），三键兼容
        Object result = payload.get("result");
        if (result == null) {
            result = payload.get("error");
        }
        if (result == null) {
            result = payload.get("content");
        }
        e.setPreview(result == null ? "" : truncate(String.valueOf(result), PREVIEW_MAX));
        return e;
    }

    /**
     * arguments 是 JSON 字符串（spike 锁定），二次解析为 Map；失败/非字符串则原样返回。
     *
     * @param arguments arguments
     * @return result
     */
    private Object parseArgs(Object arguments) {
        if (arguments instanceof Map<?, ?> || arguments == null) {
            return arguments;
        }
        if (arguments instanceof String s) {
            if (s.isBlank()) {
                return s;
            }
            try {
                return JsonUtils.toMap(s);
            } catch (RuntimeException ex) {
                return s;
            }
        }
        return arguments;
    }

    // ---------- answer / message（终局）----------

    /**
     * 终局事件：result_type=interrupt → InterruptEvent，否则 → FinalEvent（覆盖语义）。
     * 兼容两种载体：flat（Python message: payload.{result_type,output}；0.1.15 的
     * answer 信封同为 flat）与 nested（0.1.14 Java task-loop answer 信封:
     * payload.output.rounds[last].{result_type,output}，spike 锁定）。
     *
     * @param payload payload
     * @return result
     */
    private AgentEvent finalOrInterrupt(Map<String, Object> payload) {
        Object output = payload.get("output");
        String resultType = null;
        String outputText = null;
        if (output instanceof Map<?, ?> outMap) {
            Object rounds = outMap.get("rounds");
            if (rounds instanceof List<?> list && !list.isEmpty()) {
                Object last = list.get(list.size() - 1);
                if (last instanceof Map<?, ?> round) {
                    resultType = strOrNull(round.get("result_type")).orElse(null);
                    outputText = strOrNull(round.get("output")).orElse(null);
                }
            }
            if (resultType == null) {
                resultType = strOrNull(outMap.get("result_type")).orElse(null);
            }
            if (outputText == null) {
                outputText = strOrNull(outMap.get("output")).orElse(null);
            }
        } else {
            resultType = strOrNull(payload.get("result_type")).orElse(null);
            outputText = output == null ? null : String.valueOf(output);
        }
        if ("interrupt".equals(resultType)) {
            InterruptEvent e = new InterruptEvent();
            e.setType("interrupt");
            e.setContent(outputText);
            return e;
        }
        FinalEvent e = new FinalEvent();
        e.setType("final");
        e.setContent(outputText);
        return e;
    }

    // ---------- error ----------

    private AgentEvent error(Map<String, Object> payload) {
        ErrorEvent e = new ErrorEvent();
        e.setType("error");
        Object msg = payload.get("error");
        if (msg == null) {
            msg = payload.get("message");
        }
        if (msg == null) {
            msg = payload.get("content");
        }
        e.setError(msg != null ? String.valueOf(msg) : safeJson(payload));
        return e;
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object payload) {
        if (payload instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        if (payload == null) {
            return Map.of();
        }
        return Map.of("value", payload);
    }

    private String safeJson(Object value) {
        try {
            return JsonUtils.writeValueAsString(value);
        } catch (RuntimeException e) {
            return String.valueOf(value);
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Optional<String> strOrNull(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
