/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.harness.rails.DeepAgentRail;

/**
 * Stub for the per-member skill evolution rail.
 *
 * <p>Risk 9: {@code jiuwenswarm.agents.harness.rails.SkillEvolutionRail} is not
 * yet available in agent-core-java. This compatibility rail preserves the
 * provider contract until the runtime exposes the corresponding public rail.
 */
public class SkillEvolutionRail extends DeepAgentRail {

    /** Whether the signal trigger is active. TODO: wire to the real rail fields. */
    public boolean signalTrigger = true;
    /** Whether the review trigger is active. TODO: wire to the real rail fields. */
    public boolean reviewTrigger = false;
    /** Whether auto-save of evolution patches is enabled. TODO: wire to the real rail fields. */
    public boolean autoSave = true;
}
