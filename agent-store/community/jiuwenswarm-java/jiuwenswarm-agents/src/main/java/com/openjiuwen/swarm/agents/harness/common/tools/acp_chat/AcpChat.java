/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.acp_chat;

/**
 * External ACP agent chat tool (stdio subprocess) — re-export facade.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/acp_chat/__init__.py}, which
 * re-exports the module-level {@code acp_chat} function ({@code __all__ = ["acp_chat"]}).
 *
 * <p>Python exposes a bare callable; Java has no module-level functions, so
 * this facade provides a static {@link #acpChat(String, String, boolean)}
 * (and a two-arg overload) that delegates to {@link AcpChatTool#acpChat}.
 * The {@code @ToolDefinition} annotation lives on the static method in
 * {@link AcpChatTool}; callers that want the agent runner to scan for it can
 * use {@code AnnotatedToolFactory.scan(AcpChatTool.class)}. This facade is the
 * plain-callable entry point mirroring the Python module.
 *
 * @since 0.2.5
 */
public final class AcpChat {

    private AcpChat() {
    }

    /**
     * Send a user message to an external ACP-compatible agent subprocess.
     *
     * <p>Re-export of {@link AcpChatTool#acpChat(String, String, boolean)}.
     *
     * @param agent      the profile key under {@code acp_agents}
     * @param message    the prompt text
     * @param newSession whether to restart the subprocess/ACP session
     * @return the agent response, or an {@code [ERROR] ...} string on failure
     */
    public static String acpChat(String agent, String message, boolean newSession) {
        return AcpChatTool.acpChat(agent, message, newSession);
    }

    /**
     * Convenience overload mirroring Python's default {@code new_session=False}.
     *
     * @param agent   the profile key
     * @param message the prompt text
     * @return the agent response, or an error string
     */
    public static String acpChat(String agent, String message) {
        return AcpChatTool.acpChat(agent, message);
    }
}
