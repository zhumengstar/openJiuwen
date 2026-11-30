/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * DESC_OPTIMIZE stage constants.
 *
 * <p>Mirrors the module-level constants at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/desc_optimize_stage.py}.
 * The two small numeric constants are used by the description-optimize
 * loop. The two prompt strings (TRIGGER_QUERY_GEN_PROMPT and
 * IMPROVE_DESC_PROMPT) are large multi-line blocks; they are
 * left for a follow-up commit when the description-generation
 * pipeline body lands.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Two numeric constants: migrated.</li>
 *   <li>Prompt strings: pending (large multi-line blocks).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class DescOptimizeStageConstants {

    private DescOptimizeStageConstants() {
    }

    /** Max optimization iterations. Mirrors Python's {@code MAX_ITERATIONS}. */
    public static final int MAX_ITERATIONS = 5;

    /** Hold-out split ratio for eval-set train/test partition. */
    public static final double HOLDOUT_RATIO = 0.4;
}
