/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Deterministic tools used by the DFX-002 concurrency demo. Each tool maps to a trigger
 * token so the mock LLM can route deterministically, keeping concurrency assertions
 * repeatable.
 *
 * <p>Tool set:</p>
 * <ul>
 * <li>{@code echo} — returns immediately, exercises quota release (F-20/F-25).</li>
 * <li>{@code slow_task} — sleeps, occupies quota, exercises throttling 503 (F-10/F-11, P series).</li>
 * <li>{@code confirm_action} — triggers a confirmation interrupt (INPUT_REQUIRED), exercises
 * quota release on interrupt + resume (F-21/F-23/F-24).</li>
 * <li>{@code fail_task} — throws, exercises quota release on failure (F-22).</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class ConcurrencyTools {
    /** Echo Tool name. */
    public static final String ECHO = "echo";

    /** Slow (quota-occupying) Tool name. */
    public static final String SLOW_TASK = "slow_task";

    /** Confirmation-interrupt Tool name. */
    public static final String CONFIRM_ACTION = "confirm_action";

    /** Failing Tool name. */
    public static final String FAIL_TASK = "fail_task";

    /** Delegate (remote sub-agent) Tool name. */
    public static final String DELEGATE = "delegate_subagent";

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyTools.class);

    private ConcurrencyTools() {
    }

    /**
     * Creates the immediate echo Tool.
     *
     * @return echo Tool
     */
    public static Tool echo() {
        return tool(ECHO, "立即回显输入的文本", schema(Map.of("text", stringProperty("要回显的文本")), List.of("text")),
                inputs -> audited(ECHO,
                        Map.of("handledBy", "concurrency-agent", "status", "COMPLETED", "echo",
                                text(inputs.get("text"), ""))));
    }

    /**
     * Creates the slow Tool that sleeps for {@code millis} (default from {@code fallbackMillis}).
     *
     * @param fallbackMillis
     *            sleep duration when the tool input does not specify one
     * @return slow Task Tool
     */
    public static Tool slowTask(long fallbackMillis) {
        return tool(SLOW_TASK, "模拟耗时任务：休眠指定毫秒后返回，用于占用任务额度",
                schema(Map.of("millis", numberProperty("休眠毫秒数")), List.of("millis")), inputs -> {
                    long millis = longValue(inputs.get("millis"), fallbackMillis);
                    try {
                        Thread.sleep(millis);
                    } catch (InterruptedException exception) {
                        throw new IllegalStateException("slow_task interrupted", exception);
                    }
                    return audited(SLOW_TASK, Map.of("handledBy", "concurrency-agent", "status", "COMPLETED",
                            "sleptMs", millis));
                });
    }

    /**
     * Creates the confirmation-interrupt Tool. It returns a deterministic result, but the
     * {@link ConcurrencyInterruptRail.ConfirmationRail} intercepts the call first to require
     * explicit user confirmation, driving the INPUT_REQUIRED state.
     *
     * @return confirm-action Tool
     */
    public static Tool confirmAction() {
        return tool(CONFIRM_ACTION, "执行一个需要用户显式确认的操作",
                schema(Map.of("action", stringProperty("待确认的操作描述")), List.of("action")),
                inputs -> audited(CONFIRM_ACTION, Map.of("handledBy", "concurrency-agent", "status", "CONFIRMED",
                        "action", text(inputs.get("action"), ""))));
    }

    /**
     * Creates the failing Tool that always throws.
     *
     * @return fail Task Tool
     */
    public static Tool failTask() {
        return tool(FAIL_TASK, "模拟任务失败：总是抛出异常",
                schema(Map.of("message", stringProperty("失败原因")), List.of()),
                inputs -> {
                    throw new IllegalStateException(
                            "fail_task 模拟失败: " + text(inputs.get("message"), "unknown"));
                });
    }

    /**
     * Creates the delegate Tool. The {@link ConcurrencyInterruptRail.DelegateRail} intercepts
     * the call first, driving INPUT_REQUIRED(subagent_wait) so the remote sub-agent
     * quota-release/resume path (F-24) can be exercised deterministically.
     *
     * @return delegate Tool
     */
    public static Tool delegate() {
        return tool(DELEGATE, "调用远端 SubAgent 处理（触发 subagent_wait 本地中断，模拟等待远端返回）",
                schema(Map.of("task", stringProperty("委托任务描述")), List.of("task")),
                inputs -> audited(DELEGATE, Map.of("handledBy", "remote-subagent", "status", "COMPLETED",
                        "task", text(inputs.get("task"), ""))));
    }

    private static Tool tool(String name, String description, Map<String, Object> inputParams,
            Function<Map<String, Object>, Object> function) {
        ToolCard card = ToolCard.builder().id(name).name(name).description(description).inputParams(inputParams)
                .build();
        return new LocalFunction(card, function::apply);
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> stringProperty(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, Object> numberProperty(String description) {
        return Map.of("type", "number", "exclusiveMinimum", 0, "description", description);
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).trim();
    }

    private static long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(text(value, String.valueOf(fallback)));
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static Object audited(String toolName, Object result) {
        log.info("CONCURRENCY_DEMO_EXECUTION tool={} result={}", toolName, result);
        return result;
    }
}
