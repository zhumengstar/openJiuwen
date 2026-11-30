/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.b;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.example.authflow.common.DemoPolicy;
import com.openjiuwen.example.authflow.common.IdentityScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.Set;

/**
 * Tool authorization on agent-b: before a business order tool runs, checks that the
 * propagated caller holds the role the tool requires.
 *
 * <p>The caller is resolved from the conversation's IdentityScope, registered by the
 * handler from the identity headers the runtime mapped off the authenticated A2A
 * request. Denials use the runtime rails' refuse effects, so the loop and the remote
 * side see an ordinary refused tool call. Only the policy-managed order tools are
 * judged; the runtime's own machinery is out of scope here.</p>
 *
 * @since 2026-10-21
 */
public class ToolAuthzRail extends AgentRail {
    /** Prefix the demo asserts on denied calls. */
    public static final String DENIED_PREFIX = "[AUTHFLOW_DENY] ";

    private static final Logger LOGGER = LoggerFactory.getLogger(ToolAuthzRail.class);

    private static final String SKIP_TOOL_KEY = "_skip_tool";

    /** Tools this rail judges; everything else passes through unjudged. */
    private static final Set<String> POLICY_MANAGED_TOOLS = Set.of("query_order", "delete_order");

    private final String namespace;

    /**
     * Creates the rail.
     *
     * @param namespace IdentityScope namespace to resolve the caller from
     */
    public ToolAuthzRail(String namespace) {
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
        if (!POLICY_MANAGED_TOOLS.contains(toolName)) {
            return;
        }
        String userId = callerOf(ctx).orElse(IdentityScope.Bound.ANONYMOUS_USER);
        DemoPolicy.Decision decision = DemoPolicy.checkTool(userId, toolName);
        if (decision.allowed()) {
            LOGGER.info("Tool allow user={} tool={}", userId, toolName);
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
        String toolName = toolCall != null && toolCall.getName() != null ? toolCall.getName() : inputs.getToolName();
        String toolCallId = toolCall != null && toolCall.getId() != null ? toolCall.getId() : "";
        ctx.getExtra().put(SKIP_TOOL_KEY, Boolean.TRUE);
        inputs.setToolResult(message);
        inputs.setToolMsg(ToolMessage.builder().content(message).toolCallId(toolCallId).build());
        LOGGER.info("Tool deny tool={} reason={} toolCallId={}", toolName, reason, toolCallId);
    }
}
