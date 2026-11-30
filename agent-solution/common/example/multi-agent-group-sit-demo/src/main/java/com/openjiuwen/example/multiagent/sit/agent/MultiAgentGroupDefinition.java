/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.agent;

import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;

import java.util.List;

/**
 * FEAT-031 §5 多 Agent 组的语义层定义：组拓扑、成员与上限在此声明，runtime 只负责装配与托管。
 *
 * <p>确定性成员不调用 LLM，行为完全由 {@link DeterministicMemberAgent} 的输入分支决定。
 *
 * @since 0.1.1
 */
public final class MultiAgentGroupDefinition {
    /** 主成员 ID。 */
    public static final String MAIN_AGENT_ID = "main";

    /** 子成员 ID。 */
    public static final String SUB_A_AGENT_ID = "sub-a";

    /** 子成员 ID。 */
    public static final String SUB_B_AGENT_ID = "sub-b";

    /** 组对外 ID。 */
    public static final String GROUP_ID = "multi-agent-group-sit";

    private static final int MAX_AGENT_CALLS = 10;

    private MultiAgentGroupDefinition() {
        throw new AssertionError("no MultiAgentGroupDefinition instances");
    }

    /**
     * 构造确定性多 Agent 组。
     *
     * @return 可直接交给 runtime handler 适配器的 Agent 组
     */
    public static HierarchicalAgentGroup create() {
        AgentConfig main = member(MAIN_AGENT_ID);
        AgentConfig subA = member(SUB_A_AGENT_ID);
        AgentConfig subB = member(SUB_B_AGENT_ID);
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId(GROUP_ID)
                .groupName(GROUP_ID)
                .description("Deterministic FEAT-031 §5 SIT group")
                .mainAgent(main)
                .agents(List.of(main, subA, subB))
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(MAX_AGENT_CALLS)
                .build();
        return new HierarchicalAgentGroup(config);
    }

    private static AgentConfig member(String agentId) {
        return AgentConfig.builder()
                .id(agentId)
                .factory(cfg -> new DeterministicMemberAgent(agentId))
                .build();
    }
}
