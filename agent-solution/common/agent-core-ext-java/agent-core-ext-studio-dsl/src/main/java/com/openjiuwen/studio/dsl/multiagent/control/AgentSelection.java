/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

/**
 * Selection outcome of {@code HierarchicalControlAgent#selectWithCycleCheck} (Python
 * {@code _select_agent_with_cycle_check}'s tuple return).
 *
 * @param agentId next agent id, null terminates the loop
 * @param forceDefault whether the main agent is forced by cycle detection (transient
 * {@code force_default_workflow} flag, L2 D7)
 * @since 0.1.1
 */
public record AgentSelection(String agentId, boolean forceDefault) {
}
