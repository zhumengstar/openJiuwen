/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.compat.DaSharedPgRepository;
import com.openjiuwen.harness.subagents.SubAgentConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 启动期声明式插件加载器，安装技能并生成 Core 子 Agent 配置。
 *
 * @since 0.1.4
 */
public final class DaPluginLoader {
    /**
     * 子 Agent 声明工具名的元数据键。
     */
    public static final String DECLARED_TOOLS_METADATA = "declaredTools";

    /**
     * 子 Agent 只读声明的元数据键。
     */
    public static final String READ_ONLY_METADATA = "readOnly";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaPluginLoader.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern INCLUDE_PATTERN = Pattern.compile("<!--\\s*@include\\s+([^\\s>]+)\\s*-->");

    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile("\\A---\\n(.*?)\\n---\\n(.*)\\z",
            Pattern.DOTALL);

    private static final String PLUGIN_MARKER = ".da-plugin";

    private static final String DATABASE_MARKER = ".da-materialized";

    private static final String SKILL_FILE = "SKILL.md";

    private static final int MAX_INCLUDE_DEPTH = 5;

    private DaPluginLoader() {
    }

    /**
     * 扫描插件根目录，安装声明式技能并返回子 Agent 配置。
     *
     * @param pluginsRoot 插件根目录
     * @param skillsRoot 运行时技能聚合目录
     * @param databaseSkillNames 数据库已有技能名（含停用行）
     * @return 加载结果
     */
    public static LoadResult load(final Path pluginsRoot, final Path skillsRoot, final Set<String> databaseSkillNames) {
        return load(pluginsRoot, skillsRoot, databaseSkillNames, null);
    }

    /**
     * 扫描插件根目录，并按共享数据库状态过滤停用插件。
     *
     * @param pluginsRoot 插件根目录
     * @param skillsRoot 运行时技能聚合目录
     * @param databaseSkillNames 数据库已有技能名（含停用行）
     * @param repository 共享数据库仓储（可空，空表示文件状态为准）
     * @return 加载结果
     */
    public static LoadResult load(final Path pluginsRoot, final Path skillsRoot, final Set<String> databaseSkillNames,
            final DaSharedPgRepository repository) {
        List<SubAgentConfig> subagents = new ArrayList<>();
        List<ToolDefinition> tools = new ArrayList<>();
        Set<String> activeSkills = new HashSet<>();
        Set<String> claimedSkills = new HashSet<>();
        Set<String> claimedAgents = new HashSet<>();
        int pluginCount = 0;
        int skillCount = 0;
        boolean hasFailures = false;
        try {
            Files.createDirectories(skillsRoot);
            removeDatabaseSuperseded(skillsRoot, databaseSkillNames);
            Set<String> disabledPlugins = repository == null ? Set.of() : repository.listDisabledPluginNames();
            for (Path manifest : findManifests(pluginsRoot)) {
                try {
                    JsonNode json = MAPPER.readTree(Files.readString(manifest, StandardCharsets.UTF_8));
                    String pluginName = requiredText(json, "name");
                    if (disabledPlugins.contains(pluginName)) {
                        removePluginDirectoriesOwnedBy(skillsRoot, pluginName);
                        continue;
                    }
                    PluginDefinition plugin = readPlugin(manifest, pluginsRoot, json);
                    claimSubagents(plugin.subagents(), claimedAgents);
                    skillCount += installSkills(plugin, skillsRoot, databaseSkillNames, activeSkills, claimedSkills);
                    subagents.addAll(plugin.subagents());
                    tools.addAll(plugin.tools());
                    pluginCount++;
                } catch (IOException ex) {
                    hasFailures = true;
                    LOGGER.warn("plugin skipped due to invalid content: {} cause={}", manifest, ex.getMessage());
                }
            }
            if (!hasFailures) {
                removeStalePluginDirectories(skillsRoot, activeSkills);
            }
        } catch (DataAccessException failure) {
            LOGGER.warn("declarative plugins disabled because plugin state query failed ({})",
                    failure.getClass().getSimpleName());
            return removeAllPluginSkills(skillsRoot);
        } catch (IOException ex) {
            LOGGER.warn("plugin loading degraded: {}", ex.getMessage());
            return new LoadResult(0, 0, List.of(), List.of());
        }
        return new LoadResult(pluginCount, skillCount, List.copyOf(subagents), List.copyOf(tools));
    }

