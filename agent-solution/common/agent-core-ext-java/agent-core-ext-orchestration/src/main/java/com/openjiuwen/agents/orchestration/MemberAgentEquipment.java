/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.toolkit.CancellationRail;
import com.openjiuwen.agents.reactrails.toolkit.ToolResultJsonRail;
import com.openjiuwen.agents.reactrails.toolkit.UnknownToolRail;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Equips a bare blueprint member (or delegated executor) with a system prompt and a tool set.
 *
 * <p>A freshly built {@link ReActAgent} has neither: the member answers from the model alone and
 * says it cannot reach any tool. Tools are looked up by id in the process resource manager (the host
 * already registered them for its main agent) and added to the member's ability manager; ids that
 * are not registered are skipped. Tool bodies still run with whatever session context the caller
 * established for the member invocation. Calls to tools the member does not have return a tool error
 * (prompt texts often name tools that are not deployed); tool results are handed to the member's model as JSON
 * text. A {@link MemberActivityRail} is mounted too, so an invocation run inside
 * {@link MemberActivityRail#observe} records its tool calls and model replies.</p>
 *
 * @since 0.1.3
 */
public final class MemberAgentEquipment {
    private MemberAgentEquipment() {
    }

    /**
     * Applies a system prompt, mounts registered tools and, given a cancellation flag, stops the member once its
     * caller is cancelled.
     *
     * @param agent member agent
     * @param systemPrompt system prompt text (blank: unchanged)
     * @param toolIds tool ids to mount when registered
     * @param maxIterations ReAct iteration limit (non-positive: unchanged)
     * @param isCancelled caller cancellation flag, checked before every model call of the member (null: none)
     * @return ids actually mounted
     */
    public static List<String> equip(final ReActAgent agent, final String systemPrompt,
            final Collection<String> toolIds, final int maxIterations, final BooleanSupplier isCancelled) {
        Object current = agent.getConfig();
        ReActAgentConfig config = current instanceof ReActAgentConfig existing ? existing : agent.createDefaultConfig();
        boolean isChanged = false;
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            config.configurePromptTemplate(List.of(Map.of("role", "system", "content", systemPrompt)));
            isChanged = true;
        }
        if (maxIterations > 0) {
            config.configureMaxIterations(maxIterations);
            isChanged = true;
        }
        if (isChanged) {
            agent.configure(config);
        }
        // a call to a tool the member does not have becomes a tool error instead of failing the step;
        // only the member's own tools count, never tools registered for other agents
        agent.registerRail(new UnknownToolRail(true)).toCompletableFuture().join();
        // tool results reach the member's model as JSON text (as for the main agent), not as ToolOutput.toString()
        agent.registerRail(new ToolResultJsonRail()).toCompletableFuture().join();
        // tool calls and model replies of an observed invocation go into its MemberActivity (no-op otherwise)
        agent.registerRail(new MemberActivityRail()).toCompletableFuture().join();
        List<String> mounted = new ArrayList<>();
        for (String id : toolIds == null ? List.<String>of() : toolIds) {
            Tool tool = Runner.resourceMgr().getTool(id);
            if (tool != null) {
                agent.getAbilityManager().add(tool.getCard());
                mounted.add(id);
            }
        }
        if (isCancelled != null) {
            agent.registerRail(new CancellationRail(isCancelled)).toCompletableFuture().join();
        }
        return mounted;
    }
}
