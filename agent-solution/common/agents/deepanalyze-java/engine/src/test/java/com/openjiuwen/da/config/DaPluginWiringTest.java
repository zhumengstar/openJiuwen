/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.reactrails.toolkit.UnknownToolRail;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.compat.DaSharedPgRepository;
import com.openjiuwen.da.factory.DaAgentFactory;
import com.openjiuwen.da.handler.DaSessionMemoryRail;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.plugin.DaPluginLoader;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.toolcontext.DaReservedArgsRail;
import com.openjiuwen.da.toolcontext.DaRuntimeConfigRail;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.security.ToolPermissionHost;
import com.openjiuwen.harness.subagents.SubAgentConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 插件启动接线、声明工具解析和双路径子 Agent 配置测试。
 *
 * @since 0.1.4
 */
class DaPluginWiringTest {
    @TempDir
    Path tempDir;

    @Test
    void prepare_configuredRoots_installsPluginSnapshot() throws IOException {
        Path plugin = tempDir.resolve("plugins/example");
        Path skill = plugin.resolve("skills/example-skill");
        Files.createDirectories(skill);
        Files.writeString(skill.resolve("SKILL.md"), "---\ndescription: example\n---\nUse the example.");
        Files.writeString(plugin.resolve("plugin.json"),
                "{\"name\":\"example\",\"version\":\"1.0.0\",\"skills\":\"skills/\"}");
        DaProperties properties = new DaProperties();
        properties.getPlugins().setRoot(tempDir.resolve("plugins").toString());
        properties.getSkills().setLocalFallbackDir(tempDir.resolve("runtime-skills").toString());
        ObjectProvider<DaAgentSkillStore> stores = mock(ObjectProvider.class);

        DaPluginLoader.LoadResult result = DaEngineConfiguration.preparePlugins(properties, stores);

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(result.skillCount()).isEqualTo(1);
        assertThat(tempDir.resolve("runtime-skills/example-skill/SKILL.md")).exists();
    }

    @Test
    void prepare_repositoryState_disablesMatchingPlugin() throws IOException {
        Path plugin = tempDir.resolve("plugins/example");
        Path skill = plugin.resolve("skills/example-skill");
        Files.createDirectories(skill);
        Files.writeString(skill.resolve("SKILL.md"), "---\ndescription: example\n---\nUse the example.");
        Files.writeString(plugin.resolve("plugin.json"),
                "{\"name\":\"example\",\"version\":\"1.0.0\",\"skills\":\"skills/\"}");
        DaProperties properties = new DaProperties();
        properties.getPlugins().setRoot(tempDir.resolve("plugins").toString());
        properties.getSkills().setLocalFallbackDir(tempDir.resolve("runtime-skills").toString());
        ObjectProvider<DaAgentSkillStore> stores = mock(ObjectProvider.class);
        DaSharedPgRepository repository = mock(DaSharedPgRepository.class);
        when(repository.listDisabledPluginNames()).thenReturn(Set.of("example"));

        DaPluginLoader.LoadResult result = DaEngineConfiguration.preparePlugins(properties, stores, repository);

        assertThat(result.pluginCount()).isZero();
        assertThat(result.skillCount()).isZero();
        assertThat(tempDir.resolve("runtime-skills/example-skill")).doesNotExist();
    }

