/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;

import java.util.List;
import java.util.Map;

/**
 * Converts validated actions into the existing ReAct ToolCall contract.
 */
final class FastIntentToolCallFactory {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FastIntentToolCallFactory.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FastIntentToolCallFactory() {
    }

    static AssistantMessage create(FastIntentDirective directive) throws JsonProcessingException {
        if (directive.catalogVersion() <= 0 || !directive.invocation().owns(directive.directiveId())
                || directive.action() == null || !"a2a_delegate".equals(directive.action().toolName())) {
            throw new IllegalStateException("FAST_INTENT_INVALID_DIRECTIVE");
        }
        ToolCall call = ToolCall.builder().id(directive.directiveId()).name(directive.action().toolName())
                .arguments(MAPPER.writeValueAsString(directive.action().arguments())).type("function").build();
        LOG.info(
                "Fast intent synthetic=true realModelCalled=false directiveId={} intentId={} catalogVersion={} tool={}",
                directive.directiveId(), directive.intentId(), directive.catalogVersion(), call.getName());
        return AssistantMessage.builder().role("assistant").content("").toolCalls(List.of(call))
                .finishReason("tool_calls").metadata(Map.of("synthetic", true, "directiveId", directive.directiveId(),
                        "intentId", directive.intentId(), "catalogVersion", directive.catalogVersion()))
                .build();
    }
}
