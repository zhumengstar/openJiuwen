/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Stage handler routing table + dispatch helpers.
 *
 * <p>Mirrors the {@code STAGE_HANDLERS} dict in Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/pipeline.py}
 * (lines 55-66). The map is exposed as a public static final so the
 * {@code SkillDevPipeline} body (which depends on the agent-core SDK
 * + SkillDevState mutation) can reuse it when it lands.
 *
 * <p>The Python dict deliberately omits the suspension-point stages
 * {@code PLAN_CONFIRM}, {@code REVIEW}, and {@code DESC_OPTIMIZE_CONFIRM}
 * (see Python's {@code SUSPENSION_POINTS} set and
 * {@code stages/__init__.py}, which does not export a
 * {@code ReviewStageHandler}). The Java table mirrors that omission —
 * the pipeline runner is responsible for the suspension logic, not
 * a handler class.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Stage routing table: migrated.</li>
 *   <li>{@code SkillDevPipeline} body: blocked (depends on the
 *       agent-core SDK + state mutation that have only been partially
 *       ported).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevStageTable {

    private SkillDevStageTable() {
    }

    /**
     * Map of stage to handler class. The values are loaded lazily by
     * the pipeline body once the agent-core runtime is wired. Mirrors
     * Python's {@code STAGE_HANDLERS} dict (10 entries; suspension
     * points {@code PLAN_CONFIRM}, {@code REVIEW},
     * {@code DESC_OPTIMIZE_CONFIRM}, plus the terminal
     * {@code COMPLETED}/{@code ERROR}, are intentionally absent).
     */
    public static final Map<SkillDevStage, Class<?>> STAGE_HANDLERS;
    static {
        Map<SkillDevStage, Class<?>> m = new HashMap<>();
        m.put(SkillDevStage.INIT, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.InitStageHandler.class);
        m.put(SkillDevStage.PLAN, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.PlanStageHandler.class);
        m.put(SkillDevStage.GENERATE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.GenerateStageHandler.class);
        m.put(SkillDevStage.VALIDATE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.ValidateStageHandler.class);
        m.put(SkillDevStage.TEST_DESIGN, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.TestDesignStageHandler.class);
        m.put(SkillDevStage.TEST_RUN, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.TestRunStageHandler.class);
        m.put(SkillDevStage.EVALUATE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.EvaluateStageHandler.class);
        m.put(SkillDevStage.IMPROVE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.ImproveStageHandler.class);
        m.put(SkillDevStage.PACKAGE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.PackageStageHandler.class);
        m.put(SkillDevStage.DESC_OPTIMIZE, com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.DescOptimizeStageHandler.class);
        STAGE_HANDLERS = Collections.unmodifiableMap(m);
    }

    /**
     * Look up the stage handler class for a given stage. Returns
     * null when the stage has no handler (terminal stages,
     * suspension points). Used by {@link SkillDevPipeline#runOnce}
     * to dispatch the next stage.
     */
    @SuppressWarnings("unchecked")
    public static Class<? extends StageHandler> handlerFor(SkillDevStage stage) {
        if (stage == null) {
            return null;
        }
        Object cls = STAGE_HANDLERS.get(stage);
        if (cls == null) {
            return null;
        }
        return (Class<? extends StageHandler>) cls;
    }
}