    @Test
    void resolve_declaredTools_usesRegisteredToolInstances() {
        String toolName = "plugin_wiring_probe";
        LocalFunction tool = newTool(toolName);
        Runner.resourceMgr().addTool(tool, null);
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("helper").name("helper").build())
                .metadata(Map.of(DaPluginLoader.DECLARED_TOOLS_METADATA, List.of(toolName, "unavailable_tool")))
                .build();
        try {
            DaEngineConfiguration.resolvePluginSubagentTools(List.of(subagent));

            assertThat(subagent.getTools()).containsExactly(tool);
        } finally {
            Runner.resourceMgr().removeTool(toolName, null, TagMatchStrategy.ALL, true);
        }
    }

    @Test
    void resolve_readOnlyAgent_rejectsWriteTool() {
        LocalFunction readTool = newTool("doc_grep");
        LocalFunction writeTool = newTool("write_file");
        Runner.resourceMgr().addTool(readTool, null);
        Runner.resourceMgr().addTool(writeTool, null);
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("reader").name("reader").build())
                .metadata(Map.of(DaPluginLoader.DECLARED_TOOLS_METADATA, List.of("doc_grep", "write_file"),
                        DaPluginLoader.READ_ONLY_METADATA, true))
                .build();
        try {
            DaEngineConfiguration.resolvePluginSubagentTools(List.of(subagent));

            assertThat(subagent.getTools()).containsExactly(readTool);
        } finally {
            Runner.resourceMgr().removeTool("doc_grep", null, TagMatchStrategy.ALL, true);
            Runner.resourceMgr().removeTool("write_file", null, TagMatchStrategy.ALL, true);
        }
    }

    @Test
    void select_subagentsDisabled_returnsEmptyList() {
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("helper").name("helper").build())
                .build();
        DaPluginLoader.LoadResult result = new DaPluginLoader.LoadResult(1, 0, List.of(subagent), List.of());

        assertThat(DaEngineConfiguration.selectPluginSubagents(result, false)).isEmpty();
        assertThat(DaEngineConfiguration.selectPluginSubagents(result, true)).containsExactly(subagent);
    }

    @Test
    void sharedConfig_singletonAndTaskFactory_exposeSameSubagent() {
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("helper").name("helper").build())
                .systemPrompt("Use verified evidence.")
                .build();
        DeepAgentConfig config = DeepAgentConfig.builder()
                .subagents(new ArrayList<>(List.of(subagent)))
                .build();
        AgentCard card = AgentCard.builder().id("plugin-parent").name("plugin-parent").build();
        DeepAgent singleton = HarnessFactory.createDeepAgent(card, config, null);
        singleton.ensureInitialized();
        DaAgentFactory factory = newFactory(singleton, config, card);
        DeepAgent task = null;
        try {
            task = asDeepAgent(factory.create());

            assertThat(singleton.getSubagents()).containsKey("helper");
            assertThat(task.getSubagents()).containsKey("helper");
            assertThat(task.getSubagents().get("helper")).isSameAs(singleton.getSubagents().get("helper"));
        } finally {
            if (task != null) {
                task.destroy();
            }
            singleton.destroy();
        }
    }

    @Test
    void enrich_pluginSubagent_propagatesPermissionsAndContextRails() throws Exception {
        Map<String, Object> permissions = Map.of(
                "enabled", true,
                "defaults", Map.of("*", "allow"),
                "tools", Map.of("bash", "ask"));
        ToolPermissionHost host = DaPermissionHost.create(tempDir, List.of());
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("secure-child").name("secure-child").build())
                .rails(new ArrayList<>(List.of(new UnknownToolRail())))
                .build();
        DeepAgentConfig config = DeepAgentConfig.builder()
                .subagents(new ArrayList<>(List.of(subagent)))
                .permissions(permissions)
                .permissionHost(host)
                .workspacePath(tempDir.toString())
                .autoCreateWorkspace(false)
                .build();
        DaProperties properties = new DaProperties();
        properties.getToolContext().setEnabled(true);
        properties.getToolContext().setConditionalTools(List.of("kb_search"));
        properties.getToolContext().setWebTools(List.of("web_search"));

        DaEngineConfiguration.enrichPluginSubagents(List.of(subagent), config, properties);
        DaEngineConfiguration.enrichPluginSubagents(List.of(subagent), config, properties);
        AgentCard card = AgentCard.builder().id("secure-parent").name("secure-parent").build();
        DeepAgent singleton = HarnessFactory.createDeepAgent(card, config, null);
        DeepAgent task = asDeepAgent(newFactory(singleton, config, card).create());
        DeepAgent actualChild = null;
        try {
            actualChild = task.createSubagent("secure-child", "secure-child-session");

            assertChildContextRails(actualChild, permissions, host);
            assertThat(actualChild.deepConfig().getRails().stream()
                    .filter(UnknownToolRail.class::isInstance)).hasSize(1);
        } finally {
            if (actualChild != null) {
                actualChild.destroy();
            }
            task.destroy();
            singleton.destroy();
        }
    }

    @Test
    void enrich_pluginSubagent_twoChildren_distinctPermissionRails() throws Exception {
        Map<String, Object> permissions = Map.of(
                "enabled", true,
                "defaults", Map.of("*", "allow"));
        ToolPermissionHost host = DaPermissionHost.create(tempDir, List.of());
        SubAgentConfig subagent = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id("twin-child").name("twin-child").build())
                .rails(new ArrayList<>(List.of(new UnknownToolRail())))
                .build();
        DeepAgentConfig config = DeepAgentConfig.builder()
                .subagents(new ArrayList<>(List.of(subagent)))
                .permissions(permissions)
                .permissionHost(host)
                .workspacePath(tempDir.toString())
                .autoCreateWorkspace(false)
                .build();
        DaProperties properties = new DaProperties();
        properties.getToolContext().setEnabled(false);

        DaEngineConfiguration.enrichPluginSubagents(List.of(subagent), config, properties);
        AgentCard card = AgentCard.builder().id("twin-parent").name("twin-parent").build();
        DeepAgent singleton = HarnessFactory.createDeepAgent(card, config, null);
        DeepAgent task = asDeepAgent(newFactory(singleton, config, card).create());
        DeepAgent firstChild = null;
        DeepAgent secondChild = null;
        try {
            firstChild = task.createSubagent("twin-child", "twin-child-first");
            secondChild = task.createSubagent("twin-child", "twin-child-second");

            PermissionInterruptRail firstRail = childPermissionRail(firstChild);
            PermissionInterruptRail secondRail = childPermissionRail(secondChild);
            assertThat(firstRail).isNotSameAs(secondRail);
            assertThat(firstRail.getHost()).isSameAs(host);
            assertThat(secondRail.getHost()).isSameAs(host);
            assertThat(firstRail.getStaticConfig()).isEqualTo(permissions);
            assertThat(secondRail.getStaticConfig()).isEqualTo(permissions);
        } finally {
            if (firstChild != null) {
                firstChild.destroy();
            }
            if (secondChild != null) {
                secondChild.destroy();
            }
            task.destroy();
            singleton.destroy();
        }
    }

    private static void assertChildContextRails(DeepAgent actualChild, Map<String, Object> permissions,
            ToolPermissionHost host) {
        List<Object> rails = actualChild.deepConfig().getRails();
        assertThat(rails).anyMatch(DaToolContextRail.class::isInstance);
        assertThat(rails).anyMatch(DaReservedArgsRail.class::isInstance);
        // 生命周期 rail（会话记忆、运行时配置）不进子 Agent rails：两者按主 Agent
        // 会话键解析，挂到子 Agent 会拿到错误键空间。权限 rail 也不进配置 rails，
        // 而是经 permissions/permissionHost 字段下沉，由 core 在子 Agent 实例上
        // 以子 Agent 自己的工作目录独立构建，避免并发子 Agent 共享 rail 实例。
        assertThat(rails).noneMatch(DaSessionMemoryRail.class::isInstance);
        assertThat(rails).noneMatch(DaRuntimeConfigRail.class::isInstance);
        assertThat(rails).noneMatch(PermissionInterruptRail.class::isInstance);
        assertThat(actualChild.deepConfig().getPermissions()).isEqualTo(permissions);
        assertThat(actualChild.deepConfig().getPermissionHost()).isSameAs(host);
        PermissionInterruptRail permissionRail = childPermissionRail(actualChild);
        assertThat(permissionRail.getHost()).isSameAs(host);
        assertThat(permissionRail.getStaticConfig()).isEqualTo(permissions);
    }

    private static PermissionInterruptRail childPermissionRail(DeepAgent child) {
        List<PermissionInterruptRail> permissionRails = child.getRails().stream()
                .filter(PermissionInterruptRail.class::isInstance)
                .map(PermissionInterruptRail.class::cast)
                .toList();
        assertThat(permissionRails).hasSize(1);
        return permissionRails.get(0);
    }

    private static DaAgentFactory newFactory(DeepAgent singleton, DeepAgentConfig config, AgentCard card) {
        DaProperties properties = new DaProperties();
        properties.getEmbeddedTools().setEnabled(false);
        properties.getToolContext().setEnabled(false);
        DaInitResult initResult = new DaInitResult(singleton, config, card, singleton.getAgent(), null);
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

    private static LocalFunction newTool(String name) {
        ToolCard card = ToolCard.builder().id(name).name(name).description("plugin wiring probe")
                .inputParams(Map.of("type", "object", "properties", Map.of(), "required", List.of()))
                .build();
        return new LocalFunction(card,
                (LocalFunction.ContextFunction) (inputs, kwargs) -> Map.of("result", "ok"));
    }
}
