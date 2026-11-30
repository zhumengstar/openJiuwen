/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.planner.ControllerPlanner;
import com.openjiuwen.studio.dsl.controller.state.AgentState;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.core.ConversationHistory;
import com.openjiuwen.studio.dsl.multiagent.core.HistoryEntryNormalizer;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Controller agent facade, mirroring the Python {@code jiuwen/controller/agent/agent.py:Agent}
 * (the single-agent execution engine that powers a multi-agent member).
 *
 * <p>Wires the {@link ContextManager} + {@link ControllerMode} together and exposes the Python
 * surface used by the multi-agent runtime: {@code stream(inputs, **kwargs)} (dispatch map →
 * controller loop frames), {@code get_state()} / {@code load_state(state)} (AgentState
 * snapshots, snake_case dicts) and {@code from_state} reconstruction.</p>
 *
 * @since 0.1.1
 */
public class ControllerAgent {
    private final ContextManager contextManager;
    private final ControllerMode controlMode;
    private final ControllerConfig agentConfig;
    private final String taskId;
    private final String agentId;

    /**
     * Python {@code Agent(config)} parity.
     *
     * @param agentConfig controller config
     * @param workflowExecutor workflow executor (host-injected)
     * @param llm intent-detection LLM invoker, may be null
     * @since 0.1.1
     */
    public ControllerAgent(ControllerConfig agentConfig, ControllerWorkflowExecutor workflowExecutor,
            IntentDetectionLlmDetector.ModelInvoker llm) {
        this.agentConfig = agentConfig;
        this.taskId = agentConfig == null ? "task" : agentConfig.getTaskId();
        this.agentId = agentConfig == null || agentConfig.getMetadata() == null
                ? "" : agentConfig.getMetadata().getId();
        this.contextManager = new ContextManager(agentConfig);
        this.controlMode = new ControllerMode(agentConfig, contextManager, llm, workflowExecutor);
    }

    /**
     * Python {@code Agent.from_state(agent_config, agent_state)} parity — builds the agent and
     * restores the context manager + task queue from the state snapshot.
     *
     * @param agentConfig controller config
     * @param agentState agent state snapshot, may be null
     * @param workflowExecutor workflow executor (host-injected)
     * @param llm intent-detection LLM invoker, may be null
     * @return restored agent
     * @since 0.1.1
     */
    public static ControllerAgent fromState(ControllerConfig agentConfig, AgentState agentState,
            ControllerWorkflowExecutor workflowExecutor, IntentDetectionLlmDetector.ModelInvoker llm) {
        ControllerAgent agent = new ControllerAgent(agentConfig, workflowExecutor, llm);
        if (agentState != null) {
            agent.contextManager.loadState(agentState);
            agent.getControllerPlanner().loadState(agentState.getTaskQueueState());
        }
        return agent;
    }

    /**
     * Python {@code Agent.stream(**kwargs)} / {@code astream} parity — streams one dispatch
     * through the controller loop.
     *
     * @param inputs user input (text or {@code Map} with a {@code query} key)
     * @param kwargs dispatch kwargs ({@code runtime_context}, {@code prompt_info},
     *        {@code plugins}, {@code workflows}, {@code session}, ...)
     * @return stream frame iterator
     * @since 0.1.1
     */
    public Iterator<Object> astream(Object inputs, Map<String, Object> kwargs) {
        String query = queryOf(inputs);
        // 复制 kwargs：不改写调用方传入的 map，只在本轮 runtimeData 上补充 task_id/session
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        if (kwargs != null) {
            runtimeData.putAll(kwargs);
        }
        runtimeData.put("task_id", taskId);
        runtimeData.put("session", runtimeData.get("session"));
        // C-10: oracle Agent.prepare_execution — _initialize_chat_history(:222) +
        // update_controller_global_variables(:243-275,经 _handle_mode_specific_logic)
        initializeChatHistory(runtimeData);
        controlMode.updateInputGlobalVariables(runtimeData);
        return controlMode.stream(query, runtimeData);
    }

