/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.da.compat.DaSharedPgRepository;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 插件清单、include、所有权和失败隔离测试。
 *
 * @since 0.1.4
 */
class DaPluginLoaderContractTest {
    @TempDir
    Path tempDir;

    @Test
    void load_manifestFormsAndInclude_installsCapabilities() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "alpha", true);
        writeSkillPlugin(plugins, "beta", false);
        writeAgent(plugins.resolve("alpha"));

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(2);
        assertThat(result.skillCount()).isEqualTo(2);
        assertThat(result.subagents()).hasSize(1);
        String skill = Files.readString(tempDir.resolve("skills/one/SKILL.md"));
        assertThat(skill).contains("shared guidance").doesNotContain("<!-- @include");
        assertThat(result.subagents().get(0).getAgentCard().getName()).isEqualTo("helper-agent");
        assertThat(result.subagents().get(0).getMaxIterations()).isEqualTo(30);
        assertThat(result.subagents().get(0).getMetadata()).containsEntry(
                DaPluginLoader.DECLARED_TOOLS_METADATA, List.of("kb_search", "expand"));
    }

    @Test
    void load_includeEscapingPlugin_skipsOnlyBadPlugin() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "good", false);
        Path badSkill = plugins.resolve("bad/skills/bad");
        Files.createDirectories(badSkill);
        Files.writeString(badSkill.resolve("SKILL.md"), "---\ndescription: bad\n---\n"
                + "<!-- @include ../../../../outside.md -->");
        Files.writeString(plugins.resolve("bad/plugin.json"), "{\"name\":\"bad\",\"skills\":\"skills/\"}");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(tempDir.resolve("skills/two")).exists();
        assertThat(tempDir.resolve("skills/bad")).doesNotExist();
    }

    @Test
    void load_absoluteInclude_skipsBadPlugin() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        Path badSkill = plugins.resolve("bad/skills/bad");
        Files.createDirectories(badSkill);
        Path shared = plugins.resolve("bad/_shared/shared.md");
        Files.createDirectories(shared.getParent());
        Files.writeString(shared, "shared guidance");
        String reference = shared.toString().replace('\\', '/');
        Files.writeString(badSkill.resolve("SKILL.md"), "---\ndescription: bad\n---\n"
                + "<!-- @include " + reference + " -->");
        Files.writeString(plugins.resolve("bad/plugin.json"), "{\"name\":\"bad\",\"skills\":\"skills/\"}");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isZero();
        assertThat(tempDir.resolve("skills/bad")).doesNotExist();
    }

    @Test
    void load_foreignAndDatabaseDirectories_arePreserved() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "alpha", true);
        writeSkillPlugin(plugins, "beta", false);
        Path userDirectory = tempDir.resolve("skills/one");
        Files.createDirectories(userDirectory);
        Files.writeString(userDirectory.resolve("SKILL.md"), "user content");
        Path databaseDirectory = tempDir.resolve("skills/two");
        Files.createDirectories(databaseDirectory);
        Files.writeString(databaseDirectory.resolve(".da-materialized"), "two\tplugin");
        Files.writeString(databaseDirectory.resolve("SKILL.md"), "database content");

        DaPluginLoader.load(plugins, tempDir.resolve("skills"), Set.of());

        assertThat(userDirectory.resolve("SKILL.md")).hasContent("user content");
        assertThat(databaseDirectory.resolve("SKILL.md")).hasContent("database content");
        assertThat(userDirectory.resolve(".da-plugin")).doesNotExist();
        assertThat(databaseDirectory.resolve(".da-plugin")).doesNotExist();
    }

    @Test
    void load_databaseName_removesOnlyPluginOwnedDirectory() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "alpha", true);
        Path owned = tempDir.resolve("skills/one");
        Files.createDirectories(owned);
        Files.writeString(owned.resolve(".da-plugin"), "alpha\t1.0.0");
        Path database = tempDir.resolve("skills/database");
        Files.createDirectories(database);
        Files.writeString(database.resolve(".da-materialized"), "one\tplugin");

        DaPluginLoader.load(plugins, tempDir.resolve("skills"), Set.of("one"));

        assertThat(owned).doesNotExist();
        assertThat(database).exists();
    }

    @Test
    void load_missingRoot_cleansOnlyStalePluginAssets() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        Path stale = tempDir.resolve("skills/stale");
        Files.createDirectories(stale);
        Files.writeString(stale.resolve(".da-plugin"), "old\t1.0.0");
        Path foreign = tempDir.resolve("skills/foreign");
        Files.createDirectories(foreign);
        Files.writeString(foreign.resolve("SKILL.md"), "keep");

        DaPluginLoader.load(plugins, tempDir.resolve("skills"), Set.of());

        assertThat(stale).doesNotExist();
        assertThat(foreign).exists();
    }

    @Test
    void load_toolDeclarations_capturesOnlyValidModules() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        Path toolDirectory = plugins.resolve("alpha/tools");
        Files.createDirectories(toolDirectory);
        Files.writeString(toolDirectory.resolve("good.js"), "export default { name: 'unused' };");
        Files.writeString(tempDir.resolve("outside.js"), "invalid");
        Files.writeString(plugins.resolve("alpha/plugin.json"),
                "{\"name\":\"alpha\",\"skills\":[],\"tools\":[{\"file\":\"tools/good.js\"},"
                        + "{\"file\":\"../../outside.js\"}]}");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(result.tools()).hasSize(1);
        assertThat(result.tools().get(0).pluginName()).isEqualTo("alpha");
        assertThat(result.tools().get(0).moduleFile().getFileName().toString()).isEqualTo("good.js");
    }

    @Test
    void load_symlinkedPluginDirectory_skipsPlugin() throws IOException {
        Path externalRoot = tempDir.resolve("external");
        writeSkillPlugin(externalRoot, "outside", true);
        Path plugins = tempDir.resolve("plugins");
        Files.createDirectories(plugins);
        createSymbolicLinkOrSkip(plugins.resolve("linked"), externalRoot.resolve("outside"));

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isZero();
        assertThat(tempDir.resolve("skills/one")).doesNotExist();
    }

    @Test
    void load_controlCharacterSkillName_skipsOnlyBadPlugin() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "good", false);
        Path badSkill = plugins.resolve("bad/skills/bad");
        Files.createDirectories(badSkill);
        String invalidName = "bad" + Character.toString(0) + "name";
        Files.writeString(badSkill.resolve("SKILL.md"),
                "---\nname: " + invalidName + "\ndescription: bad\n---\ninvalid");
        Files.writeString(plugins.resolve("bad/plugin.json"), "{\"name\":\"bad\",\"skills\":\"skills/\"}");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(tempDir.resolve("skills/two")).exists();
    }

    @Test
    void load_relativeRoots_installsBothManifestForms() throws IOException {
        Files.createDirectories(Path.of("target"));
        Path testRoot = Files.createTempDirectory(Path.of("target"), "relative-plugins-");
        try {
            Path plugins = testRoot.resolve("plugins");
            writeSkillPlugin(plugins, "alpha", true);
            writeSkillPlugin(plugins, "beta", false);

            DaPluginLoader.LoadResult result = DaPluginLoader.load(
                    plugins, testRoot.resolve("skills"), Set.of());

            assertThat(testRoot.isAbsolute()).isFalse();
            assertThat(result.pluginCount()).isEqualTo(2);
            assertThat(result.skillCount()).isEqualTo(2);
            assertThat(testRoot.resolve("skills/one/SKILL.md")).exists();
            assertThat(testRoot.resolve("skills/two/SKILL.md")).exists();
        } finally {
            deleteRecursively(testRoot);
        }
    }

    @Test
    void load_samePluginNewVersion_updatesOwnedSkill() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "alpha", true);
        DaPluginLoader.load(plugins, tempDir.resolve("skills"), Set.of());
        Path manifest = plugins.resolve("alpha/plugin.json");
        Files.writeString(manifest, Files.readString(manifest).replace("1.0.0", "2.0.0"));
        Files.writeString(plugins.resolve("alpha/skills/one/SKILL.md"),
                "---\ndescription: test skill\n---\nupdated guidance");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(tempDir.resolve("skills/one/.da-plugin")).hasContent("alpha\t2.0.0");
        assertThat(tempDir.resolve("skills/one/SKILL.md")).hasContent(
                "---\ndescription: test skill\n---\nupdated guidance");
    }

    @Test
    void load_duplicateAgentName_skipsConflictingPlugin() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeAgentOnlyPlugin(plugins, "alpha");
        writeAgentOnlyPlugin(plugins, "beta");

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of());

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(result.subagents()).hasSize(1);
    }

    @Test
    void load_disabledPlugin_skipsAllCapabilityTypes() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeFullPlugin(plugins, "enabled");
        writeFullPlugin(plugins, "disabled");
        DaSharedPgRepository repository = mock(DaSharedPgRepository.class);
        when(repository.listDisabledPluginNames()).thenReturn(Set.of("disabled"));

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of(), repository);

        assertThat(result.pluginCount()).isEqualTo(1);
        assertThat(result.skillCount()).isEqualTo(1);
        assertThat(result.subagents()).singleElement().satisfies(
                agent -> assertThat(agent.getAgentCard().getName()).isEqualTo("enabled-agent"));
        assertThat(result.tools()).singleElement().satisfies(
                tool -> assertThat(tool.pluginName()).isEqualTo("enabled"));
        assertThat(tempDir.resolve("skills/enabled-skill")).exists();
        assertThat(tempDir.resolve("skills/disabled-skill")).doesNotExist();
    }

    @Test
    void load_disabledPlugin_cleansStaleSkillDespiteAnotherFailure() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeSkillPlugin(plugins, "disabled", true);
        Path badSkill = plugins.resolve("bad/skills/bad");
        Files.createDirectories(badSkill);
        Files.writeString(badSkill.resolve("SKILL.md"), "invalid");
        Files.writeString(plugins.resolve("bad/plugin.json"),
                "{\"name\":\"bad\",\"skills\":[\"skills/bad\"]}");
        Path stale = tempDir.resolve("skills/one");
        Files.createDirectories(stale);
        Files.writeString(stale.resolve(".da-plugin"), "disabled\t1.0.0");
        DaSharedPgRepository repository = mock(DaSharedPgRepository.class);
        when(repository.listDisabledPluginNames()).thenReturn(Set.of("disabled"));

        DaPluginLoader.load(plugins, tempDir.resolve("skills"), Set.of(), repository);

        assertThat(stale).doesNotExist();
    }

    @Test
    void load_repositoryQueryFailure_failsClosedAndCleansPluginSkills() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        writeFullPlugin(plugins, "enabled");
        Path stale = tempDir.resolve("skills/stale");
        Files.createDirectories(stale);
        Files.writeString(stale.resolve(".da-plugin"), "old\t1.0.0");
        Path foreign = tempDir.resolve("skills/foreign");
        Files.createDirectories(foreign);
        Files.writeString(foreign.resolve("SKILL.md"), "keep");
        DaSharedPgRepository repository = mock(DaSharedPgRepository.class);
        when(repository.listDisabledPluginNames()).thenThrow(new DataAccessResourceFailureException("unavailable"));

        DaPluginLoader.LoadResult result = DaPluginLoader.load(
                plugins, tempDir.resolve("skills"), Set.of(), repository);

        assertThat(result.pluginCount()).isZero();
        assertThat(result.skillCount()).isZero();
        assertThat(result.subagents()).isEmpty();
        assertThat(result.tools()).isEmpty();
        assertThat(tempDir.resolve("skills/enabled-skill")).doesNotExist();
        assertThat(stale).doesNotExist();
        assertThat(foreign).exists();
    }

    private static void createSymbolicLinkOrSkip(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | SecurityException | IOException ex) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + ex.getMessage());
        }
    }

    private static void writeAgentOnlyPlugin(Path plugins, String name) throws IOException {
        Path plugin = plugins.resolve(name);
        Path agents = plugin.resolve("agents");
        Files.createDirectories(agents);
        Files.writeString(agents.resolve("helper.md"), "---\nagentType: shared-agent\n"
                + "description: helper\n---\nUse verified evidence.");
        Files.writeString(plugin.resolve("plugin.json"), "{\"name\":\"" + name
                + "\",\"skills\":[],\"agents\":[\"agents/helper.md\"]}");
    }

    private static void deleteRecursively(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void writeFullPlugin(Path plugins, String name) throws IOException {
        Path plugin = plugins.resolve(name);
        Path skill = plugin.resolve("skills").resolve(name + "-skill");
        Path agents = plugin.resolve("agents");
        Path tools = plugin.resolve("tools");
        Files.createDirectories(skill);
        Files.createDirectories(agents);
        Files.createDirectories(tools);
        Files.writeString(skill.resolve("SKILL.md"), "---\ndescription: test skill\n---\nUse verified evidence.");
        Files.writeString(agents.resolve("helper.md"), "---\nagentType: " + name + "-agent\n"
                + "description: helper\n---\nUse verified evidence.");
        Files.writeString(tools.resolve("tool.js"), "export default {};");
        Files.writeString(plugin.resolve("plugin.json"), "{\"name\":\"" + name + "\",\"version\":\"1.0.0\","
                + "\"skills\":[\"skills/" + name + "-skill\"],\"agents\":[\"agents/helper.md\"],"
                + "\"tools\":[{\"file\":\"tools/tool.js\"}]}");
    }

    private static void writeSkillPlugin(Path plugins, String name, boolean isExplicit) throws IOException {
        String skillName = isExplicit ? "one" : "two";
        Path skill = plugins.resolve(name).resolve("skills").resolve(skillName);
        Files.createDirectories(skill);
        Files.writeString(skill.resolve("SKILL.md"), "---\ndescription: test skill\n---\n"
                + "<!-- @include ../../_shared/shared.md -->\n");
        Files.createDirectories(plugins.resolve(name).resolve("_shared"));
        Files.writeString(plugins.resolve(name).resolve("_shared/shared.md"), "shared guidance");
        String skills = isExplicit ? "[\"skills/" + skillName + "\"]" : "\"skills/\"";
        Files.writeString(plugins.resolve(name).resolve("plugin.json"),
                "{\"name\":\"" + name + "\",\"version\":\"1.0.0\",\"skills\":" + skills + "}");
    }

    private static void writeAgent(Path plugin) throws IOException {
        Path agents = plugin.resolve("agents");
        Files.createDirectories(agents);
        Files.writeString(agents.resolve("helper.md"), "---\nagentType: helper-agent\n"
                + "description: helper\ntools:\n  - kb_search\n  - expand\nmaxTurns: 30\nreadOnly: true\n"
                + "---\n\nUse verified evidence.");
        Files.writeString(plugin.resolve("plugin.json"),
                "{\"name\":\"alpha\",\"version\":\"1.0.0\",\"skills\":[\"skills/one\"],"
                        + "\"agents\":[\"agents/helper.md\"]}");
    }
}
