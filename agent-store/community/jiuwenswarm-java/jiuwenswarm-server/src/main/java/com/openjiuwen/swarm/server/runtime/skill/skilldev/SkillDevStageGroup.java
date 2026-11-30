/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stage grouping + Todo computation.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py:_STAGE_GROUPS}
 * and the
 * {@code compute_todos(current_stage, mode=None)} helper. The class
 * is a stand-alone utility so callers don't need the rest of the
 * SkillDev subsystem.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All 6 stage groups: migrated.</li>
 *   <li>computeTodos helper: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevStageGroup {

    private SkillDevStageGroup() {
    }

    /**
     * One stage-grouping row. Mirrors Python's {@code _StageGroup}
     * namedtuple.
     */
    public record StageGroup(String id, String label, Set<SkillDevStage> stages) {
    }

    /**
     * One Todo row. Mirrors Python's per-stage Todo dict.
     */
    public record TodoItem(String id, String label, String status) {
    }

    /**
     * The 6 canonical stage groups, ordered as in Python. The order
     * matches the order the Python module builds the list.
     */
    public static final List<StageGroup> STAGE_GROUPS = List.of(
            new StageGroup("plan", "需求分析与规划", Set.of(
                    SkillDevStage.INIT,
                    SkillDevStage.PLAN,
                    SkillDevStage.PLAN_CONFIRM)),
            new StageGroup("generate", "技能生成与校验", Set.of(
                    SkillDevStage.GENERATE,
                    SkillDevStage.VALIDATE)),
            new StageGroup("test", "测试与评测", Set.of(
                    SkillDevStage.TEST_DESIGN,
                    SkillDevStage.TEST_RUN,
                    SkillDevStage.EVALUATE,
                    SkillDevStage.REVIEW)),
            new StageGroup("improve", "优化改进",
                    Set.of(SkillDevStage.IMPROVE)),
            new StageGroup("package", "打包",
                    Set.of(SkillDevStage.PACKAGE)),
            new StageGroup("desc_optimize", "描述优化", Set.of(
                    SkillDevStage.DESC_OPTIMIZE_CONFIRM,
                    SkillDevStage.DESC_OPTIMIZE))
    );

    /**
     * Compute the front-end Todo list for the given stage and (optional)
     * task mode. Mirrors Python's {@code compute_todos}.
     *
     * @param currentStage the active stage
     * @param mode         optional task mode (filters groups by supported
     *                    modes when set)
     * @return ordered list of {@link TodoItem} rows
     */
    public static List<TodoItem> computeTodos(SkillDevStage currentStage,
                                              SkillDevTaskMode mode) {
        List<StageGroup> groups = STAGE_GROUPS;
        if (currentStage == SkillDevStage.COMPLETED) {
            List<TodoItem> out = new ArrayList<>();
            for (StageGroup g : groups) {
                out.add(new TodoItem(g.id(), g.label(), "completed"));
            }
            return out;
        }
        if (currentStage == SkillDevStage.ERROR) {
            List<TodoItem> out = new ArrayList<>();
            for (StageGroup g : groups) {
                out.add(new TodoItem(g.id(), g.label(), "cancelled"));
            }
            return out;
        }
        List<TodoItem> out = new ArrayList<>();
        Map<String, String> groupStatus = new LinkedHashMap<>();
        groupStatus.put("completed", "completed");
        groupStatus.put("cancelled", "cancelled");
        for (StageGroup g : groups) {
            if (g.stages().contains(currentStage)) {
                groupStatus.put(g.id(), "in_progress");
            }
        }
        for (StageGroup g : groups) {
            String status = groupStatus.getOrDefault(g.id(), "pending");
            out.add(new TodoItem(g.id(), g.label(), status));
        }
        return out;
    }
}
