/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 单任务循环护栏状态（per-invocation）：DA agent-runner.ts 循环收敛策略的承载体。
 *
 * <p>迁移的检测器（阈值与话术对齐 DA）：检索饱和（{@link SearchSaturationDetector}）、
 * 单工具占比（&gt;60% 且 &gt;15 次且总调用 &gt;20）、同工具连调（≥4）、
 * 工具交替循环（A,B,A,B）、探索无产出（≥8 轮且每 5 轮一次）。提示哲学与弹性预算一致：
 * 只提示不硬砍，模型自行决策。</p>
 *
 * <p>显式不迁移（划层约定，见 FEAT-057 弹性轮次特性文档"停滞信号检测划层"段）：
 * ProgressTracker 的保底轮次/检查点机制——那是 core 弹性预算的核心语义，宿主不驻留。</p>
 *
 * @since 0.1.1
 */
class GuardState {
    static final String SATURATION_HINT = "检测到最近的检索结果高度重复，继续检索大概率没有新信息。"
            + "请评估：已有信息是否足够回答？足够则整理已有发现并输出完整结果；确实不足请换用完全不同的检索策略。";
    static final String DOMINANCE_HINT_TEMPLATE = "你已大量使用 %s（%d 次，占所有工具调用的 %d%%）。"
            + "请评估：是否有足够信息来完成任务了？如果是，请停止重复操作，整理已有发现并输出完整结果；"
            + "如果确实还需要更多操作，请考虑是否有更高效的方式获取剩余信息。";
    static final String EXPLORATION_HINT = "你已进行了多轮探索和读取操作，但尚未生成任何输出内容。"
            + "如果你已经收集到足够的信息，请开始整理并输出结果；如果确实还需要更多信息，请继续，但请注意轮次预算。";
    static final String SAME_TOOL_HINT_TEMPLATE = "你已连续 %d 次调用 %s。请评估是否陷入重复操作："
            + "已有信息足够则整理输出；确实不足请换用不同的工具或策略。";
    static final String ALTERNATING_HINT = "检测到工具交替循环模式。请换一种策略，或整理当前已获得的结果输出。";

    private static final int EXPLORATION_NUDGE_TURNS = 8;
    private static final int EXPLORATION_NUDGE_SPACING = 5;
    private static final int DOMINANCE_MIN_TOTAL = 20;
    private static final int DOMINANCE_MIN_COUNT = 15;
    private static final int DOMINANCE_HINT_SPACING = 10;
    private static final long DOMINANCE_RATIO_PERCENT = 60L;
    private static final int TOOL_STREAK_THRESHOLD = 4;
    private static final int STREAK_HINT_SPACING = 4;
    private static final int ALTERNATING_WINDOW = 4;
    private static final int RECENT_TOOLS_CAP = 6;

    private final Set<String> searchTools;
    private final Set<String> productionTools;
    private final Map<String, Integer> toolCallCounts = new HashMap<>();
    private final Deque<String> recentTools = new ArrayDeque<>();
    private final Map<HintType, Integer> lastHintTurn = new EnumMap<>(HintType.class);
    private final SearchSaturationDetector saturation = new SearchSaturationDetector();

    private int turn;
    private int totalToolCalls;
    private int consecutiveExplorationTurns;
    private boolean hasProducedOutput;
    private boolean hadToolCallsThisTurn;
    private boolean hadProductionThisTurn;
    private String lastToolName = "";
    private int lastToolStreak;

    GuardState(Set<String> searchTools, Set<String> productionTools) {
        this.searchTools = searchTools;
        this.productionTools = productionTools;
    }

    /**
     * 新一轮模型调用开始：轮次递增，结算上一轮探索/产出并评估探索提示。
     *
     * @return 探索无产出提示（未触发为空）
     */
    Optional<String> startTurn() {
        settlePreviousTurn();
        turn++;
        if (!hasProducedOutput && consecutiveExplorationTurns >= EXPLORATION_NUDGE_TURNS
                && turn % EXPLORATION_NUDGE_SPACING == 0 && canFire(HintType.EXPLORATION, EXPLORATION_NUDGE_SPACING)) {
            markFired(HintType.EXPLORATION);
            return Optional.of(EXPLORATION_HINT);
        }
        return Optional.empty();
    }

