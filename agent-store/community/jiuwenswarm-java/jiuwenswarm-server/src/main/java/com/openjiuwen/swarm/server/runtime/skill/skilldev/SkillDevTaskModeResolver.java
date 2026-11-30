/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

import java.util.Map;

/**
 * SkillDev task-mode resolver.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py:determine_task_mode}.
 * The class is a stand-alone utility so callers don't need the wider
 * SkillDevState dataclass.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All three branches: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevTaskModeResolver {

    private SkillDevTaskModeResolver() {
    }

    /**
     * Pick the right {@link SkillDevTaskMode} from the raw request
     * params dict. Mirrors Python's
     * {@code determine_task_mode(params)}.
     *
     * <p>Priority:
     * <ol>
     *   <li>{@code existing_skill} present → {@link SkillDevTaskMode#MODIFY}</li>
     *   <li>{@code resources} present → {@link SkillDevTaskMode#CREATE_WITH_RESOURCES}</li>
     *   <li>otherwise → {@link SkillDevTaskMode#CREATE}</li>
     * </ol>
     */
    public static SkillDevTaskMode determineTaskMode(Map<String, Object> params) {
        if (params == null) {
            return SkillDevTaskMode.CREATE;
        }
        if (params.get("existing_skill") != null) {
            return SkillDevTaskMode.MODIFY;
        }
        if (params.get("resources") != null) {
            return SkillDevTaskMode.CREATE_WITH_RESOURCES;
        }
        return SkillDevTaskMode.CREATE;
    }
}