    private static LoadResult removeAllPluginSkills(Path skillsRoot) {
        try {
            removeStalePluginDirectories(skillsRoot, Set.of());
        } catch (IOException failure) {
            LOGGER.warn("plugin skill cleanup failed after plugin state query failure: {}", failure.getMessage());
        }
        return new LoadResult(0, 0, List.of(), List.of());
    }

    private static List<Path> findManifests(Path pluginsRoot) throws IOException {
        if (!Files.exists(pluginsRoot)) {
            return List.of();
        }
        Path realRoot = pluginsRoot.toRealPath();
        try (Stream<Path> entries = Files.list(realRoot)) {
            return entries.filter(directory -> Files.isDirectory(directory) && !Files.isSymbolicLink(directory))
                    .map(directory -> directory.resolve("plugin.json"))
                    .filter(manifest -> Files.isRegularFile(manifest) && !Files.isSymbolicLink(manifest))
                    .sorted()
                    .toList();
        }
    }

    private static PluginDefinition readPlugin(Path manifest, Path pluginsRoot, JsonNode json) throws IOException {
        Path pluginRoot = manifest.getParent().toRealPath();
        Path realBoundary = pluginsRoot.toRealPath();
        if (!pluginRoot.startsWith(realBoundary) || Files.isSymbolicLink(manifest)) {
            throw new IOException("Plugin directory escapes plugin root");
        }
        String name = requiredText(json, "name");
        String version = json.path("version").asText("");
        List<SkillDefinition> skills = readSkills(pluginRoot, json.path("skills"));
        List<SubAgentConfig> agents = readAgents(pluginRoot, json.path("agents"));
        List<ToolDefinition> tools = readTools(name, pluginRoot, json.path("tools"));
        return new PluginDefinition(name, version, skills, agents, tools);
    }

