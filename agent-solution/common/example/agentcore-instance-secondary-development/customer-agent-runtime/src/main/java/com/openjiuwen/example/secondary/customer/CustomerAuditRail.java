/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.customer;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.skills.SkillUseRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Reuses Core's Skill rail and adds customer auditing to its ordinary AgentRail callbacks.
 *
 * @since 0.1.2
 */
public final class CustomerAuditRail extends SkillUseRail {
    private static final Logger LOG = LoggerFactory.getLogger(CustomerAuditRail.class);
    private static final Set<String> OBSERVED = Set.of("lookup_price", "apply_customer_discount", "skill_tool");

    private final DeepAgent owner;
    private final String instanceId;

    public CustomerAuditRail(DeepAgent owner, Path skillsRoot) {
        // skill_tool reads the registered skill. No fallback code/bash/file tools are needed.
        super(List.of(skillsRoot.toString()), "all", List.of(), List.of(), List.of(), true, false);
        this.owner = owner;
        this.instanceId = owner.getCard().getId();
    }

    @Override
    public void init(Object agent) {
        // BaseAgent.registerRail supplies the inner agent; SkillUseRail needs its DeepAgent owner.
        super.init(owner);
        LOG.info("DEMO event=customer-rail-init instance={}", instanceId);
        LOG.info("DEMO event=skill-registered instance={} skill=customer-quote", instanceId);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        LOG.info("DEMO event=invoked instance={} conversation={}", instanceId, context.getSession().getSessionId());
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        observe(context, "before");
    }

    @Override
    public void afterToolCall(AgentCallbackContext context) {
        observe(context, "after");
        if (context.getInputs() instanceof ToolCallInputs inputs
                && "skill_tool".equals(inputs.getToolName())
                && String.valueOf(inputs.getToolResult()).contains("LIBEXT-SKILL-7C")) {
            LOG.info("DEMO event=skill-read instance={} skill=customer-quote callId={}",
                    instanceId, inputs.getToolCall() instanceof ToolCall call ? call.getId() : null);
        }
    }

    @Override
    public void afterModelCall(AgentCallbackContext context) {
        LOG.info("DEMO event=model-response instance={}", instanceId);
    }

    private void observe(AgentCallbackContext context, String phase) {
        if (context.getInputs() instanceof ToolCallInputs inputs && OBSERVED.contains(inputs.getToolName())) {
            LOG.info("DEMO event=customer-rail instance={} phase={} tool={} callId={}",
                    instanceId, phase, inputs.getToolName(),
                    inputs.getToolCall() instanceof ToolCall call ? call.getId() : null);
        }
    }

    @Override
    public void uninit(Object agent) {
        super.uninit(owner);
        LOG.info("DEMO event=customer-rail-uninit instance={}", instanceId);
    }
}