    /**
     * 记录一次工具调用并评估停滞信号（每次调用最多产出一条提示，按优先级取先中者）。
     *
     * @param toolName 工具名
     * @param result 工具结果（检索饱和判定输入，非检索工具忽略）
     * @return 停滞提示（未触发为空）
     */
    Optional<String> onToolCall(String toolName, Object result) {
        updateCounters(toolName);
        if (searchTools.contains(toolName)) {
            saturation.record(result);
        }
        if (saturation.isSaturated() && canFire(HintType.SATURATION, STREAK_HINT_SPACING)) {
            markFired(HintType.SATURATION);
            return Optional.of(SATURATION_HINT);
        }
        if (lastToolStreak >= TOOL_STREAK_THRESHOLD && canFire(HintType.STREAK, STREAK_HINT_SPACING)) {
            markFired(HintType.STREAK);
            return Optional.of(streakHint(toolName));
        }
        if (isAlternatingLoop() && canFire(HintType.ALTERNATING, STREAK_HINT_SPACING)) {
            markFired(HintType.ALTERNATING);
            return Optional.of(ALTERNATING_HINT);
        }
        return dominanceHint(toolName);
    }

    private void settlePreviousTurn() {
        if (hadProductionThisTurn) {
            consecutiveExplorationTurns = 0;
        }
        if (!hadProductionThisTurn && hadToolCallsThisTurn) {
            consecutiveExplorationTurns++;
        }
        hadToolCallsThisTurn = false;
        hadProductionThisTurn = false;
    }

    private void updateCounters(String toolName) {
        hadToolCallsThisTurn = true;
        totalToolCalls++;
        toolCallCounts.merge(toolName, 1, Integer::sum);
        if (productionTools.contains(toolName)) {
            hasProducedOutput = true;
            hadProductionThisTurn = true;
        }
        lastToolStreak = toolName.equals(lastToolName) ? lastToolStreak + 1 : 1;
        lastToolName = toolName;
        recentTools.addLast(toolName);
        if (recentTools.size() > RECENT_TOOLS_CAP) {
            recentTools.removeFirst();
        }
    }

    private String streakHint(String toolName) {
        return String.format(SAME_TOOL_HINT_TEMPLATE, lastToolStreak, toolName);
    }

    private boolean isAlternatingLoop() {
        if (recentTools.size() < ALTERNATING_WINDOW) {
            return false;
        }
        List<String> recent = new ArrayList<>(recentTools);
        int size = recent.size();
        String fourth = recent.get(size - 4);
        String third = recent.get(size - 3);
        String second = recent.get(size - 2);
        String first = recent.get(size - 1);
        return !fourth.equals(third) && fourth.equals(second) && third.equals(first);
    }

    private Optional<String> dominanceHint(String toolName) {
        if (totalToolCalls <= DOMINANCE_MIN_TOTAL || !canFire(HintType.DOMINANCE, DOMINANCE_HINT_SPACING)) {
            return Optional.empty();
        }
        int count = toolCallCounts.getOrDefault(toolName, 0);
        long percent = count * 100L / totalToolCalls;
        if (count > DOMINANCE_MIN_COUNT && percent > DOMINANCE_RATIO_PERCENT) {
            markFired(HintType.DOMINANCE);
            return Optional.of(String.format(DOMINANCE_HINT_TEMPLATE, toolName, count, percent));
        }
        return Optional.empty();
    }

    private boolean canFire(HintType type, int spacing) {
        Integer lastFired = lastHintTurn.get(type);
        return lastFired == null || turn - lastFired >= spacing;
    }

    private void markFired(HintType type) {
        lastHintTurn.put(type, turn);
    }

    /**
     * 提示类型（冷却记账键）。
     */
    enum HintType {
        SATURATION,
        STREAK,
        ALTERNATING,
        DOMINANCE,
        EXPLORATION
    }
}