    private static List<SkillDefinition> readSkills(Path pluginRoot, JsonNode skillsNode) throws IOException {
        List<SkillDefinition> skills = new ArrayList<>();
        if (skillsNode.isArray()) {
            for (JsonNode reference : skillsNode) {
                skills.add(readSkill(pluginRoot, reference.asText()));
            }
            return skills;
        }
        String reference = skillsNode.isTextual() ? skillsNode.asText() : "skills";
        Path directory = safeExistingPath(pluginRoot, pluginRoot, reference);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            for (Path child : entries.filter(Files::isDirectory).toList()) {
                if (Files.isRegularFile(child.resolve(SKILL_FILE))) {
                    skills.add(readSkill(pluginRoot, pluginRoot.relativize(child).toString()));
                }
            }
        }
        return skills;
    }

    private static SkillDefinition readSkill(Path pluginRoot, String reference) throws IOException {
        Path directory = safeExistingPath(pluginRoot, pluginRoot, reference);
        Path skillFile = directory.resolve(SKILL_FILE);
        if (!Files.isRegularFile(skillFile) || Files.isSymbolicLink(skillFile)) {
            throw new IOException("Skill file missing: " + directory);
        }
        String raw = Files.readString(skillFile, StandardCharsets.UTF_8);
        Frontmatter frontmatter = parseFrontmatter(raw);
        String name = validateSkillName(
                frontmatter.metadata().getOrDefault("name", directory.getFileName().toString()));
        String expanded = expandIncludes(raw, skillFile, pluginRoot, 0);
        return new SkillDefinition(name, directory, expanded);
    }

    private static List<SubAgentConfig> readAgents(Path pluginRoot, JsonNode agentsNode) throws IOException {
        if (!agentsNode.isArray()) {
            return List.of();
        }
        List<SubAgentConfig> agents = new ArrayList<>();
        for (JsonNode reference : agentsNode) {
            Path agentFile = safeExistingPath(pluginRoot, pluginRoot, reference.asText());
            agents.add(readAgent(agentFile));
        }
        return agents;
    }

    private static SubAgentConfig readAgent(Path agentFile) throws IOException {
        Frontmatter frontmatter = parseFrontmatter(Files.readString(agentFile, StandardCharsets.UTF_8));
        Map<String, String> metadata = frontmatter.metadata();
        String name = requiredMetadata(metadata, "agentType");
        String description = metadata.getOrDefault("description", name);
        int maxIterations = parsePositiveInt(metadata.getOrDefault("maxTurns", "15"));
        boolean isReadOnly = Boolean.parseBoolean(metadata.getOrDefault("readOnly", "false"));
        List<String> tools = parseTools(metadata.get("tools"));
        Map<String, Object> runtimeMetadata = new LinkedHashMap<>();
        runtimeMetadata.put(DECLARED_TOOLS_METADATA, tools);
        runtimeMetadata.put(READ_ONLY_METADATA, isReadOnly);
        AgentCard card = AgentCard.builder().id(name).name(name).description(description).build();
        return SubAgentConfig.builder()
                .agentCard(card)
                .systemPrompt(frontmatter.body().trim())
                .maxIterations(maxIterations)
                .metadata(runtimeMetadata)
                .build();
    }

    private static List<ToolDefinition> readTools(String pluginName, Path pluginRoot, JsonNode toolsNode) {
        if (!toolsNode.isArray()) {
            return List.of();
        }
        List<ToolDefinition> tools = new ArrayList<>();
        for (JsonNode reference : toolsNode) {
            try {
                String file = requiredText(reference, "file");
                Path moduleFile = safeExistingPath(pluginRoot, pluginRoot, file);
                if (!Files.isRegularFile(moduleFile)) {
                    throw new IOException("Plugin tool is not a regular file");
                }
                tools.add(new ToolDefinition(pluginName, pluginRoot, moduleFile));
            } catch (IOException ex) {
                LOGGER.warn("plugin tool skipped due to invalid declaration: {} cause={}",
                        reference, ex.getMessage());
            }
        }
        return List.copyOf(tools);
    }

    private static void claimSubagents(List<SubAgentConfig> subagents, Set<String> claimedAgents) throws IOException {
        Set<String> pluginAgentNames = new HashSet<>();
        for (SubAgentConfig subagent : subagents) {
            String name = subagent.getAgentCard().getName();
            if (!pluginAgentNames.add(name) || claimedAgents.contains(name)) {
                throw new IOException("Duplicate plugin subagent: " + name);
            }
        }
        claimedAgents.addAll(pluginAgentNames);
    }

    private static int installSkills(PluginDefinition plugin, Path skillsRoot, Set<String> databaseSkillNames,
            Set<String> activeSkills, Set<String> claimedSkills) throws IOException {
        int installed = 0;
        for (SkillDefinition skill : plugin.skills()) {
            if (!claimedSkills.add(skill.name())) {
                throw new IOException("Duplicate plugin skill: " + skill.name());
            }
            Path destination = resolveSkillDestination(skillsRoot, skill.name());
            if (databaseSkillNames.contains(skill.name())) {
                removePluginOwned(destination);
                continue;
            }
            if (Files.exists(destination) && !Files.exists(destination.resolve(PLUGIN_MARKER))) {
                continue;
            }
            syncSkillDirectory(plugin, skill, destination);
            activeSkills.add(skill.name());
            installed++;
        }
        return installed;
    }

    private static Path resolveSkillDestination(Path skillsRoot, String skillName) throws IOException {
        try {
            return skillsRoot.resolve(skillName).normalize();
        } catch (InvalidPathException ex) {
            throw new IOException("Invalid plugin skill name", ex);
        }
    }

    private static void syncSkillDirectory(PluginDefinition plugin, SkillDefinition skill, Path destination)
            throws IOException {
        String marker = plugin.name() + "\t" + plugin.version();
        Path markerFile = destination.resolve(PLUGIN_MARKER);
        if (Files.exists(markerFile) && !plugin.name().equals(readPluginOwner(markerFile))) {
            throw new IOException("Skill ownership conflict: " + skill.name());
        }
        Set<Path> expectedFiles = new HashSet<>();
        try (Stream<Path> paths = Files.walk(skill.sourceDirectory())) {
            for (Path source : paths.toList()) {
                Path relative = skill.sourceDirectory().relativize(source);
                if (relative.toString().isEmpty()) {
                    continue;
                }
                if (Files.isSymbolicLink(source)) {
                    throw new IOException("Symbolic links are not allowed in plugin skills");
                }
                if (!Files.isRegularFile(source)) {
                    continue;
                }
                Path target = safeChild(destination, relative);
                expectedFiles.add(relative);
                copyResource(skill, source, target, relative);
            }
        }
        removeStaleFiles(destination, expectedFiles);
        writeTextIfChanged(markerFile, marker);
    }

    private static String readPluginOwner(Path markerFile) throws IOException {
        String marker = Files.readString(markerFile, StandardCharsets.UTF_8);
        int separator = marker.indexOf('\t');
        return separator < 0 ? marker : marker.substring(0, separator);
    }

    private static void copyResource(SkillDefinition skill, Path source, Path target, Path relative)
            throws IOException {
        if (SKILL_FILE.equals(relative.toString())) {
            writeTextIfChanged(target, skill.expandedContent());
            return;
        }
        if (Files.exists(target) && Files.mismatch(source, target) == -1L) {
            return;
        }
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void removeStaleFiles(Path destination, Set<Path> expectedFiles) throws IOException {
        if (!Files.isDirectory(destination)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(destination)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Path relative = destination.relativize(path);
                if (Files.isRegularFile(path) && !expectedFiles.contains(relative)
                        && !PLUGIN_MARKER.equals(relative.toString())) {
                    Files.delete(path);
                }
            }
        }
        deleteEmptyDirectories(destination);
    }

    private static void deleteEmptyDirectories(Path destination) throws IOException {
        try (Stream<Path> paths = Files.walk(destination)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (Files.isDirectory(path) && !path.equals(destination)) {
                    try (Stream<Path> children = Files.list(path)) {
                        if (children.findAny().isEmpty()) {
                            Files.delete(path);
                        }
                    }
                }
            }
        }
    }

    private static void writeTextIfChanged(Path target, String content) throws IOException {
        if (Files.exists(target) && Files.readString(target, StandardCharsets.UTF_8).equals(content)) {
            return;
        }
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    private static String expandIncludes(String content, Path sourceFile, Path pluginRoot, int depth)
            throws IOException {
        if (depth > MAX_INCLUDE_DEPTH) {
            throw new IOException("Include depth exceeded: " + sourceFile);
        }
        Matcher matcher = INCLUDE_PATTERN.matcher(content);
        StringBuffer expanded = new StringBuffer();
        while (matcher.find()) {
            Path includedFile = safeExistingPath(sourceFile.getParent(), pluginRoot, matcher.group(1));
            String included = Files.readString(includedFile, StandardCharsets.UTF_8);
            String resolved = expandIncludes(included, includedFile, pluginRoot, depth + 1);
            matcher.appendReplacement(expanded, Matcher.quoteReplacement(resolved));
        }
        matcher.appendTail(expanded);
        return expanded.toString();
    }

    private static Path safeExistingPath(Path base, Path boundary, String reference) throws IOException {
        if (reference == null || reference.isBlank()) {
            throw new IOException("Empty plugin path reference");
        }
        Path referencePath;
        try {
            referencePath = Path.of(reference);
        } catch (InvalidPathException ex) {
            throw new IOException("Invalid plugin path reference", ex);
        }
        if (referencePath.isAbsolute()) {
            throw new IOException("Absolute plugin path is not allowed");
        }
        Path candidate = base.resolve(referencePath).normalize();
        Path realBoundary = boundary.toRealPath();
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realBoundary)) {
            throw new IOException("Path escapes plugin root: " + reference);
        }
        return realCandidate;
    }

    private static Path safeChild(Path root, Path relative) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path target = normalizedRoot.resolve(relative).normalize();
        if (!target.startsWith(normalizedRoot)) {
            throw new IOException("Invalid plugin resource path");
        }
        return target;
    }

    private static Frontmatter parseFrontmatter(String raw) throws IOException {
        String normalized = raw.replace("\r\n", "\n");
        Matcher matcher = FRONTMATTER_PATTERN.matcher(normalized);
        if (!matcher.matches()) {
            throw new IOException("Invalid Markdown frontmatter");
        }
        Map<String, String> metadata = new HashMap<>();
        List<String> lines = List.of(matcher.group(1).split("\n"));
        int index = 0;
        while (index < lines.size()) {
            String line = lines.get(index);
            int separator = line.indexOf(':');
            if (separator > 0) {
                String key = line.substring(0, separator).trim();
                String value = line.substring(separator + 1).trim();
                if ("tools".equals(key) && value.isBlank()) {
                    BlockValue block = readBlockTools(lines, index);
                    value = block.value();
                    index = block.lastIndex();
                }
                metadata.put(key, value);
            }
            index++;
        }
        return new Frontmatter(metadata, matcher.group(2));
    }

    private static BlockValue readBlockTools(List<String> lines, int startIndex) {
        List<String> tools = new ArrayList<>();
        int current = startIndex;
        while (current + 1 < lines.size() && lines.get(current + 1).trim().startsWith("- ")) {
            current++;
            tools.add(lines.get(current).trim().substring(2).trim());
        }
        return new BlockValue(String.join(",", tools), current);
    }

    private static int parsePositiveInt(String value) throws IOException {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed <= 0) {
                throw new IOException("Iteration limit must be positive");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IOException("Invalid iteration limit", ex);
        }
    }

    private static List<String> parseTools(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String value = raw.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.isBlank()) {
            return List.of();
        }
        return Stream.of(value.split("[,\\s]+"))
                .map(String::trim)
                .filter(tool -> !tool.isEmpty())
                .toList();
    }

    private static String validateSkillName(String name) throws IOException {
        if (name == null || name.isBlank()) {
            throw new IOException("Invalid plugin skill name");
        }
        if (".".equals(name) || "..".equals(name) || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid plugin skill name");
        }
        return name;
    }

    private static String requiredText(JsonNode json, String field) throws IOException {
        String value = json.path(field).asText();
        if (value.isBlank()) {
            throw new IOException("Missing plugin field: " + field);
        }
        return value;
    }

    private static String requiredMetadata(Map<String, String> metadata, String field) throws IOException {
        String value = metadata.get(field);
        if (value == null || value.isBlank()) {
            throw new IOException("Missing agent field: " + field);
        }
        return value;
    }

    private static void removeDatabaseSuperseded(Path skillsRoot, Set<String> databaseSkillNames) {
        for (String name : databaseSkillNames) {
            removePluginOwned(skillsRoot.resolve(name));
        }
    }

    private static void removePluginOwned(Path directory) {
        if (!Files.isDirectory(directory) || !Files.exists(directory.resolve(PLUGIN_MARKER))) {
            return;
        }
        try {
            deleteRecursively(directory);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to remove superseded plugin skill: " + directory, ex);
        }
    }

    private static void removePluginDirectoriesOwnedBy(Path skillsRoot, String pluginName) throws IOException {
        if (!Files.isDirectory(skillsRoot)) {
            return;
        }
        try (Stream<Path> entries = Files.list(skillsRoot)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                Path marker = directory.resolve(PLUGIN_MARKER);
                if (Files.exists(marker) && pluginName.equals(readPluginOwner(marker))) {
                    deleteRecursively(directory);
                }
            }
        }
    }

    private static void removeStalePluginDirectories(Path skillsRoot, Set<String> activeSkills) throws IOException {
        try (Stream<Path> entries = Files.list(skillsRoot)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                if (!activeSkills.contains(directory.getFileName().toString())
                        && Files.exists(directory.resolve(PLUGIN_MARKER))) {
                    deleteRecursively(directory);
                }
            }
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private record PluginDefinition(String name, String version, List<SkillDefinition> skills,
            List<SubAgentConfig> subagents, List<ToolDefinition> tools) {
    }

    private record SkillDefinition(String name, Path sourceDirectory, String expandedContent) {
    }

    private record BlockValue(String value, int lastIndex) {
    }

    private record Frontmatter(Map<String, String> metadata, String body) {
    }

    /**
     * 插件 JS 工具模块定义。
     *
     * @param pluginName 插件名
     * @param pluginRoot 插件真实根目录
     * @param moduleFile 工具模块真实路径
     */
    public record ToolDefinition(String pluginName, Path pluginRoot, Path moduleFile) {
    }

    /**
     * 插件加载结果。
     *
     * @param pluginCount 成功加载的插件数
     * @param skillCount 成功安装到运行时目录的技能数
     * @param subagents Core 子 Agent 配置
     * @param tools JS 工具模块定义
     */
    public record LoadResult(int pluginCount, int skillCount, List<SubAgentConfig> subagents,
            List<ToolDefinition> tools) {
    }
}
