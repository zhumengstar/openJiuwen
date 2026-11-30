/* Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved. */
package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.swarm.agents.harness.common.tools.SendFileToolkit;

import java.util.List;

/** Project-bound file delivery shared by Agent, Code and team-member runtimes. */
public final class SendFileToolProvider implements SwarmToolProvider {
    @Override
    public String id() {
        return "swarm.send_file";
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        return new SendFileToolkit(context.workspaceRoot()).getTools();
    }
}
