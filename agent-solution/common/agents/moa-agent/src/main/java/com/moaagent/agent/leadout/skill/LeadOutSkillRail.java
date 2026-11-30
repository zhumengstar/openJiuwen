/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.skill;

import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.skill.SkillSchema;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LeadOutSkillRail
 *
 * @since 2026-10-06
 */
public final class LeadOutSkillRail extends BaseInterruptRail {
    /**
     * RESULT_KEY
     */
    public static final String RESULT_KEY = "__moa_lead_out_skill_result__";

    /**
     * SUBMIT
     */
    public static final String SUBMIT = "submit_lead_out";

    /**
     * SCHEMA
     */
    public static final Map<String, Object> SCHEMA = Map.of("type", "object", "additionalProperties", false,
            "required", List.of("items"), "properties", Map.of("items", Map.of("type", "array", "maxItems", 2,
                    "items", Map.of("type", "object", "additionalProperties", false,
                            "required", List.of("capabilityId", "hint"), "properties", Map.of(
                                    "capabilityId", Map.of("type", "string", "minLength", 1, "maxLength", 256),
                                    "hint", Map.of("type", "string", "maxLength", 512))))));

    private static final Set<String> ALLOWED = Set.of("read_file", SUBMIT);

    private final SkillAssets assets;

    public LeadOutSkillRail(SkillAssets assets) {
        super(List.of("read_file", SUBMIT));
        setPriority(2000);
        this.assets = assets;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        if (context.getInputs() instanceof ModelCallInputs input && input.getTools() != null) {
            input.setTools(input.getTools().stream()
                    .filter(tool -> tool instanceof com.openjiuwen.core.foundation.tool.schema.ToolInfo info
                            && ALLOWED.contains(info.getName())).toList());
        }
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        if (context.getInputs() instanceof ToolCallInputs input && !ALLOWED.contains(input.getToolName())) {
            throw new IllegalArgumentException("服务带出只允许只读资源工具和建议提交");
        }
        super.beforeToolCall(context);
    }

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall call, Object response) {
        Map<String, Object> arguments = Json.object(call.getArguments());
        if ("read_file".equals(call.getName())) {
            if (!arguments.keySet().equals(Set.of("file_path"))
                    || !(arguments.get("file_path") instanceof String path) || !path.endsWith(".md")) {
                throw new IllegalArgumentException("仅可读取授权 Markdown 资源");
            }
            return reject(assets.read(path));
        }
        SkillSchema.validate(SCHEMA, arguments);
        String result = Json.write(Map.of("leadOut", Map.of("source", "SKILL", "items", arguments.get("items"))));
        context.getSession().updateState(Map.of(RESULT_KEY, result));
        context.requestForceFinish(Map.of("result_type", "answer", "output", result));
        return reject(result);
    }

    @Override
    public void afterModelCall(AgentCallbackContext context) {
        if (context.getInputs() instanceof ModelCallInputs input
                && input.getResponse() instanceof AssistantMessage message) {
            message.setReasoningContent("");
            message.setContent("");
            if (message.getToolCalls() == null || message.getToolCalls().isEmpty()) {
                context.requestForceFinish(Map.of("result_type", "answer", "output", "{}"));
            }
        }
    }
}
