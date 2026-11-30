/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 动态团队模板（P1-2）——原版 {@code dynamicGeneration} 形态的 Java 落点：
 * 按知识库个数现场生成成员（每库一个检索员 + 一名汇总/对比收尾）。
 *
 * <p>原版对应：TeamTemplate.{@code dynamicGeneration, agentTemplate, summaryAgent}
 * （agent-team-manager.ts）。静态九套中的「跨库对比分析」为纯动态模板，
 * 「零幻觉分析」含动态变体——两者都从这里生成。</p>
 *
 * @since 0.1.3
 */
public final class DynamicTeamTemplates {
    private DynamicTeamTemplates() {
    }

    /**
     * 「跨库对比分析」——每库一名检索员（并行）→ 对比分析师汇总。
     *
     * @param kbIds 知识库 id 列表（≥2 才有对比意义；1 个也照常生成单路形态）
     * @return 蓝图（DAG：N 路并行 + 1 汇点）
     */
    public static BlueprintSpec crossKbComparison(final List<String> kbIds) {
        Objects.requireNonNull(kbIds, "kbIds");
        if (kbIds.isEmpty()) {
            throw new IllegalArgumentException("crossKbComparison requires at least one kbId");
        }
        List<MemberSpec> members = new ArrayList<>();
        List<StepSpec> steps = new ArrayList<>();
        List<String> searchStepIds = new ArrayList<>();
        for (int i = 0; i < kbIds.size(); i++) {
            String kbId = kbIds.get(i);
            // 序号 id（确定且免撞——kbId 可能含任意字符，只进指令不进 id）
            members.add(new MemberSpec("searcher-" + (i + 1),
                    "作为检索员，只在知识库 " + kbId + " 内检索并给出带来源的结论"));
            String stepId = "search-" + (i + 1);
            searchStepIds.add(stepId);
            steps.add(new StepSpec(stepId, "searcher-" + (i + 1), List.of(), null));
        }
        members.add(new MemberSpec("comparator", "作为对比分析师，跨库对比各路结论的异同并给出对比结论"));
        steps.add(new StepSpec("compare", "comparator", List.copyOf(searchStepIds), null));
        return new BlueprintSpec("跨库对比分析", BlueprintType.DAG, List.copyOf(members), List.copyOf(steps));
    }

    /**
     * 「零幻觉分析」动态变体——每库一名检索员（并行）→ 交叉验证员 → 引用报告员。
     *
     * @param kbIds 知识库 id 列表
     * @return 蓝图（DAG）
     */
    public static BlueprintSpec zeroHallucination(final List<String> kbIds) {
        BlueprintSpec base = crossKbComparison(kbIds);
        List<MemberSpec> members = new ArrayList<>(base.members());
        List<StepSpec> steps = new ArrayList<>(base.steps());
        steps.removeIf(step -> "compare".equals(step.id()));
        members.removeIf(member -> "comparator".equals(member.id()));
        members.add(new MemberSpec("cross-validator", "作为交叉验证员，对多路检索结论做交叉核验，标记不一致项"));
        steps.add(new StepSpec("validate", "cross-validator", allSearchSteps(steps), null));
        members.add(new MemberSpec("citation-reporter", "作为引用报告员，只基于已核验且带来源的结论写报告"));
        steps.add(new StepSpec("report", "citation-reporter", List.of("validate"), null));
        return new BlueprintSpec("零幻觉分析-动态", BlueprintType.DAG, List.copyOf(members), List.copyOf(steps));
    }

    // 调用点处 compare 步已移除、report 步尚未加入,现存步即全部检索步
    private static List<String> allSearchSteps(final List<StepSpec> steps) {
        List<String> ids = new ArrayList<>();
        for (StepSpec step : steps) {
            if (!"report".equals(step.id())) {
                ids.add(step.id());
            }
        }
        return ids;
    }
}
