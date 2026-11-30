/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.factory.DaAgentFactory;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.toolcontext.DaServiceTools;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 真实 Node 插件工具发现、调用、冲突和双路径生命周期测试。
 *
 * @since 0.1.4
 */
class DaPluginToolsTest {
    private static final List<String> TOOL_NAMES = List.of("good_tool", "named_tool", "error_tool");

    @TempDir
    Path tempDir;

    @BeforeEach
    void requireNode() {
        Assumptions.assumeTrue(nodeAvailable(), "Node.js is unavailable");
    }

    @AfterEach
    void removeTools() {
        for (String name : TOOL_NAMES) {
            Runner.resourceMgr().removeTool(name, null, TagMatchStrategy.ALL, true);
        }
    }

    @Test
    void start_mixedModules_discoversAndInvokesValidTools() throws Exception {
        DaPluginLoader.LoadResult loaded = writeAndLoadPlugin();
        DaPluginTools runtime = DaPluginTools.start(loaded.tools(), new DaProperties.Plugins());
        DeepAgent agent = newAgent("plugin-tools-main");
        try {
            runtime.attach(agent);

            assertThat(runtime.toolCount()).isEqualTo(3);
            assertThat(Runner.resourceMgr().getTool("bad_tool")).isNull();
            Map<?, ?> good = invokeData("good_tool");
            assertThat(good.get("result")).isEqualTo("ok");
            assertThat(invokeData("named_tool").get("result")).isEqualTo("named");
            assertThat(String.valueOf(invokeData("error_tool").get("error"))).contains("boom");
        } finally {
            agent.destroy();
            runtime.close();
        }
    }

    @Test
    void taskFactory_sharedRuntime_survivesOtherAgentDestroy() throws Exception {
        DaPluginLoader.LoadResult loaded = writeAndLoadPlugin();
        DaPluginTools runtime = DaPluginTools.start(loaded.tools(), new DaProperties.Plugins());
        DeepAgent singleton = newAgent("plugin-tools-singleton");
        AgentCard card = AgentCard.builder().id("plugin-tools-factory").name("plugin-tools-factory").build();
        DaAgentFactory factory = newFactory(singleton, card, runtime);
        DeepAgent task = null;
        try {
            runtime.attach(singleton);
            task = asDeepAgent(factory.create());
            assertThat(Runner.resourceMgr().getTool("good_tool")).isNotNull();

            singleton.destroy();

            assertThat(invokeData("good_tool").get("result")).isEqualTo("ok");
        } finally {
            if (task != null) {
                task.destroy();
            }
            singleton.destroy();
            runtime.close();
        }
    }

    @Test
    void attach_hostToolConflict_preservesHostTool() throws Exception {
        DaPluginLoader.LoadResult loaded = writeAndLoadPlugin();
        DaPluginTools runtime = DaPluginTools.start(loaded.tools(), new DaProperties.Plugins());
        DeepAgent host = newAgent("plugin-tools-host");
        LocalFunction hostTool = newTool("good_tool");
        host.registerHarnessTool(hostTool);
        try {
            runtime.attach(host);

            assertThat(Runner.resourceMgr().getTool("good_tool")).isSameAs(hostTool);
            assertThat(invokeData("good_tool").get("result")).isEqualTo("host");
        } finally {
            host.destroy();
            runtime.close();
        }
    }

    private DaPluginLoader.LoadResult writeAndLoadPlugin() throws IOException {
        Path plugin = tempDir.resolve("plugins/example");
        Path tools = plugin.resolve("tools");
        Files.createDirectories(tools);
        Files.writeString(tools.resolve("good.js"), "export default { name: 'good_tool',"
                + "description: 'A good test tool', async execute(input) { return { result: 'ok' }; } };");
        Files.writeString(tools.resolve("named.js"),
                "export const tool = { name: 'named_tool', execute() { console.log('diagnostic');"
                        + "return { result: 'named' }; } };");
        Files.writeString(tools.resolve("error.js"),
                "export default { name: 'error_tool', execute() { throw new Error('boom'); } };");
        Files.writeString(tools.resolve("bad.js"), "export default { notName: 'bad_tool', notExecute: true };");
        Files.writeString(plugin.resolve("plugin.json"),
                "{\"name\":\"example\",\"skills\":[],\"tools\":[{\"file\":\"tools/good.js\"},"
                        + "{\"file\":\"tools/named.js\"},{\"file\":\"tools/error.js\"},"
                        + "{\"file\":\"tools/bad.js\"}]}");
        return DaPluginLoader.load(plugin.getParent(), tempDir.resolve("skills"), Set.of());
    }

    private static DeepAgent newAgent(String id) {
        AgentCard card = AgentCard.builder().id(id).name(id).build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, DeepAgentConfig.builder().build(), null);
        agent.ensureInitialized();
        return agent;
    }

    private static DaAgentFactory newFactory(DeepAgent singleton, AgentCard card, DaPluginTools runtime) {
        DaProperties properties = new DaProperties();
        properties.getEmbeddedTools().setEnabled(false);
        properties.getToolContext().setEnabled(false);
        DaInitResult initResult = new DaInitResult(singleton, DeepAgentConfig.builder().build(), card,
                singleton.getAgent(), null, DaServiceTools.none(), null, null, runtime);
        ObjectProvider<DaSkillMaterializer> materializers = mock(ObjectProvider.class);
        return new DaAgentFactory(initResult, false, false, null, null, null, properties,
                null, null, materializers);
    }

    private static DeepAgent asDeepAgent(Object created) {
        if (created instanceof DeepAgent agent) {
            return agent;
        }
        throw new AssertionError("expected DeepAgent");
    }

    private static Map<?, ?> invokeData(String name) throws Exception {
        Tool tool = Runner.resourceMgr().getTool(name);
        assertThat(tool).isNotNull();
        Object raw = tool.invoke(Map.of("query", "ping"), Map.of());
        assertThat(raw).isInstanceOf(ToolOutput.class);
        if (raw instanceof ToolOutput output && output.getData() instanceof Map<?, ?> data) {
            return data;
        }
        throw new AssertionError("expected map ToolOutput data");
    }

    private static LocalFunction newTool(String name) {
        ToolCard card = ToolCard.builder().id(name).name(name).description("host tool")
                .inputParams(Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")),
                        "required", List.of("query")))
                .build();
        return new LocalFunction(card,
                (LocalFunction.ContextFunction) (inputs, kwargs) -> ToolOutput.success(Map.of("result", "host")));
    }

    private static boolean nodeAvailable() {
        try {
            ProcessBuilder builder = new ProcessBuilder("node", "--version");
            // 合并并读尽输出流，避免缓冲填满让 waitFor 永久阻塞
            builder.redirectErrorStream(true);
            Process process = builder.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                reader.lines().count();
            }
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException | InterruptedException ex) {
            return false;
        }
    }
}
