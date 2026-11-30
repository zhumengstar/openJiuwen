/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.agents.intent.fast.FastIntentModelBridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Keeps the intent Tool visible and merges routing instructions into the request's
 * first system message.
 *
 * @since 0.1.0
 */
public final class IntentPromptRail extends AgentRail {
    /** Name used to identify the request-only intent prompt. */
    public static final String PROMPT_NAME = "intent-routing";

    /** Runs after the high-priority Tool filtering Rails. */
    public static final int PRIORITY = 10;

    private final ToolInfo intentTool;
    private final String routingInstructions;

    /**
     * Creates the prompt Rail.
     *
     * @param intentToolCard intent Tool metadata
     * @param routingInstructions request-only system instructions
     */
    public IntentPromptRail(ToolCard intentToolCard, String routingInstructions) {
        intentTool = Objects.requireNonNull(intentToolCard, "intentToolCard").toolInfo();
        if (routingInstructions == null || routingInstructions.isBlank()) {
            throw new IllegalArgumentException("routingInstructions must not be blank");
        }
        this.routingInstructions = routingInstructions.strip();
    }

    @Override
    public int getPriority() {
        return PRIORITY;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        boolean isSelecting;
        try {
            isSelecting = waitingForModel(context);
        } catch (IllegalArgumentException exception) {
            IntentConfirmationHandler.fail(context, exception.getMessage());
            return;
        }
        List<ToolInfo> tools = isSelecting
                ? List.of(IntentRoutingRail.selectionTool())
                : mergeIntentTool(inputs.getTools() == null
                        ? null
                        : inputs.getTools().stream().map(ToolInfo.class::cast).toList());
        inputs.setTools(new ArrayList<>(tools));
        if (!containsTool(tools, IntentRoutingRail.TOOL_NAME)) {
            return;
        }
        List<Object> messages = inputs.getMessages() == null
                ? new ArrayList<>()
                : new ArrayList<>(inputs.getMessages());
        mergeRoutingPrompt(messages);
        if (isSelecting) {
            if (context.getAgent() instanceof ReActAgent agent) {
                synchronized (agent) {
                    Optional<Model> selectedModel = selectionModel(agent);
                    if (selectedModel.isEmpty()) {
                        IntentConfirmationHandler.fail(context, "intent selection model is unavailable");
                        return;
                    }
                    Model model = selectedModel.orElseThrow();
                    Model underlying = model;
                    while (underlying instanceof FastIntentModelBridge fast) {
                        underlying = fast.delegate();
                    }
                    if (!(underlying instanceof IntentSelectionModelBridge)) {
                        agent.setLlm(new IntentSelectionModelBridge(model));
                    }
                }
            }
            messages.add(new IntentSelectionModelBridge.SelectionMessage(
                    IntentConfirmationHandler.pending(context).orElseThrow().confirmationId()));
        }
        inputs.setMessages(messages);
    }

    private static Optional<Model> selectionModel(ReActAgent agent) {
        try {
            return Optional.ofNullable(agent.getLlm());
        } catch (IllegalStateException exception) {
            if (!(agent.getConfig() instanceof ReActAgentConfig reactConfig)
                    || reactConfig.getModelClientConfig() != null) {
                throw exception;
            }
            return Optional.empty();
        }
    }

    @Override
    public void afterModelCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ModelCallInputs inputs) || context.getException() != null) {
            return;
        }
        List<ToolCall> calls = List.of();
        if (inputs.getResponse() instanceof AssistantMessage response && response.getToolCalls() != null) {
            calls = response.getToolCalls();
        }
        boolean hasIntent = calls.stream().filter(Objects::nonNull)
                .anyMatch(call -> IntentRoutingRail.TOOL_NAME.equals(call.getName()));
        try {
            if ((hasIntent && calls.size() != 1) || (waitingForModel(context) && (!hasIntent || calls.size() != 1))) {
                IntentConfirmationHandler.fail(context, "intent selection requires exactly one intent_match ToolCall");
            }
        } catch (IllegalArgumentException exception) {
            IntentConfirmationHandler.fail(context, exception.getMessage());
        }
    }

    private static boolean waitingForModel(AgentCallbackContext context) {
        return IntentConfirmationHandler.pending(context)
                .filter(state -> state.phase() == PendingIntentSelection.Phase.WAITING_MODEL).isPresent();
    }

    private List<ToolInfo> mergeIntentTool(List<ToolInfo> current) {
        Map<String, ToolInfo> byName = new LinkedHashMap<>();
        if (current != null) {
            current.stream().filter(Objects::nonNull).forEach(tool -> byName.putIfAbsent(tool.getName(), tool));
        }
        byName.putIfAbsent(intentTool.getName(), intentTool);
        return new ArrayList<>(byName.values());
    }

    private static boolean containsTool(List<ToolInfo> tools, String name) {
        return tools.stream().anyMatch(tool -> name.equals(tool.getName()));
    }

    private void mergeRoutingPrompt(List<Object> messages) {
        for (int index = 0; index < messages.size(); index++) {
            Object value = messages.get(index);
            if (!(value instanceof SystemMessage systemMessage)) {
                continue;
            }
            if (PROMPT_NAME.equals(systemMessage.getName())) {
                return;
            }
            String existing = systemMessage.getContentAsString();
            String merged = existing == null || existing.isBlank()
                    ? routingInstructions
                    : existing + "\n\n" + routingInstructions;
            messages.set(index, new SystemMessage(merged, PROMPT_NAME));
            return;
        }
        messages.add(0, new SystemMessage(routingInstructions, PROMPT_NAME));
    }
}
