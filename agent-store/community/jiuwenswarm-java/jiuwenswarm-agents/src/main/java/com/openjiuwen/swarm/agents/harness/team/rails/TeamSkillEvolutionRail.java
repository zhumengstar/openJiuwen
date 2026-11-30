/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.harness.rails.DeepAgentRail;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stub for the team-level skill evolution rail.
 *
 * <p>Risk 9: {@code jiuwenswarm.agents.harness.rails.TeamSkillEvolutionRail}
 * is not yet available in agent-core-java. This compatibility rail preserves
 * the provider contract until the runtime exposes the corresponding public rail.
 */
public class TeamSkillEvolutionRail extends DeepAgentRail {

    /** Pending approval snapshots keyed by request id. TODO: wire to the real rail fields. */
    public final Map<String, Object> pendingApprovalSnapshots = new LinkedHashMap<>();
    /** Pending governance entries keyed by request id. TODO: wire to the real rail fields. */
    public final Map<String, Object> pendingGovernance = new LinkedHashMap<>();

    /** Whether the signal trigger is active. TODO: wire to the real rail fields. */
    public boolean signalTrigger = false;
    /** Whether the review trigger is active. TODO: wire to the real rail fields. */
    public boolean reviewTrigger = true;
    /** Whether auto-save of evolution patches is enabled. TODO: wire to the real rail fields. */
    public boolean autoSave = false;

    /**
     * Drain buffered approval events.
     *
     * <p>Risk 9: the real implementation drains an async queue. This stub returns
     * an empty list so the caller's drain path is a no-op.
     *
     * @return an empty list
     */
    public java.util.List<Map<String, Object>> drainPendingApprovalEvents() {
        return new java.util.ArrayList<>();
    }
}