    /**
     * Python {@code _initialize_chat_history} parity ({@code agent.py:490-497}) — pour the
     * request-carried {@code workflow_chat_history} into the context manager. The history may
     * arrive as the aggregated {@link ConversationHistory} (written by the control agent's
     * {@code prepareAgentInputs}) or as the raw request list (adapter pass-through), whose
     * entries are normalized to the ConversationMessage key set (oracle
     * {@code context/history.py:130-175}).
     *
     * @param runtimeData dispatch runtime data carrying {@code runtime_context}
     * @since 0.1.1
     */
    private void initializeChatHistory(Map<String, Object> runtimeData) {
        if (!(runtimeData.get("runtime_context") instanceof Map<?, ?> rc)) {
            return;
        }
        if (!(rc.get("agent_workflow_context") instanceof Map<?, ?> awc)) {
            return;
        }
        Object history = awc.get("workflow_chat_history");
        if (history instanceof ConversationHistory conversationHistory) {
            for (Map<String, Object> msg : conversationHistory.getAllMessages()) {
                contextManager.getMessages().add(new LinkedHashMap<>(msg));
            }
            return;
        }
        if (history instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    contextManager.getMessages().add(HistoryEntryNormalizer.normalizeHistoryEntry(map));
                }
            }
        }
    }

    /**
     * Python {@code get_state} parity — AgentState snapshot (workflow_states,
     * task_queue_state, controller_state, controller_global_variables, created_at).
     *
     * @return agent state snapshot
     * @since 0.1.1
     */
    public AgentState getState() {
        AgentState agentState = new AgentState();
        agentState.setWorkflowStates(controlMode.getInterruptedWorkflowState());
        agentState.setTaskQueueState(getControllerPlanner().getTaskQueue().orElseThrow().getState());
        agentState.setControllerState(contextManager.getControllerState(taskId));
        // Python agent.py: get_global_variables("controller_global_variables", {}) — the nested
        // key's value, not the whole store snapshot
        Object raw = contextManager.getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of());
        Map<String, Object> controllerGlobalVariables = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                controllerGlobalVariables.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        agentState.setControllerGlobalVariables(controllerGlobalVariables);
        return agentState;
    }

    /**
     * Python {@code load_state(state)} parity — restores the context manager and task queue.
     *
     * @param state agent state snapshot
     * @since 0.1.1
     */
    public void loadState(AgentState state) {
        if (state == null) {
            return;
        }
        contextManager.loadState(state);
        getControllerPlanner().loadState(state.getTaskQueueState());
    }

    /**
     * agentConfig.
     *
     * @return controller config
     * @since 0.1.1
     */
    public ControllerConfig getAgentConfig() {
        return agentConfig;
    }

    /**
     * contextManager.
     *
     * @return context manager
     * @since 0.1.1
     */
    public ContextManager getContextManager() {
        return contextManager;
    }

    /**
     * controlMode.
     *
     * @return controller mode
     * @since 0.1.1
     */
    public ControllerMode getControlMode() {
        return controlMode;
    }

    /**
     * taskId.
     *
     * @return task id
     * @since 0.1.1
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * agentId.
     *
     * @return agent id
     * @since 0.1.1
     */
    public String getAgentId() {
        return agentId;
    }

    /**
     * Python {@code get_task_end} parity.
     *
     * @return whether the task ended
     * @since 0.1.1
     */
    public boolean getTaskEnd() {
        return controlMode.getTaskEnd();
    }

    /**
     * Python {@code clear_state} parity — clears the context and the task queue.
     *
     * @since 0.1.1
     */
    public void clearState() {
        contextManager.clearAll();
        getControllerPlanner().getTaskQueue().orElseThrow().clearAllTasks();
    }

    private ControllerPlanner getControllerPlanner() {
        // controller 模式恒持 ControllerPlanner（其 TaskPlanner 在构造器内创建）；
        // instanceof 守卫保证向下转换安全
        if (controlMode.getTaskPlanner() instanceof ControllerPlanner planner) {
            return planner;
        }
        throw new IllegalStateException("ControllerMode task planner is not a ControllerPlanner");
    }

    /**
     * Python {@code AgentUtils.process_input} parity — text inputs pass through, map inputs
     * carry the query under the {@code query} key.
     *
     * @param inputs user input
     * @return query text
     * @since 0.1.1
     */
    private static String queryOf(Object inputs) {
        if (inputs == null) {
            return "";
        }
        if (inputs instanceof Map<?, ?> map) {
            Object query = map.get("query");
            return query == null ? String.valueOf(map) : String.valueOf(query);
        }
        return String.valueOf(inputs);
    }
}
