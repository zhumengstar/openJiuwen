/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

/**
 * Tools for JiuWenSwarm AgentServer.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.__init__}.
 *
 * <p>This class is a re-export facade collecting the public tool types that
 * consumers register with the agent. Referencing the types through this facade
 * keeps import sites stable as the underlying package layout evolves.
 *
 * <p><b>Deferred:</b> Several tool classes ({@code MemoryTools},
 * {@code SendFileToolkit}, {@code SkillToolkit}, {@code SkillRetrievalToolkit},
 * {@code SymphonyToolkit}) are being translated by background agents. Until
 * those files exist, only the classes already translated are referenced here.
 */
public final class Tools {

    private Tools() {
    }

    // Small utility classes (fully translated):
    public static final Class<SslConfig> SSL_CONFIG = SslConfig.class;
    public static final Class<BrowserTimeoutPolicy> BROWSER_TIMEOUT_POLICY = BrowserTimeoutPolicy.class;
    public static final Class<BashToolSafety> BASH_TOOL_SAFETY = BashToolSafety.class;
    public static final Class<McpToolkits> MCP_TOOLKITS = McpToolkits.class;
    public static final Class<TodoCompat> TODO_COMPAT = TodoCompat.class;

    // Larger tool classes (translated by background agents — reference by name
    // to avoid compile errors until the files exist):
    //   CommandTools, TaskTools, SendFileToolkit, SkillToolkit,
    //   BrowserTools, SearchTools, WebFetchTools, MemoryTools,
    //   SymphonyToolkit, SkillRetrievalToolkit, etc.
    // These will be added to this facade once their files compile.
}
