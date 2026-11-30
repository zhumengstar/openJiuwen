/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

/** Agent-server extension event names, including the Python-compatible scope. */
public final class AgentServerHookEvents {
    public static final String AGENT_SERVER_STARTED = "agent_server:agent_server_started";
    public static final String AGENT_SERVER_STOPPED = "agent_server:agent_server_stopped";
    public static final String BEFORE_CHAT_REQUEST = "agent_server:before_chat_request";
    public static final String MEMORY_BEFORE_CHAT = "agent_server:memory_before_chat";
    public static final String MEMORY_AFTER_CHAT = "agent_server:memory_after_chat";
    public static final String BEFORE_SYSTEM_PROMPT_BUILD = "agent_server:before_system_prompt_build";

    private AgentServerHookEvents() {
    }
}
