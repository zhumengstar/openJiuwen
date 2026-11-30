/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.library;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The original library rail only observes its price tool.
 *
 * @since 0.1.2
 */
public final class BasePriceAuditRail extends AgentRail {
    private static final Logger LOG = LoggerFactory.getLogger(BasePriceAuditRail.class);

    private final String instanceId;

    public BasePriceAuditRail(String instanceId) {
        this.instanceId = instanceId;
    }

    @Override
    public void init(Object agent) {
        LOG.info("DEMO event=base-rail-init instance={}", instanceId);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        if (context.getInputs() instanceof ToolCallInputs inputs && "lookup_price".equals(inputs.getToolName())) {
            LOG.info("DEMO event=base-rail instance={} phase=before tool=lookup_price callId={}",
                    instanceId, inputs.getToolCall() instanceof ToolCall call ? call.getId() : null);
        }
    }

    @Override
    public void afterToolCall(AgentCallbackContext context) {
        if (context.getInputs() instanceof ToolCallInputs inputs && "lookup_price".equals(inputs.getToolName())) {
            LOG.info("DEMO event=base-rail instance={} phase=after tool=lookup_price callId={}",
                    instanceId, inputs.getToolCall() instanceof ToolCall call ? call.getId() : null);
        }
    }

    @Override
    public void uninit(Object agent) {
        LOG.info("DEMO event=base-rail-uninit instance={}", instanceId);
    }
}
