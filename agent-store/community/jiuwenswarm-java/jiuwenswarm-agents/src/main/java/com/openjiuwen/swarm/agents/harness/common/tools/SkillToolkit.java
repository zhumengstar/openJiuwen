/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Exposes {@code SkillManager} as a model-friendly collection of tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.skill_toolkits.SkillToolkit}.
 *
 * <p>The Python toolkit depends on {@code jiuwenswarm.server.runtime.skill.skill_manager.SkillManager},
 * which has not yet been translated to Java. Until that module exists, the
 * manager backend is represented by the nested {@link SkillManager} interface
 * whose default stub implementation ({@link StubSkillManager}) logs warnings
 * and returns null/empty/false. All non-backend business logic (source
 * detection, search-item normalization, already-installed checks, builtin
 * SKILL.md parsing, polling) is translated faithfully.
 *
 * @since 0.2.5
 */
public class SkillToolkit {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkillToolkit.class);

    private static final String AUTO_SOURCE = "auto";
    private static final String DEFAULT_SOURCE = "skillnet";

    /** Mirrors Python {@code _SEARCHABLE_SOURCES}. */
    private static final Set<String> SEARCHABLE_SOURCES = Set.of(
            "skillnet", "clawhub", "teamskillshub", "builtin");

    /** Mirrors Python {@code _SUPPORTED_SOURCES}. */
    private static final Set<String> SUPPORTED_SOURCES = Set.of(
            "skillnet", "clawhub", "teamskillshub", "builtin");

    /**
     * identifier is a unified field for the model; the underlying source is
     * inferred from its shape. Mirrors Python
     * {@code _INSTALL_SOURCE_BY_TARGET}.
     */
    private static final List<Map.Entry<Pattern, String>> INSTALL_SOURCE_BY_TARGET = List.of(
            Map.entry(Pattern.compile("^https?://"), "skillnet"),
            Map.entry(Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]*$"), "clawhub"));

    private static final Pattern FRONTMATTER_PATTERN =
            Pattern.compile("^---\\s*\\n(.*?)\\n---\\s*\\n?(.*)", Pattern.DOTALL);

    private final SkillManager manager;

    /**
     * Construct the toolkit backed by a {@link SkillManager}.
     *
     * @param manager the skill manager backend
     */
    public SkillToolkit(SkillManager manager) {
        this.manager = manager;
    }

    // ------------------------------------------------------------------
    // Backend interface (stub until jiuwenswarm.server.runtime.skill is translated)
    // ------------------------------------------------------------------

    /**
     * Skill manager backend used by the toolkit.
     *
     * <p>TODO: replace with {@code com.openjiuwen.swarm.server.runtime.skill.SkillManager}
     * once the {@code jiuwenswarm.server.runtime.skill} module is translated to Java.
     */
    public interface SkillManager {

        /**
         * Return parsed SKILL.md metadata for a locally installed skill.
         *
         * @param skillName skill name
         * @return metadata map or {@code null}
         */
        Map<String, Object> getSkillMeta(String skillName);

        /**
         * Return a copy of installed plugin records.
         *
         * @return list of plugin metadata maps
         */
        List<Map<String, Object>> getInstalledPlugins();

        /**
         * Return a copy of local skill install records.
         *
         * @return list of local skill metadata maps
         */
        List<Map<String, Object>> getLocalSkills();

        /**
         * Whether the named skill runs from the builtin directory.
         *
         * @param skillName skill name
         * @return {@code true} if the skill is builtin
         */
        boolean isBuiltinSkill(String skillName);

        /**
         * SkillNet search handler.
         *
         * @param params search parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsSkillnetSearch(Map<String, Object> params);

        /**
         * ClawHub search handler.
         *
         * @param params search parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsClawhubSearch(Map<String, Object> params);

        /**
         * Team Skills Hub search handler.
         *
         * @param params search parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsTeamSkillsHubSearch(Map<String, Object> params);

        /**
         * SkillNet install handler (async kickoff).
         *
         * @param params install parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsSkillnetInstall(Map<String, Object> params);

        /**
         * SkillNet install status handler.
         *
         * @param params status parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsSkillnetInstallStatus(Map<String, Object> params);

        /**
         * Team Skills Hub install handler.
         *
         * @param params install parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsTeamSkillsHubInstall(Map<String, Object> params);

        /**
         * Builtin skill install handler.
         *
         * @param params install parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsInstallBuiltin(Map<String, Object> params);

        /**
         * ClawHub download handler.
         *
         * @param params download parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsClawhubDownload(Map<String, Object> params);

        /**
         * Uninstall handler.
         *
         * @param params uninstall parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsUninstall(Map<String, Object> params);

        /**
         * Installed skills listing handler.
         *
         * @param params list parameters
         * @return payload map
         */
        Map<String, Object> handleSkillsInstalled(Map<String, Object> params);
    }

    /**
     * Default no-op {@link SkillManager} that logs warnings and returns
     * null/empty/false. Used until the real server-side SkillManager is
     * translated to Java.
     */
    public static class StubSkillManager implements SkillManager {
        private static final Logger STUB_LOG = LoggerFactory.getLogger(StubSkillManager.class);

        @Override
        public Map<String, Object> getSkillMeta(String skillName) {
            STUB_LOG.warn("StubSkillManager.getSkillMeta called; jiuwenswarm.server.runtime.skill not yet translated");
            return null;
        }

        @Override
        public List<Map<String, Object>> getInstalledPlugins() {
            STUB_LOG.warn("StubSkillManager.getInstalledPlugins called; jiuwenswarm.server.runtime.skill not yet translated");
            return new ArrayList<>();
        }

        @Override
        public List<Map<String, Object>> getLocalSkills() {
            STUB_LOG.warn("StubSkillManager.getLocalSkills called; jiuwenswarm.server.runtime.skill not yet translated");
            return new ArrayList<>();
        }

        @Override
        public boolean isBuiltinSkill(String skillName) {
            STUB_LOG.warn("StubSkillManager.isBuiltinSkill called; jiuwenswarm.server.runtime.skill not yet translated");
            return false;
        }

        @Override
        public Map<String, Object> handleSkillsSkillnetSearch(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsSkillnetSearch called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsClawhubSearch(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsClawhubSearch called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsTeamSkillsHubSearch(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsTeamSkillsHubSearch called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsSkillnetInstall(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsSkillnetInstall called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsSkillnetInstallStatus(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsSkillnetInstallStatus called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsTeamSkillsHubInstall(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsTeamSkillsHubInstall called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsInstallBuiltin(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsInstallBuiltin called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsClawhubDownload(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsClawhubDownload called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsUninstall(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsUninstall called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }

        @Override
        public Map<String, Object> handleSkillsInstalled(Map<String, Object> params) {
            STUB_LOG.warn("StubSkillManager.handleSkillsInstalled called; jiuwenswarm.server.runtime.skill not yet translated");
            return new LinkedHashMap<>();
        }
    }

    // ------------------------------------------------------------------
    // SKILL.md parsing
    // ------------------------------------------------------------------

    /**
     * Parse a SKILL.md file and return metadata dict (name, description, etc.).
     *
     * <p>Used by {@link #searchBuiltinSkills} to parse builtin skills that are
     * not in the user's local skills directory (where {@link #getSkillMeta}
     * would return {@code null}). This avoids accessing the protected
     * {@code _parse_skill_md} method on {@code SkillManager} from outside the
     * class (G.CLS.11).
     *
     * @param mdPath path to the SKILL.md file
     * @return metadata map or {@code null} on read failure
     */
    public static Map<String, Object> parseSkillMdFromPath(Path mdPath) {
        String text;
        try {
            text = Files.readString(mdPath, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Matcher fmMatch = FRONTMATTER_PATTERN.matcher(text);
        if (fmMatch.find()) {
            String body = fmMatch.group(2).strip();
            try {
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(fmMatch.group(1));
                if (loaded instanceof Map<?, ?> loadedMap) {
                    for (Map.Entry<?, ?> e : loadedMap.entrySet()) {
                        meta.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("SKILL.md frontmatter YAML parse failed: {}", mdPath);
            }
            meta.putIfAbsent("description", body.substring(0, Math.min(500, body.length())));
            meta.putIfAbsent("name", mdPath.getParent().getFileName().toString());
        } else {
            meta.put("name", mdPath.getParent().getFileName().toString());
            meta.put("description", text.substring(0, Math.min(500, text.length())));
        }
        return meta;
    }

    // ------------------------------------------------------------------
    // Source helpers
    // ------------------------------------------------------------------

    /**
     * Normalize and validate a source string.
     *
     * @param source source string
     * @return normalized lower-case source
     * @throws IllegalArgumentException if the source is unsupported
     */
    public static String normalizeSource(String source) {
        String value = (source == null ? DEFAULT_SOURCE : source).strip().toLowerCase(Locale.ROOT);
        if (SUPPORTED_SOURCES.contains(value) || value.equals(AUTO_SOURCE)) {
            return value;
        }
        throw new IllegalArgumentException("unsupported source: " + source);
    }

    /**
     * Infer the underlying source from the identifier's shape.
     *
     * @param target skill identifier
     * @return inferred source
     * @throws IllegalArgumentException if the identifier is empty or unrecognized
     */
    public static String detectSource(String target) {
        String raw = (target == null ? "" : target).strip();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("identifier is required");
        }
        for (Map.Entry<Pattern, String> entry : INSTALL_SOURCE_BY_TARGET) {
            if (entry.getKey().matcher(raw).find()) {
                return entry.getValue();
            }
        }
        throw new IllegalArgumentException("cannot infer source from identifier: " + target);
    }

    /**
     * Parse an integer value, returning the default on failure and clamping to
     * a minimum of 1.
     *
     * @param value   value to parse
     * @param defaultVal fallback
     * @return parsed integer (at least 1) or the default
     */
    public static int safeInt(Object value, int defaultVal) {
        int parsed;
        try {
            parsed = Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException | NullPointerException e) {
            return defaultVal;
        }
        return Math.max(parsed, 1);
    }

    // ------------------------------------------------------------------
    // Local skill inspection
    // ------------------------------------------------------------------

    /**
     * Read parsed SKILL.md metadata for a locally installed skill.
     *
     * @param skillName skill name
     * @return metadata map or {@code null}
     */
    public Map<String, Object> getSkillMeta(String skillName) {
        return manager.getSkillMeta(skillName);
    }

    /**
     * Return the set of installed skill names.
     *
     * @return set of installed names
     */
    public Set<String> getInstalledNames() {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (Map<String, Object> item : manager.getInstalledPlugins()) {
            names.add(asStr(item.get("name")));
        }
        return names;
    }

    /**
     * Fuzzy-match {@code query} against builtin skills, returning uninstalled
     * builtin skills.
     *
     * @param query         search query
     * @param installedNames already-installed skill names
     * @param limit         maximum results
     * @return list of builtin skill result items
     */
    public List<Map<String, Object>> searchBuiltinSkills(
            String query, Set<String> installedNames, int limit) {
        Path builtinDir = Paths.getBuiltinSkillsDir();
        Path userSkillsDir = Paths.getAgentSkillsDir();
        if (!Files.exists(builtinDir)) {
            return new ArrayList<>();
        }

        String queryLower = query.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> results = new ArrayList<>();

        List<Path> children = listDirChildren(builtinDir);
        for (Path child : children) {
            if (!Files.isDirectory(child)) {
                continue;
            }
            String childName = child.getFileName().toString();
            if (childName.startsWith("_")) {
                continue;
            }
            Path userSkillPath = userSkillsDir.resolve(childName);
            if (Files.exists(userSkillPath) && Files.isDirectory(userSkillPath)) {
                continue;
            }

            Map<String, Object> meta = manager.getSkillMeta(childName);
            if (meta == null) {
                Path mdPath = child.resolve("SKILL.md");
                if (Files.exists(mdPath)) {
                    Map<String, Object> parsed = parseSkillMdFromPath(mdPath);
                    if (parsed == null) {
                        continue;
                    }
                    meta = parsed;
                    meta.putIfAbsent("name", childName);
                } else {
                    continue;
                }
            }

            String name = asStr(meta.get("name"), childName);
            String description = asStr(meta.get("description"));
            if (!name.toLowerCase(Locale.ROOT).contains(queryLower)
                    && !description.toLowerCase(Locale.ROOT).contains(queryLower)) {
                continue;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("description", description.substring(0, Math.min(80, description.length())));
            item.put("source", "builtin");
            item.put("identifier", name);
            item.put("installed", installedNames.contains(name));
            item.put("is_builtin", true);
            item.put("is_builtin_source", true);
            item.put("score", null);
            results.add(item);

            if (results.size() >= limit) {
                break;
            }
        }
        return results;
    }

    /**
     * Reverse-lookup whether a skill identified by {@code identifier} is
     * already installed, to avoid duplicate installation.
     *
     * @param identifier unified identifier
     * @param source     resolved source
     * @return installed item map or {@code null}
     */
    public Map<String, Object> findInstalledByTarget(String identifier, String source) {
        String target = asStr(identifier).strip();
        if (target.isEmpty()) {
            return null;
        }

        for (Map<String, Object> item : manager.getLocalSkills()) {
            if (!(item instanceof Map)) {
                continue;
            }
            String name = asStr(item.get("name")).strip();
            String origin = asStr(item.get("origin")).strip();
            String localSource = asStr(item.get("source")).strip();
            if ("skillnet".equals(source) && "skillnet".equals(localSource) && origin.equals(target)) {
                return buildInstalledItem(name, "skillnet");
            }
            if ("clawhub".equals(source) && "clawhub".equals(localSource)) {
                // target may be owner/slug or a legacy bare slug; never match by
                // display name to avoid false positives for same-name skills.
                // Disk is keyed by slug, so owner/slug <-> slug / legacy origin
                // must interoperate, otherwise an Agent bare-slug install would
                // degrade from already_installed to a download failure.
                String originCf = origin.toLowerCase(Locale.ROOT);
                String targetCf = target.toLowerCase(Locale.ROOT);
                if (originCf.equals("clawhub:" + targetCf) || originCf.equals(targetCf)) {
                    return buildInstalledItem(name, "clawhub");
                }
                String slugCf = lastSegment(targetCf);
                if (!slugCf.isEmpty()
                        && (originCf.equals("clawhub:" + slugCf)
                        || originCf.endsWith("/" + slugCf))) {
                    return buildInstalledItem(name, "clawhub");
                }
            }
            if ("teamskillshub".equals(source) && "teamskillshub".equals(localSource)) {
                if (origin.equals("teamskillshub:" + target)
                        || origin.equals(target)
                        || name.equals(target)) {
                    return buildInstalledItem(name, "teamskillshub");
                }
            }
        }

        for (Map<String, Object> plugin : manager.getInstalledPlugins()) {
            if (!(plugin instanceof Map)) {
                continue;
            }
            String name = asStr(plugin.get("name")).strip();
            String marketplace = asStr(plugin.get("marketplace")).strip();
            String pluginSource = asStr(plugin.get("source")).strip();
            String normalizedSource = pluginSource.isEmpty() ? marketplace : pluginSource;
            // ClawHub does not match by plugin name: same name from different
            // publishers would falsely report installed.
            if ("skillnet".equals(source) && "skillnet".equals(normalizedSource) && name.equals(target)) {
                return buildInstalledItem(name, "skillnet");
            }
            if ("teamskillshub".equals(source) && "teamskillshub".equals(normalizedSource) && name.equals(target)) {
                return buildInstalledItem(name, "teamskillshub");
            }
        }
        return null;
    }

    /**
     * Build an already-installed response payload when a duplicate install is
     * detected.
     *
     * @param identifier unified identifier
     * @param source     resolved source
     * @return already-installed payload, or {@code null} if not installed
     */
    public Map<String, Object> checkAlreadyInstalled(String identifier, String source) {
        Map<String, Object> existingItem = findInstalledByTarget(identifier, source);
        if (existingItem == null) {
            return null;
        }
        String detail = "Skill `" + existingItem.get("name")
                + "` is already installed. Skipping duplicate installation.";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("source", source);
        out.put("installed", true);
        out.put("already_installed", true);
        out.put("name", existingItem.get("name"));
        out.put("description", existingItem.get("description"));
        out.put("identifier", existingItem.get("identifier"));
        out.put("skill_file", existingItem.get("skill_file"));
        out.put("detail", detail);
        return out;
    }

    /**
     * Reuse the original uninstall semantics: only skills that actually run
     * from the builtin directory are considered builtin.
     *
     * @param skillName skill name
     * @return {@code true} if the skill is builtin
     */
    public boolean isBuiltinSkill(String skillName) {
        return manager.isBuiltinSkill(skillName);
    }

    // ------------------------------------------------------------------
    // Search-item normalization
    // ------------------------------------------------------------------

    /**
     * Normalize a raw search result from any source into the unified fields.
     *
     * @param item           raw item
     * @param source         source name
     * @param installedNames already-installed skill names
     * @return normalized item
     */
    public static Map<String, Object> normalizeSearchItem(
            Map<String, Object> item, String source, Set<String> installedNames) {
        String name;
        String description;
        String identifier;
        String version;
        String author;
        Object score;

        if ("skillnet".equals(source)) {
            name = asStr(item.get("skill_name")).strip();
            description = asStr(item.get("skill_description")).strip();
            identifier = asStr(item.get("skill_url")).strip();
            version = "";
            author = asStr(item.get("author")).strip();
            score = item.getOrDefault("stars", 0);
        } else if ("teamskillshub".equals(source)) {
            String assetId = asStr(item.get("asset_id")).strip();
            name = asStr(firstNonEmpty(item.get("display_name"), item.get("name"), assetId)).strip();
            description = asStr(item.get("summary")).strip();
            identifier = assetId;
            version = asStr(item.get("version")).strip();
            author = "";
            score = null;
        } else {
            name = asStr(firstNonEmpty(item.get("display_name"), item.get("slug"))).strip();
            description = asStr(item.get("summary")).strip();
            identifier = asStr(item.get("slug")).strip();
            version = asStr(item.get("version")).strip();
            author = "";
            score = null;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("description", description);
        out.put("source", source);
        out.put("identifier", identifier);
        out.put("installed", installedNames.contains(name));
        out.put("version", version);
        out.put("author", author);
        out.put("score", score);
        return out;
    }

    /**
     * Extract a short debug summary of a search payload for logging and tool
     * returns.
     *
     * @param source  source name
     * @param query   search query
     * @param payload raw payload
     * @return summary map
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> summarizeSearchPayload(
            String source, String query, Map<String, Object> payload) {
        List<?> skills = payload.get("skills") instanceof List<?> list
                ? list
                : Collections.emptyList();
        Object first = skills.isEmpty() ? Collections.emptyMap() : skills.get(0);
        Map<String, Object> firstMap;
        if (first instanceof Map<?, ?> m) {
            firstMap = (Map<String, Object>) m;
        } else {
            // Python falls back to vars(first); Java approximates with a repr map.
            firstMap = new LinkedHashMap<>();
            firstMap.put("repr", String.valueOf(first));
        }
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("skill_name", firstNonEmpty(
                firstMap.get("skill_name"),
                firstMap.get("display_name"),
                firstMap.get("slug"),
                firstMap.get("name")));
        sample.put("skill_url", firstNonEmpty(firstMap.get("skill_url")));
        sample.put("asset_id", firstNonEmpty(firstMap.get("asset_id")));
        sample.put("summary", firstNonEmpty(
                firstMap.get("skill_description"),
                firstMap.get("summary")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        out.put("query", query);
        out.put("success", Boolean.TRUE.equals(payload.get("success")));
        out.put("count", skills.size());
        out.put("detail", asStr(payload.get("detail")).strip());
        out.put("sample", sample);
        return out;
    }

    /**
     * Build a single bullet line for a skill.
     *
     * @param name        skill name
     * @param description skill description
     * @return formatted line
     */
    public static String buildSkillLine(String name, String description) {
        String desc = description.strip();
        if (desc.isEmpty()) {
            desc = "No description provided.";
        }
        return "- `" + name + "`: " + desc;
    }

    /**
     * Build the display info for an installed skill, reused by list/install.
     *
     * @param name   skill name
     * @param source resolved source
     * @return installed item map
     */
    public Map<String, Object> buildInstalledItem(String name, String source) {
        Map<String, Object> meta = getSkillMeta(name);
        if (meta == null) {
            meta = new LinkedHashMap<>();
        }
        String description = asStr(meta.get("description")).strip();
        String skillDir = asStr(meta.get("skill_dir"));
        String skillFile = asStr(meta.get("skill_file"));
        String identifier = "";
        String displayName = "";

        for (Map<String, Object> item : manager.getLocalSkills()) {
            if (name.equals(asStr(item.get("name")))) {
                identifier = asStr(item.get("origin")).strip();
                displayName = asStr(firstNonEmpty(item.get("display_name"))).strip();
                break;
            }
        }
        if (displayName.isEmpty()) {
            for (Map<String, Object> plugin : manager.getInstalledPlugins()) {
                if (name.equals(asStr(plugin.get("name")))) {
                    displayName = asStr(firstNonEmpty(plugin.get("display_name"))).strip();
                    break;
                }
            }
        }
        String outSource = source;
        if ("clawhub".equals(outSource) && identifier.startsWith("clawhub:")) {
            identifier = identifier.split(":", 2)[1].strip();
        }
        if ("teamskillshub".equals(outSource) && identifier.startsWith("teamskillshub:")) {
            identifier = identifier.split(":", 2)[1].strip();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("display_name", displayName.isEmpty() ? name : displayName);
        out.put("description", description);
        out.put("source", outSource);
        out.put("identifier", identifier.isEmpty() ? name : identifier);
        out.put("installed", true);
        out.put("version", asStr(meta.get("version")));
        out.put("author", asStr(meta.get("author")));
        out.put("score", null);
        out.put("skill_dir", skillDir);
        out.put("skill_file", skillFile);
        return out;
    }

    /**
     * Match an installed skill by internal/display name (case-insensitive).
     *
     * <p>The UI may show a ClawHub skill as {@code Weather} while the disk
     * canonical name is {@code weather}; the Agent may pass either. Both must
     * be covered to avoid false not-installed reports.
     *
     * @param items installed items
     * @param query name to match
     * @return matched item or {@code null}
     */
    public static Map<String, Object> matchInstalledItem(
            List<Map<String, Object>> items, String query) {
        String needle = asStr(query).strip();
        if (needle.isEmpty()) {
            return null;
        }
        String needleCf = needle.toLowerCase(Locale.ROOT);
        for (Map<String, Object> item : items) {
            String name = asStr(item.get("name")).strip();
            String displayName = asStr(item.get("display_name")).strip();
            if (name.equals(needle) || displayName.equals(needle)) {
                return item;
            }
            if (name.toLowerCase(Locale.ROOT).equals(needleCf)
                    || displayName.toLowerCase(Locale.ROOT).equals(needleCf)) {
                return item;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Tool: search_skill
    // ------------------------------------------------------------------

    /**
     * Search skills from SkillNet, ClawHub, and/or TeamSkillsHub with a unified
     * response.
     *
     * @param query  search query
     * @param source skill source (defaults to {@code skillnet})
     * @param limit  maximum number of skills to return
     * @return unified search response
     */
    @ToolDefinition(
            name = "search_skill",
            description = "Search installable skills from SkillNet, ClawHub, TeamSkillsHub, "
                    + "and builtin directory. Use the returned identifier with install_skill "
                    + "(SkillNet URL, ClawHub slug, TeamSkillsHub asset_id, or skill name "
                    + "when source is builtin)."
    )
    public Map<String, Object> searchSkill(String query, String source, int limit) {
        try {
            String normalizedSource = normalizeSource(source);
            query = asStr(query).strip();
            LOGGER.info("[SkillToolkit] search_skill called: query={} source={} limit={}",
                    query, normalizedSource, limit);
            if (query.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("source", normalizedSource);
                out.put("items", new ArrayList<>());
                out.put("detail", "query is required");
                return out;
            }

            int searchLimit = safeInt(limit, 10);
            Set<String> installedNames = getInstalledNames();
            List<String> sources = normalizedSource.equals(AUTO_SOURCE)
                    ? sortedList(SEARCHABLE_SOURCES)
                    : Collections.singletonList(normalizedSource);
            List<Map<String, Object>> items = new ArrayList<>();
            List<String> errors = new ArrayList<>();
            boolean anySuccess = false;

            for (String currentSource : sources) {
                if ("builtin".equals(currentSource)) {
                    List<Map<String, Object>> builtinItems =
                            searchBuiltinSkills(query, installedNames, searchLimit);
                    if (!builtinItems.isEmpty()) {
                        anySuccess = true;
                        items.addAll(builtinItems);
                    }
                    continue;
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("q", query);
                params.put("limit", searchLimit);
                // SkillNet's vector mode is more stable for multi-keyword queries.
                if ("skillnet".equals(currentSource)) {
                    params.put("mode", "vector");
                }
                Map<String, Object> payload;
                if ("skillnet".equals(currentSource)) {
                    payload = manager.handleSkillsSkillnetSearch(params);
                } else if ("clawhub".equals(currentSource)) {
                    payload = manager.handleSkillsClawhubSearch(params);
                } else if ("teamskillshub".equals(currentSource)) {
                    payload = manager.handleSkillsTeamSkillsHubSearch(params);
                } else {
                    throw new AssertionError("unexpected search source: " + currentSource);
                }
                Map<String, Object> payloadSummary =
                        summarizeSearchPayload(currentSource, query, payload);
                LOGGER.info("[SkillToolkit] {} search payload summary: {}",
                        currentSource, payloadSummary);

                if (!Boolean.TRUE.equals(payload.get("success"))) {
                    String detail = asStr(payload.get("detail")).strip();
                    if (detail.isEmpty()) {
                        detail = currentSource + " search failed";
                    }
                    errors.add(currentSource + ": " + detail);
                    continue;
                }
                anySuccess = true;
                Object skillsObj = payload.get("skills");
                if (skillsObj instanceof List<?> skills) {
                    for (Object rawItem : skills) {
                        if (rawItem instanceof Map<?, ?> raw) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> rawMap = (Map<String, Object>) raw;
                            items.add(normalizeSearchItem(rawMap, currentSource, installedNames));
                        }
                    }
                }
            }

            String detail = String.join("; ", errors);
            if (items.isEmpty()) {
                String noResultDetail = "No skills found from " + normalizedSource
                        + " for query " + repr(query) + ". "
                        + "Underlying search returned success but an empty skills list.";
                if (anySuccess && !detail.isEmpty()) {
                    detail = noResultDetail + " Partial source errors: " + detail;
                } else if (detail.isEmpty()) {
                    detail = noResultDetail;
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", anySuccess);
            out.put("source", normalizedSource);
            out.put("items", items.subList(0, Math.min(searchLimit, items.size())));
            out.put("detail", detail);
            out.put("query_summary",
                    "search query=" + repr(query) + " source=" + normalizedSource
                            + " limit=" + searchLimit);
            return out;
        } catch (Exception exc) {
            LOGGER.error("search_skill failed", exc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("source", String.valueOf(source));
            out.put("items", new ArrayList<>());
            out.put("detail", String.valueOf(exc));
            return out;
        }
    }

    // ------------------------------------------------------------------
    // Tool: install_skill
    // ------------------------------------------------------------------

    /**
     * Poll SkillNet install status within a single tool call until completion
     * or timeout.
     *
     * @param identifier skill URL
     * @param timeoutSec timeout in seconds
     * @return final payload
     */
    public Map<String, Object> installSkillnetSyncWait(String identifier, int timeoutSec) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("url", identifier);
        params.put("force", false);
        Map<String, Object> payload = manager.handleSkillsSkillnetInstall(params);
        if (!Boolean.TRUE.equals(payload.get("success"))) {
            return payload;
        }
        if (!Boolean.TRUE.equals(payload.get("pending"))) {
            return payload;
        }

        String installId = asStr(payload.get("install_id")).strip();
        if (installId.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("detail", "missing install_id from skillnet install");
            return out;
        }

        long deadline = System.currentTimeMillis() + (long) timeoutSec * 1000L;
        Map<String, Object> finalPayload = null;
        while (true) {
            Map<String, Object> statusParams = new LinkedHashMap<>();
            statusParams.put("install_id", installId);
            Map<String, Object> statusPayload =
                    manager.handleSkillsSkillnetInstallStatus(statusParams);
            if (!"pending".equals(asStr(statusPayload.get("status")))) {
                finalPayload = statusPayload;
                break;
            }
            if (System.currentTimeMillis() >= deadline) {
                Map<String, Object> timeoutOut = new LinkedHashMap<>();
                timeoutOut.put("success", false);
                timeoutOut.put("detail",
                        "skill installation timed out after " + timeoutSec + " seconds");
                return timeoutOut;
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("detail", "skill installation interrupted");
                return out;
            }
        }

        if (!Boolean.TRUE.equals(finalPayload.get("success"))) {
            return finalPayload;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("skill", finalPayload.get("skill"));
        return out;
    }

    /**
     * Install a skill with an explicit source and wait for completion when
     * needed.
     *
     * @param identifier skill identifier
     * @param source     explicit source
     * @param timeoutSec installation timeout in seconds
     * @return install result
     */
    @ToolDefinition(
            name = "install_skill",
            description = "Install a skill. For skills found via search_skill, pass the identifier "
                    + "and matching source. For builtin skills (not yet installed but available "
                    + "locally), use source='builtin' and identifier=skill_name directly — "
                    + "no prior search needed."
    )
    public Map<String, Object> installSkill(String identifier, String source, int timeoutSec) {
        String resolvedSource = null;
        String target = null;
        try {
            target = asStr(identifier).strip();
            String rawSource = asStr(source).strip();
            LOGGER.info("[SkillToolkit] install_skill called: identifier={} source={} timeout_sec={}",
                    target, rawSource, timeoutSec);
            if (target.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("source", rawSource);
                out.put("installed", false);
                out.put("detail", "identifier is required");
                return out;
            }
            if (rawSource.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("source", rawSource);
                out.put("installed", false);
                out.put("detail",
                        "source is required; "
                                + "must be one of: "
                                + "'skillnet', 'clawhub', "
                                + "'teamskillshub', or 'builtin'");
                return out;
            }
            String normalizedSource = normalizeSource(rawSource);
            if (normalizedSource.equals(AUTO_SOURCE)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("source", normalizedSource);
                out.put("installed", false);
                out.put("detail",
                        "source must be explicitly set "
                                + "to 'skillnet', 'clawhub', "
                                + "'teamskillshub', or 'builtin'");
                return out;
            }

            resolvedSource = normalizedSource;
            int waitTimeout = safeInt(timeoutSec, 60);

            Map<String, Object> payload;
            if ("skillnet".equals(resolvedSource)) {
                Map<String, Object> r = checkAlreadyInstalled(target, resolvedSource);
                if (r != null) {
                    return r;
                }
                payload = installSkillnetSyncWait(target, waitTimeout);
            } else if ("teamskillshub".equals(resolvedSource)) {
                Map<String, Object> r = checkAlreadyInstalled(target, resolvedSource);
                if (r != null) {
                    return r;
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("asset_id", target);
                params.put("force", false);
                payload = manager.handleSkillsTeamSkillsHubInstall(params);
            } else if ("builtin".equals(resolvedSource)) {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("name", target);
                payload = manager.handleSkillsInstallBuiltin(params);
            } else {
                String clawhubSlug = target;
                String clawhubOwner = "";
                if (target.contains("/")) {
                    String[] parts = target.split("/", 2);
                    clawhubOwner = parts[0];
                    clawhubSlug = parts[1];
                }
                String checkId = clawhubOwner.isEmpty()
                        ? clawhubSlug
                        : clawhubOwner + "/" + clawhubSlug;
                Map<String, Object> r = checkAlreadyInstalled(checkId, resolvedSource);
                if (r != null) {
                    return r;
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("slug", clawhubSlug);
                params.put("owner_handle", clawhubOwner);
                params.put("force", false);
                payload = manager.handleSkillsClawhubDownload(params);
            }

            if (!Boolean.TRUE.equals(payload.get("success"))) {
                String failDetail = asStr(payload.get("detail")).strip();
                if (failDetail.isEmpty()) {
                    failDetail = "skill installation failed";
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("source", resolvedSource);
                out.put("installed", false);
                out.put("detail", failDetail);
                return out;
            }

            Object skillObj = payload.get("skill");
            Map<String, Object> skill = skillObj instanceof Map<?, ?> s
                    ? castMap(s)
                    : new LinkedHashMap<>();
            String name = asStr(skill.get("name")).strip();
            if (name.isEmpty()) {
                // When the backend does not return a name explicitly, infer a
                // stable value from the identifier.
                if ("skillnet".equals(resolvedSource)) {
                    name = Path.of(target).getFileName().toString();
                } else {
                    name = target;
                }
            }

            Map<String, Object> installedItem = buildInstalledItem(name, resolvedSource);
            String installedName = asStr(installedItem.get("name"));
            String installedDesc = asStr(installedItem.get("description")).strip();
            String installedSkillFile = asStr(installedItem.get("skill_file"));
            String installedSkillDir = asStr(installedItem.get("skill_dir"));
            String detail = "Skill installed successfully. Available now: - `" + installedName
                    + "`: " + (installedDesc.isEmpty() ? "No description provided." : installedDesc);
            if (!installedSkillFile.isEmpty()) {
                detail = detail + " Read SKILL.md before use.";
            }
            LOGGER.info("[SkillToolkit] install_skill succeeded: name={} source={} local_path={}",
                    installedName, resolvedSource, installedSkillDir);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("source", resolvedSource);
            out.put("installed", true);
            out.put("name", installedName);
            out.put("description", installedItem.get("description"));
            out.put("identifier", installedItem.get("identifier"));
            out.put("skill_file", installedItem.get("skill_file"));
            out.put("detail", detail);
            return out;
        } catch (Exception exc) {
            LOGGER.error("install_skill failed", exc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("source", String.valueOf(source));
            out.put("installed", false);
            out.put("detail", String.valueOf(exc));
            return out;
        }
    }

    // ------------------------------------------------------------------
    // Tool: uninstall_skill
    // ------------------------------------------------------------------

    /**
     * Uninstall a skill by name.
     *
     * @param name installed skill name to remove
     * @return uninstall result
     */
    @ToolDefinition(
            name = "uninstall_skill",
            description = "Uninstall an installed skill by name."
    )
    public Map<String, Object> uninstallSkill(String name) {
        Map<String, Object> installedItem;
        String canonicalName;
        Map<String, Object> payload;
        try {
            String skillName = asStr(name).strip();
            LOGGER.info("[SkillToolkit] uninstall_skill called: name={}", skillName);
            if (skillName.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("removed", false);
                out.put("detail", "name is required");
                return out;
            }
            if (isBuiltinSkill(skillName)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("removed", false);
                out.put("name", skillName);
                out.put("detail", "Built-in skills cannot be uninstalled.");
                return out;
            }

            Map<String, Object> installedPayload = listInstalledSkills();
            if (!Boolean.TRUE.equals(installedPayload.get("success"))) {
                String detail = asStr(installedPayload.get("detail")).strip();
                if (detail.isEmpty()) {
                    detail = "failed to inspect installed skills";
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("removed", false);
                out.put("name", skillName);
                out.put("detail", detail);
                return out;
            }

            Object itemsObj = installedPayload.get("items");
            List<Map<String, Object>> items = itemsObj instanceof List<?> list
                    ? castMapList(list)
                    : new ArrayList<>();
            installedItem = matchInstalledItem(items, skillName);
            if (installedItem == null) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("removed", false);
                out.put("name", skillName);
                out.put("detail", "Skill `" + skillName + "` is not installed.");
                return out;
            }

            // The actual uninstall must use the disk canonical name so that a
            // display-name case mismatch does not leave the directory behind.
            canonicalName = asStr(firstNonEmpty(installedItem.get("name"), skillName)).strip();
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", canonicalName);
            payload = manager.handleSkillsUninstall(params);
        } catch (Exception exc) {
            LOGGER.error("uninstall_skill failed", exc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("removed", false);
            out.put("name", asStr(name).strip());
            out.put("detail", String.valueOf(exc));
            return out;
        }

        if (!Boolean.TRUE.equals(payload.get("success"))) {
            String detail = asStr(payload.get("detail")).strip();
            if (detail.isEmpty()) {
                detail = "skill uninstall failed";
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("removed", false);
            out.put("name", canonicalName);
            out.put("detail", detail);
            return out;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("removed", true);
        out.put("name", canonicalName);
        out.put("display_name", asStr(firstNonEmpty(installedItem.get("display_name"), canonicalName)));
        out.put("source", installedItem != null ? asStr(installedItem.get("source")) : "");
        out.put("detail", "Skill `" + canonicalName + "` uninstalled successfully.");
        return out;
    }

    /**
     * List installed skills for internal toolkit reuse.
     *
     * @return installed skills payload
     */
    public Map<String, Object> listInstalledSkills() {
        try {
            LOGGER.info("[SkillToolkit] _list_installed_skills called");
            Map<String, Object> params = new LinkedHashMap<>();
            Map<String, Object> payload = manager.handleSkillsInstalled(params);
            List<Map<String, Object>> pluginItems = new ArrayList<>();
            Object pluginsObj = payload.get("plugins");
            if (pluginsObj instanceof List<?> plugins) {
                for (Object plugin : plugins) {
                    if (!(plugin instanceof Map<?, ?>)) {
                        continue;
                    }
                    Map<String, Object> pluginMap = castMap(plugin);
                    String name = asStr(pluginMap.get("plugin_name")).strip();
                    String source = asStr(pluginMap.get("marketplace")).strip();
                    if (source.isEmpty()) {
                        source = "local";
                    }
                    if (!name.isEmpty()) {
                        pluginItems.add(buildInstalledItem(name, source));
                    }
                }
            }

            List<Map<String, Object>> items = new ArrayList<>();
            Set<String> seen = new java.util.LinkedHashSet<>();
            for (Map<String, Object> item : pluginItems) {
                String name = asStr(item.get("name")).strip();
                if (name.isEmpty() || seen.contains(name)) {
                    continue;
                }
                seen.add(name);
                items.add(item);
            }

            for (Map<String, Object> localSkill : manager.getLocalSkills()) {
                if (!(localSkill instanceof Map)) {
                    continue;
                }
                String name = asStr(localSkill.get("name")).strip();
                if (name.isEmpty() || seen.contains(name)) {
                    continue;
                }
                String source = asStr(localSkill.get("source")).strip();
                if (source.isEmpty()) {
                    source = "local";
                }
                seen.add(name);
                items.add(buildInstalledItem(name, source));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("items", items);
            out.put("detail", "");
            return out;
        } catch (Exception exc) {
            LOGGER.error("list_installed_skills failed", exc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("items", new ArrayList<>());
            out.put("detail", String.valueOf(exc));
            return out;
        }
    }

    // ------------------------------------------------------------------
    // Tool registration
    // ------------------------------------------------------------------

    /**
     * Return skill-management tools for agent registration.
     *
     * @return list of registered tools
     */
    public List<Tool> getTools() {
        return Arrays.asList(
                makeTool(
                        "search_skill",
                        "Search installable skills from SkillNet, ClawHub, TeamSkillsHub, "
                                + "and builtin directory. Use the returned identifier with install_skill "
                                + "(SkillNet URL, ClawHub slug, TeamSkillsHub asset_id, or skill name "
                                + "when source is builtin).",
                        buildSearchSkillInputParams(),
                        inputs -> {
                            String q = asStr(inputs.get("query"));
                            String src = asStr(inputs.get("source"), DEFAULT_SOURCE);
                            int lim = safeInt(inputs.get("limit"), 10);
                            return searchSkill(q, src, lim);
                        }),
                makeTool(
                        "install_skill",
                        "Install a skill. For skills found via search_skill, pass the identifier "
                                + "and matching source. For builtin skills (not yet installed but available "
                                + "locally), use source='builtin' and identifier=skill_name directly — "
                                + "no prior search needed.",
                        buildInstallSkillInputParams(),
                        inputs -> {
                            String ident = asStr(inputs.get("identifier"));
                            String src = asStr(inputs.get("source"));
                            int timeout = safeInt(inputs.get("timeout_sec"), 60);
                            return installSkill(ident, src, timeout);
                        }),
                makeTool(
                        "uninstall_skill",
                        "Uninstall an installed skill by name.",
                        buildUninstallSkillInputParams(),
                        inputs -> {
                            String n = asStr(inputs.get("name"));
                            return uninstallSkill(n);
                        })
        );
    }

    /**
     * Wrap a function as a {@link LocalFunction} tool, matching the existing
     * toolkit registration convention.
     *
     * @param name        tool name
     * @param description tool description
     * @param inputParams input schema map
     * @param func        tool function
     * @return the wrapped tool
     */
    private static Tool makeTool(
            String name, String description,
            Map<String, Object> inputParams,
            java.util.function.Function<Map<String, Object>, Object> func) {
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .build();
        return new LocalFunction(card, func);
    }

    private static Map<String, Object> buildSearchSkillInputParams() {
        Map<String, Object> queryProp = mapOf(
                "type", "string",
                "description", "Search query for the skill.");
        Map<String, Object> sourceProp = mapOf(
                "type", "string",
                "enum", List.of("auto", "skillnet", "clawhub", "teamskillshub", "builtin"),
                "description",
                "Skill source to search. Defaults to skillnet. "
                        + "Use auto to search all sources including builtin. "
                        + "Use builtin to search locally available builtin skills.",
                "default", "skillnet");
        Map<String, Object> limitProp = mapOf(
                "type", "integer",
                "description", "Maximum number of skills to return.",
                "default", 10);
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "query", queryProp,
                        "source", sourceProp,
                        "limit", limitProp),
                "required", List.of("query"));
    }

    private static Map<String, Object> buildInstallSkillInputParams() {
        Map<String, Object> identifierProp = mapOf("type", "string");
        Map<String, Object> sourceProp = mapOf(
                "type", "string",
                "enum", List.of("skillnet", "clawhub", "teamskillshub", "builtin"),
                "description",
                "Explicit source matching search_skill items, or 'builtin' "
                        + "for locally available skills that don't need online search. "
                        + "Use teamskillshub for Team Skills Hub.");
        Map<String, Object> timeoutProp = mapOf(
                "type", "integer",
                "description", "Installation timeout in seconds.",
                "default", 60);
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "identifier", identifierProp,
                        "source", sourceProp,
                        "timeout_sec", timeoutProp),
                "required", List.of("identifier", "source"));
    }

    private static Map<String, Object> buildUninstallSkillInputParams() {
        Map<String, Object> nameProp = mapOf(
                "type", "string",
                "description", "Installed skill name to remove.");
        return mapOf(
                "type", "object",
                "properties", mapOf("name", nameProp),
                "required", List.of("name"));
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /**
     * Return the first non-null/non-empty argument, or empty string.
     *
     * @param values candidate values
     * @return first non-empty value as string, or empty string
     */
    private static Object firstNonEmpty(Object... values) {
        for (Object v : values) {
            if (v == null) {
                continue;
            }
            String s = String.valueOf(v);
            if (!s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    /**
     * Coerce an object to a non-null string.
     *
     * @param value value
     * @return string (empty if null)
     */
    private static String asStr(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Coerce an object to a non-null string with a fallback.
     *
     * @param value    value
     * @param fallback fallback when null
     * @return string
     */
    private static String asStr(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    /**
     * Python-style {@code repr()} approximation for query logging strings.
     *
     * @param value value
     * @return quoted representation
     */
    private static String repr(String value) {
        return "'" + value + "'";
    }

    /**
     * Return the last path segment of {@code value} (after the last {@code /}).
     *
     * @param value value
     * @return last segment
     */
    private static String lastSegment(String value) {
        int idx = value.lastIndexOf('/');
        return idx >= 0 ? value.substring(idx + 1) : value;
    }

    /**
     * Return a sorted list copy of a set.
     *
     * @param set source set
     * @return sorted list
     */
    private static List<String> sortedList(Set<String> set) {
        List<String> list = new ArrayList<>(set);
        Collections.sort(list);
        return list;
    }

    /**
     * List the immediate children of a directory.
     *
     * @param dir directory
     * @return list of child paths (empty on failure)
     */
    private static List<Path> listDirChildren(Path dir) {
        List<Path> children = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                children.add(entry);
            }
        } catch (IOException e) {
            return children;
        }
        return children;
    }

    /**
     * Build a {@link LinkedHashMap} from alternating key/value arguments.
     *
     * @param kv alternating key/value pairs
     * @return mutable map
     */
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    /**
     * Cast a {@code Map<?,?>} into a {@code Map<String,Object>}.
     *
     * @param m source map
     * @return typed map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object m) {
        return (Map<String, Object>) m;
    }

    /**
     * Cast a list of maps into a typed list of maps.
     *
     * @param list source list
     * @return typed list
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castMapList(List<?> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?>) {
                out.add((Map<String, Object>) o);
            }
        }
        return out;
    }
}
