/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.da.tools.DaSkillTools;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 原版插件启动加载、技能调用和子 Agent 装配测试。
 *
 * @since 0.1.4
 */
@EnabledIfSystemProperty(named = "da.plugin.test.root", matches = ".+")
class DaPluginLoaderTest {
    @TempDir
    Path tempDir;

    @Test
    void load_originalPlugins_installsSkillsAndAgents() throws IOException {
        DaPluginLoader.LoadResult result = loadOriginal(Set.of());
        Path skillsRoot = tempDir.resolve("skills");

        assertThat(result.pluginCount()).isEqualTo(2);
        assertThat(result.skillCount()).isEqualTo(22);
        assertThat(result.subagents()).hasSize(2);
        assertThat(directories(skillsRoot)).hasSize(22);
        String evidence = Files.readString(skillsRoot.resolve("evidence-chain/SKILL.md"));
        assertThat(evidence).contains("证据超链接规范").contains("证据链接自检")
                .doesNotContain("<!-- @include");
        assertThat(result.subagents()).extracting(agent -> agent.getAgentCard().getName())
                .containsExactlyInAnyOrder("judicial-verifier", "judicial-extractor");
        assertThat(result.subagents()).extracting(SubAgentConfig::getMaxIterations).contains(30, 50);
    }

    @Test
    void load_secondRun_doesNotRewriteUnchangedAssets() throws IOException {
        DaPluginLoader.LoadResult first = loadOriginal(Set.of());
        assertThat(first.skillCount()).isEqualTo(22);
        Path skill = tempDir.resolve("skills/evidence-chain/SKILL.md");
        FileTime before = Files.getLastModifiedTime(skill);

        DaPluginLoader.LoadResult second = DaPluginLoader.load(
                pluginRoot(), tempDir.resolve("skills"), Set.of());

        assertThat(second.skillCount()).isEqualTo(22);
        assertThat(Files.getLastModifiedTime(skill)).isEqualTo(before);
    }

    @Test
    void load_databaseSkillName_removesSupersededPluginDirectory() throws IOException {
        loadOriginal(Set.of());
        Path databaseDirectory = tempDir.resolve("skills/database-owned");
        Files.createDirectories(databaseDirectory);
        Files.writeString(databaseDirectory.resolve(".da-materialized"), "database-owned\tplugin");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                pluginRoot(), tempDir.resolve("skills"), Set.of("evidence-chain"));

        assertThat(result.skillCount()).isEqualTo(21);
        assertThat(tempDir.resolve("skills/evidence-chain")).doesNotExist();
        assertThat(databaseDirectory).exists();
        assertThat(directories(tempDir.resolve("skills"))).hasSize(22);
    }

    @Test
    void loadAndRegister_originalSkills_areInvocable() throws IOException {
        loadOriginal(Set.of());
        SkillManager manager = new SkillManager("da-plugin-test", ignored -> new LocalFsOperation(null));
        manager.register(tempDir.resolve("skills"));
        DaSkillTools.SkillInvokeTool invoke = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput listed = asToolOutput(new DaSkillTools.ListSkillsTool(manager).invoke(Map.of(), Map.of()));
        assertThat(dataMap(listed).get("total")).isEqualTo(22);
        for (Path directory : directories(tempDir.resolve("skills"))) {
            if ("database-owned".equals(directory.getFileName().toString())) {
                continue;
            }
            ToolOutput result = asToolOutput(invoke.invoke(Map.of("skill_name", directory.getFileName().toString(),
                    "input", "usability", "mode", "inline", "confirm", true), Map.of()));
            assertThat(result.isSuccess()).as(directory.getFileName().toString()).isTrue();
            assertThat(dataMap(result).get("mode")).isEqualTo("inline");
        }
    }

    @Test
    void loadedAgents_canBeCreatedByCore() throws IOException {
        DaPluginLoader.LoadResult result = loadOriginal(Set.of());
        DeepAgent parent = HarnessFactory.createDeepAgent(
                DeepAgentConfig.builder().subagents(new java.util.ArrayList<>(result.subagents())).build());
        try {
            assertThat(result.subagents()).hasSize(2);
            DeepAgent verifier = parent.createSubagent("judicial-verifier", "verify-session");
            DeepAgent extractor = parent.createSubagent("judicial-extractor", "extract-session");
            assertThat(verifier.getConfig().getSystemPrompt()).contains("严格验证");
            assertThat(extractor.getConfig().getSystemPrompt()).isNotBlank();
        } finally {
            parent.destroy();
        }
    }

    private static Path pluginRoot() {
        return Path.of(System.getProperty("da.plugin.test.root"));
    }

    private DaPluginLoader.LoadResult loadOriginal(Set<String> databaseSkillNames) {
        return DaPluginLoader.load(pluginRoot(),
                tempDir.resolve("skills"), databaseSkillNames);
    }

    private static List<Path> directories(Path root) throws IOException {
        try (Stream<Path> entries = Files.list(root)) {
            return entries.filter(Files::isDirectory).toList();
        }
    }

    private static ToolOutput asToolOutput(Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput");
    }

    private static Map<?, ?> dataMap(ToolOutput result) {
        if (result.getData() instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map data");
    }
}
