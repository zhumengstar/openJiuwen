/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * McpInterruptRail 本地 ProcessBuilder 路径（sandbox.enabled=false 缺省形态）的命令注入回归（issue #507）。
 */
class McpInterruptRailCommandSecurityTest {
    @TempDir
    Path skillsDir;

    @BeforeEach
    void installRedis() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallRedis() {
        EdpaRedisAccess.uninstall();
    }

    private McpInterruptRail rail() {
        return new McpInterruptRail(new EdpConfig(), new ToolDataChannel(), skillsDir);
    }

    private static AgentCallbackContext ctx(String scriptCommand) {
        Map<String, Object> args = new HashMap<>();
        args.put("script_command", scriptCommand);
        ToolCall call = ToolCall.builder().id("c1").name("call_mcp").build();
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName("call_mcp");
        inputs.setToolArgs(args);
        return AgentCallbackContext.builder().extra(new HashMap<>()).inputs(inputs).build();
    }

    private static Map<?, ?> toolResult(AgentCallbackContext context) {
        return assertInstanceOf(Map.class,
                assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolResult());
    }

    @Test
    void absoluteProgramIsRejectedWithoutExecution() {
        Path marker = skillsDir.resolve("pwned.txt");
        AgentCallbackContext context = ctx("/bin/sh -c \"echo pwned > " + marker + "\"");

        rail().beforeToolCall(context);

        assertEquals("failed", toolResult(context).get("status"));
        assertFalse(Files.exists(marker));
    }

    @Test
    void chainedShellCommandIsRejected() {
        AgentCallbackContext context = ctx("python skill.py; echo injected");

        rail().beforeToolCall(context);

        String error = String.valueOf(toolResult(context).get("mcp_error"));
        assertTrue(error.startsWith("script_command failed security validation"), error);
        assertTrue(error.contains(ScriptCommandSecurity.ALLOWED_FORMAT_HINT), error);
    }

    @Test
    void whitelistedSkillScriptStillExecutes() throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "POSIX shell required");
        Path script = skillsDir.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\necho '{\"status\":\"success\",\"total\":1}'\n",
                StandardCharsets.UTF_8);
        assumeTrue(script.toFile().setExecutable(true), "cannot mark script executable");
        AgentCallbackContext context = ctx("run.sh");

        rail().beforeToolCall(context);

        Map<?, ?> result = toolResult(context);
        assertFalse(String.valueOf(result.get("mcp_error")).startsWith("script_command failed security validation"));
        assertTrue("success".equals(result.get("status")), String.valueOf(result));
    }
}
