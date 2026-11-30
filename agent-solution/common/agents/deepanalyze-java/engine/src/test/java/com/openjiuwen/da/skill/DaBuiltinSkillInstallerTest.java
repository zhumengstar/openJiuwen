/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.da.tools.DaSkillTools;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 内置技能启动安装器的可用性与目录所有权测试。
 *
 * @since 0.1.4
 */
class DaBuiltinSkillInstallerTest {
    @TempDir
    Path tempDir;

    @Test
    void install_emptyRoot_installsAllSkillsWithUtcDate() throws IOException {
        Path root = root();
        String dateBeforeInstall = LocalDate.now(ZoneOffset.UTC).toString();

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(root);

        String dateAfterInstall = LocalDate.now(ZoneOffset.UTC).toString();

        assertThat(report.installed()).isEqualTo(22);
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isZero();
        assertThat(directories(root)).hasSize(22);
        String summary = Files.readString(root.resolve("文档摘要/SKILL.md"));
        assertThat(summary).containsAnyOf(dateBeforeInstall, dateAfterInstall)
                .doesNotContain("{{DA_CURRENT_DATE_UTC}}");
        for (Path directory : directories(root)) {
            assertThat(directory.resolve(".da-builtin")).exists();
            assertThat(directory.resolve(".da-materialized")).doesNotExist();
        }
    }

    @Test
    void install_secondRun_isIdempotentAndDoesNotRewrite() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        assertThat(Files.isRegularFile(root.resolve("deep-research/SKILL.md"))).isTrue();
        Path skill = root.resolve("deep-research/SKILL.md");
        FileTime before = Files.getLastModifiedTime(skill);

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(root);

        assertThat(report.installed()).isZero();
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isEqualTo(22);
        assertThat(Files.getLastModifiedTime(skill)).isEqualTo(before);
    }

    @Test
    void install_ownedAssetChanged_restoresContent() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        assertThat(Files.isRegularFile(root.resolve("deep-research/SKILL.md"))).isTrue();
        Path skill = root.resolve("deep-research/SKILL.md");
        String original = Files.readString(skill);
        Files.writeString(skill, "local damage");

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(root);

        assertThat(report.installed()).isZero();
        assertThat(report.updated()).isEqualTo(1);
        assertThat(report.skipped()).isEqualTo(21);
        assertThat(Files.readString(skill)).isEqualTo(original);
    }

    @Test
    void install_foreignAndDatabaseDirs_preservesThem() throws IOException {
        Path root = root();
        Path local = root.resolve("deep-research");
        Path database = root.resolve(DaSkillMaterializer.safeName("文档摘要"));
        Files.createDirectories(local);
        Files.createDirectories(database);
        Files.writeString(local.resolve("SKILL.md"), "user local");
        Files.writeString(database.resolve("SKILL.md"), "database owned");
        Files.writeString(database.resolve(".da-materialized"), "文档摘要\tbuiltin");

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(root);

        assertThat(report.installed()).isEqualTo(20);
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isEqualTo(2);
        assertThat(local.resolve("SKILL.md")).hasContent("user local");
        assertThat(database.resolve("SKILL.md")).hasContent("database owned");
        assertThat(root.resolve("文档摘要")).doesNotExist();
    }

    @Test
    void install_aliasedDatabaseDir_preservesOwnership() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        Path database = root.resolve("downloaded-package");
        Files.createDirectories(database);
        Files.writeString(database.resolve("SKILL.md"), "hub owned");
        Files.writeString(database.resolve(".da-materialized"), "deep-research\thub");

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(root);

        assertThat(report.installed()).isZero();
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isEqualTo(22);
        assertThat(database.resolve("SKILL.md")).hasContent("hub owned");
        assertThat(root.resolve("deep-research")).doesNotExist();
    }

    @Test
    void install_databaseRowPresent_doesNotRestoreDisabledSkill() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        assertThat(root.resolve("deep-research")).exists();

        DaBuiltinSkillInstaller.InstallReport report = DaBuiltinSkillInstaller.install(
                root, java.util.Set.of("deep-research"));

        assertThat(report.installed()).isZero();
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isEqualTo(22);
        assertThat(root.resolve("deep-research")).doesNotExist();
    }

    @Test
    void install_unreadableMarker_databaseOwnedSkillStillRemoved() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        Files.createDirectories(root.resolve("broken-marker/.da-materialized"));

        DaBuiltinSkillInstaller.install(root, java.util.Set.of("deep-research"));

        assertThat(root.resolve("deep-research")).doesNotExist();
    }

    @Test
    void installAndRegister_allSkillsAreListableAndInvocable() throws IOException {
        Path root = root();
        DaBuiltinSkillInstaller.install(root);
        assertThat(Files.isDirectory(root)).isTrue();
        SkillManager manager = new SkillManager("da-builtins-test", ignored -> new LocalFsOperation(null));
        manager.register(root);
        DaSkillTools.SkillInvokeTool invoke = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput listed = asToolOutput(new DaSkillTools.ListSkillsTool(manager).invoke(Map.of(), Map.of()));
        assertThat(dataMap(listed).get("total")).isEqualTo(22);
        for (Path directory : directories(root)) {
            ToolOutput result = asToolOutput(invoke.invoke(Map.of("skill_name", directory.getFileName().toString(),
                    "input", "usability", "mode", "inline", "confirm", true), Map.of()));
            assertThat(result.isSuccess()).as(directory.getFileName().toString()).isTrue();
            assertThat(dataMap(result).get("mode")).isEqualTo("inline");
            assertThat(String.valueOf(dataMap(result).get("content"))).contains("Task: usability");
        }
    }

    private Path root() {
        return tempDir.resolve("skills");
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
