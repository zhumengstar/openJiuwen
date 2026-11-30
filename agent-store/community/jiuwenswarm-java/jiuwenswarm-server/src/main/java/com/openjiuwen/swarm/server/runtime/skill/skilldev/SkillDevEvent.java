/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.Map;

/**
 * Pipeline-internal event record. Mirrors Python's
 * {@code @dataclass SkillDevEvent} at the top of
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py}
 * (669 lines). The remaining dataclasses
 * ({@code SkillDevState}, {@code SuspensionConfig}, etc.) depend on
 * the pipeline body and the state_utils sub-module and are left for
 * follow-up commits.
 */
public record SkillDevEvent(SkillDevEnums.SkillDevEventType eventType,
                              Map<String, Object> payload,
                              String taskId) {

    public SkillDevEvent(SkillDevEnums.SkillDevEventType eventType,
                          Map<String, Object> payload) {
        this(eventType, payload, "");
    }
}
