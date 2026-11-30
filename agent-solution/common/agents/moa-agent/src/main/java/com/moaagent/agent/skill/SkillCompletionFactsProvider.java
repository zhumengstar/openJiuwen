/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import java.util.Map;

/**
 * Projects verified private Skill results into facts for the current agent's lead-out evaluation only.
 *
 * @since 2026-10-06
 */
@FunctionalInterface
public interface SkillCompletionFactsProvider {
    /**
     * project
     *
     * @param definitionId definitionId
     * @param operation operation
     * @param verifiedResult verifiedResult
     * @return {@code Map<String,Object>}
     */
    Map<String, Object> project(String definitionId, String operation, Map<String, Object> verifiedResult);
}
