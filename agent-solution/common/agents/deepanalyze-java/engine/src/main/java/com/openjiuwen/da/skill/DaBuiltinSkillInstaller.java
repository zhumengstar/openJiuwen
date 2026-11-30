/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 随包内置技能的启动安装器。
 *
 * @since 0.1.4
 */
public final class DaBuiltinSkillInstaller {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaBuiltinSkillInstaller.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String RESOURCE_ROOT = "/builtin-skills/";

    private static final String BUILTIN_MARKER = ".da-builtin";

    private static final String DATABASE_MARKER = ".da-materialized";

    private static final String DATE_TOKEN = "{{DA_CURRENT_DATE_UTC}}";

    private static final int EXPECTED_COUNT = 22;

    private DaBuiltinSkillInstaller() {
    }

    /**
     * 将随包技能安装到本地技能目录。
     *
     * @param skillsRoot 本地技能目录
     * @return 安装结果
     */
    public static InstallReport install(final Path skillsRoot) {
        return install(skillsRoot, Set.of());
    }

    /**
     * 将随包技能安装到本地技能目录，保留数据库已有同名行的生命周期语义。
     *
     * @param skillsRoot 本地技能目录
     * @param databaseSkillNames 数据库已有技能名（含停用行）
     * @return 安装结果
     */
    public static InstallReport install(final Path skillsRoot, final Set<String> databaseSkillNames) {
        int installed = 0;
        int updated = 0;
        int skipped = 0;
        JsonNode catalog;
        JsonNode skills;
        try {
            catalog = MAPPER.readTree(readResource("catalog.json"));
            skills = catalog.path("skills");
        } catch (IOException ex) {
            throw new IllegalStateException("Invalid built-in skill catalog", ex);
        }
        if (skills.size() != EXPECTED_COUNT) {
            throw new IllegalStateException("Expected 22 built-in skills but found " + skills.size());
        }
        try {
            Files.createDirectories(skillsRoot);
            String currentDate = LocalDate.now(ZoneOffset.UTC).toString();
            String sourceCommit = catalog.path("sourceCommit").asText();
            Set<String> databaseOwnedNames = new HashSet<>(databaseSkillNames);
            // 先完成数据库生命周期清理，再扫描别名 marker，避免无关读取故障留下已停用的内置技能。
            for (JsonNode skill : skills) {
                if (databaseOwnedNames.contains(skill.path("name").asText())) {
                    installOne(skillsRoot, skill, currentDate, sourceCommit, databaseOwnedNames);
                }
            }
            databaseOwnedNames.addAll(readDatabaseOwnedNames(skillsRoot));
            for (JsonNode skill : skills) {
                InstallOutcome outcome = installOne(skillsRoot, skill, currentDate, sourceCommit, databaseOwnedNames);
                installed += outcome == InstallOutcome.INSTALLED ? 1 : 0;
                updated += outcome == InstallOutcome.UPDATED ? 1 : 0;
                skipped += outcome == InstallOutcome.SKIPPED ? 1 : 0;
            }
            LOGGER.info("built-in skill install: installed={} updated={} skipped={}", installed, updated, skipped);
        } catch (IOException ex) {
            LOGGER.warn("built-in skill install degraded: installed={} updated={} skipped={} cause={}",
                    installed, updated, skipped, ex.getMessage());
        }
        return new InstallReport(installed, updated, skipped);
    }

    private static InstallOutcome installOne(Path root, JsonNode skill, String currentDate, String sourceCommit,
            Set<String> databaseOwnedNames) throws IOException {
        String name = skill.path("name").asText();
        Path directory = root.resolve(name);
        Path databaseMarker = directory.resolve(DATABASE_MARKER);
        Path escapedDatabaseMarker = root.resolve(DaSkillMaterializer.safeName(name)).resolve(DATABASE_MARKER);
        Path builtinMarker = directory.resolve(BUILTIN_MARKER);
        if (databaseOwnedNames.contains(name)) {
            try {
                removeSupersededBuiltin(directory, databaseMarker, builtinMarker);
            } catch (IOException ex) {
                // 清理失败不能降级：残留目录会绕过 DB 停用状态并重新注册
                throw new IllegalStateException("Failed to remove superseded built-in skill: " + name, ex);
            }
            return InstallOutcome.SKIPPED;
        }
        if (Files.exists(databaseMarker) || Files.exists(escapedDatabaseMarker)
                || (Files.exists(directory) && !Files.exists(builtinMarker))) {
            return InstallOutcome.SKIPPED;
        }
        String target;
        try {
            target = readResource(skill.path("path").asText()).replace(DATE_TOKEN, currentDate);
        } catch (IOException ex) {
            throw new IllegalStateException("Invalid built-in skill resource: " + skill.path("path").asText(), ex);
        }
        Path skillFile = directory.resolve("SKILL.md");
        boolean existed = Files.exists(skillFile);
        if (existed && Files.readString(skillFile).equals(target)) {
            return InstallOutcome.SKIPPED;
        }
        Files.createDirectories(directory);
        Files.writeString(builtinMarker, sourceCommit, StandardCharsets.UTF_8);
        Files.writeString(skillFile, target, StandardCharsets.UTF_8);
        return existed ? InstallOutcome.UPDATED : InstallOutcome.INSTALLED;
    }

    private static void removeSupersededBuiltin(Path directory, Path databaseMarker, Path builtinMarker)
            throws IOException {
        if (Files.exists(databaseMarker) || !Files.exists(builtinMarker) || !Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static Set<String> readDatabaseOwnedNames(Path root) throws IOException {
        Set<String> names = new HashSet<>();
        try (Stream<Path> entries = Files.list(root)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                Path marker = directory.resolve(DATABASE_MARKER);
                if (!Files.exists(marker)) {
                    continue;
                }
                String content = Files.readString(marker, StandardCharsets.UTF_8).strip();
                int separator = content.lastIndexOf('\t');
                String name = separator < 0 ? content : content.substring(0, separator);
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static String readResource(String relativePath) throws IOException {
        try (InputStream stream = DaBuiltinSkillInstaller.class.getResourceAsStream(RESOURCE_ROOT + relativePath)) {
            if (stream == null) {
                throw new IllegalStateException("Missing built-in skill resource: " + relativePath);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private enum InstallOutcome {
        INSTALLED,
        UPDATED,
        SKIPPED
    }

    /**
     * 安装结果。
     *
     * @param installed 新安装数量
     * @param updated 更新数量
     * @param skipped 跳过数量
     */
    public record InstallReport(int installed, int updated, int skipped) {
    }
}
