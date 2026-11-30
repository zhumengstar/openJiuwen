/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.List;
import java.util.Map;

/**
 * env_act 工具——ALFWorld 环境动作入口（RevisitBench 唯一工具面）。
 *
 * <p>语义对齐 bench 工具纪律：错误是数据不是异常（模型可读 error
 * 自纠）。步计数与终态（done/won）由 {@link #lastResult()} 暴露给
 * 编排层——episode 级指标（步数/成败）的工具侧真源。
 *
 * @since 2026-09
 */
final class AlfworldEnvActTool extends Tool {
    private final AlfworldBridge bridge;
    private final java.util.List<String> actionLog =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private final java.util.List<String> obsLog =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private final java.util.concurrent.atomic.AtomicInteger steps =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger errors =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger attempts =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile StepOutcome last;

    /** 回调串行化锁（世界本被桥串行——锁零吞吐代价；R2-2 治 last 乱序）。 */
    private final Object invokeLock = new Object();

    AlfworldEnvActTool(final AlfworldBridge bridge) {
        super(ToolCard.builder().id("env_act").name("env_act")
                .description("Execute one action in the household simulator "
                        + "(ALFWorld). Examples: 'go to cabinet 1', "
                        + "'open cabinet 1', 'take bowl 1 from countertop 1', "
                        + "'use desklamp 1', 'look', 'inventory'. "
                        + "Returns the new observation.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "action", Map.of("type", "string",
                                        "description", "One command, e.g. "
                                                + "'go to cabinet 1'")),
                        "required", List.of("action")))
                .build());
        this.bridge = bridge;
    }

    @Override
    public Object invoke(final Map<String, Object> args,
            final Map<String, Object> kwargs) {
        String action = String.valueOf(args.getOrDefault("action", ""));
        if (action.isBlank()) {
            return Map.of("error", "action is required, e.g. 'go to cabinet 1'");
        }
        synchronized (invokeLock) {
            try {
                AlfworldBridge.StepResult r = bridge.step(action);
                int step = steps.incrementAndGet();
                actionLog.add(action);
                obsLog.add(r.obs());
                last = new StepOutcome(step, r.done(), r.won());
                return Map.of("obs", r.obs(), "done", r.done(),
                        "won", r.won());
            } catch (java.io.IOException e) {
                errors.incrementAndGet();
                return Map.of("error", "environment failed: "
                        + String.valueOf(e.getMessage()));
            } finally {
                attempts.incrementAndGet();
            }
        }
    }

    /**
     * 环境错误计数（prereg §四：桥故障 episode 记 ERROR 不入指标分母）。
     *
     * @return error 回执次数
     */
    int errorCount() {
        return errors.get();
    }

    /**
     * 实际下发到桥的调用次数（blank action 早退不计——是模型畸形行为非 attempt）。
     *
     * @return 进入 try 块的次数（成功与失败之和）
     */
    int attemptCount() {
        return attempts.get();
    }

    @Override
    public java.util.Iterator<Object> stream(final Map<String, Object> args,
            final Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    /**
     * 动作日志（测量层——on/off 格统一采集，指标在编排侧计算）。
     *
     * @return 第 i 步动作
     */
    java.util.List<String> actionLog() {
        return List.copyOf(actionLog);
    }

    /**
     * 观测日志（测量层）。
     *
     * @return 第 i 步结果观测
     */
    java.util.List<String> obsLog() {
        return List.copyOf(obsLog);
    }

    /**
     * 工具侧指标真源。
     *
     * @return 步数与终态（未行动过为 null）
     */
    StepOutcome lastResult() {
        return last;
    }

    /** 终态快照。 */
    record StepOutcome(int steps, boolean done, boolean won) {
    }
}