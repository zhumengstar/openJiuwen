/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.a;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.example.authflow.common.DemoPolicy;
import com.openjiuwen.example.authflow.common.IdentityScope;
import com.openjiuwen.example.authflow.common.MockAuthflowModelClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Outbound authorization on agent-a: before the model's call to the remote agent-b tool
 * becomes a delegation, checks that the caller of this conversation holds the
 * {@code a2a:delegate} role.
 *
 * <p>Runs at priority 140 — above business rails, below the runtime's reserved guardrail
 * band — and in particular ahead of the runtime's delegation interrupt rail (default
 * tier 50). A denial uses the same context effects the runtime rails use
 * ({@code _skip_tool} plus a refused tool result), which both ends the call and
 * suppresses the delegation interrupt.</p>
 *
 * @since 2026-10-21
 */
public class DelegateGuardRail extends AgentRail {
    /** Prefix the demo asserts on denied calls. */
    public static final String DENIED_PREFIX = "[AUTHFLOW_DENY] ";

    private static final Logger LOGGER = LoggerFactory.getLogger(DelegateGuardRail.class);

    private static final String SKIP_TOOL_KEY = "_skip_tool";

    private final String namespace;

    /**
     * Creates the rail.
     *
     * @param namespace IdentityScope namespace to resolve the caller from
     */
    public DelegateGuardRail(String namespace) {
        this.namespace = namespace;
        setPriority(140);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        ToolCall toolCall = inputs.getToolCall() instanceof ToolCall call ? call : null;
        String toolName = toolCall != null && toolCall.getName() != null ? toolCall.getName() : inputs.getToolName();
        if (!MockAuthflowModelClient.REMOTE_TOOL.equals(toolName)) {
            return;
        }
        String userId = callerOf(ctx).orElse(IdentityScope.Bound.ANONYMOUS_USER);
        DemoPolicy.Decision decision = DemoPolicy.checkDelegate(userId);
        if (decision.allowed()) {
            LOGGER.info("Delegate allow user={} tool={}", userId, toolName);
            return;
        }
        reject(ctx, inputs, toolCall, decision.reason());
    }

    private Optional<String> callerOf(AgentCallbackContext ctx) {
        if (ctx.getSession() == null || ctx.getSession().getSessionId() == null) {
            return Optional.empty();
        }
        return IdentityScope.find(namespace, ctx.getSession().getSessionId())
                .map(IdentityScope.Bound::userIdOrAnonymous);
    }

    private void reject(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall toolCall, String reason) {
        String message = DENIED_PREFIX + reason;
        String toolCallId = toolCall != null && toolCall.getId() != null ? toolCall.getId() : "";
        ctx.getExtra().put(SKIP_TOOL_KEY, Boolean.TRUE);
        inputs.setToolResult(message);
        inputs.setToolMsg(ToolMessage.builder().content(message).toolCallId(toolCallId).build());
        LOGGER.info("Delegate deny reason={} toolCallId={}", reason, toolCallId);
    }
}
