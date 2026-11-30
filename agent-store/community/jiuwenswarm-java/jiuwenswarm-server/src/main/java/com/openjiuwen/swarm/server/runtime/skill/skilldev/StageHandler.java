/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;

import java.util.concurrent.CompletableFuture;

/**
 * StageHandler base class + StageResult data class.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/base.py}
 * (32 lines). The class body is self-contained: it depends only on
 * {@link SkillDevStage} (already ported as an enum) and the
 * {@link SkillDevContext} (already ported). The abstract
 * {@code execute(ctx)} contract maps 1-to-1 from Python's
 * {@code async def execute(self, ctx) -> StageResult}.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Base + result: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public abstract class StageHandler {

    /**
     * Outcome of {@link #execute(SkillDevContext)}. Mirrors Python's
     * {@code StageResult}.
     */
    public record StageResult(SkillDevStage nextStage) {
    }

    /**
     * Execute the stage logic. Subclasses implement this method and
     * return the next stage to jump to.
     */
    public abstract CompletableFuture<StageResult> execute(SkillDevContext context);
}
