/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Loads visible and version rules from inline properties or bounded external files.
 *
 * @since 2026-10-23
 */
public final class ExternalListFileLoader {
    private static final int MAX_BYTES = 64 * 1024;

    record Input(Object parsed, String path, String fingerprint, boolean file) {
    }

    /**
     * Replaces the configured source with inline values when no file is configured.
     *
     * @param configured configured file path, may be blank
     * @param inline inline value supplied through properties
     * @return parsed input with its real source marker
     */
    private static Input inlineInput(String configured, Object inline) {
        return new Input(inline, configured, digest(new Yaml().dump(inline).getBytes(StandardCharsets.UTF_8)), false);
    }

    /**
     * Reads the configured rule file and records its stable path and fingerprint.
     *
     * @param path absolute normalized path to read
     * @param kind configured rule source kind
     * @return parsed input carrying the file source
     */
    private static Input fileInput(Path path, InvalidSkillHubRulesException.RuleSourceKind kind) {
        try {
            BasicFileAttributes before = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || before.size() > MAX_BYTES) {
                throw invalid(kind, new Input(null, path.toString(), "", true),
                        "rule file must be a regular file no larger than 64 KiB");
            }
            byte[] data;
            try (var in = Files.newInputStream(path)) {
                data = in.readNBytes(MAX_BYTES + 1);
            }
            BasicFileAttributes after = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            boolean stable = data.length <= MAX_BYTES && data.length == before.size() && before.size() == after.size()
                    && before.lastModifiedTime().equals(after.lastModifiedTime())
                    && Objects.equals(before.fileKey(), after.fileKey());
            if (!stable) {
                throw invalid(kind, new Input(null, path.toString(), "", true),
                        "rule file changed while it was being read");
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            options.setCodePointLimit(MAX_BYTES);
            Object parsed = new Yaml(new SafeConstructor(options)).load(new String(data, StandardCharsets.UTF_8));
            return new Input(parsed, path.toString(), digest(data), true);
        } catch (IOException | YAMLException ex) {
            throw invalid(kind, new Input(null, path.toString(), "", true),
                    "rule file must contain valid YAML");
        }
    }

    /**
     * Resolves the configured source for one rule kind.
     *
     * @param configured configured file path, may be blank
     * @param inline inline value supplied through properties
     * @param kind configured rule source kind
     * @return parsed input with its real source marker
     */
    private static Input input(
            String configured, Object inline, InvalidSkillHubRulesException.RuleSourceKind kind) {
        if (configured == null || configured.isBlank()) {
            return inlineInput("", inline);
        }
        return fileInput(Path.of(configured).toAbsolutePath().normalize(), kind);
    }

    /**
     * Validates inline properties during initialization, while external files remain per-round inputs.
     *
     * @param hub properties carrying the inline visible list
     * @param sync properties carrying the inline rules
     */
    public void validateInline(SkillHubMiddlewareProperties hub, SkillSyncProperties sync) {
        SkillHubMiddlewareProperties inlineHub = new SkillHubMiddlewareProperties();
        inlineHub.setVisibleSkills(hub.getVisibleSkills());
        SkillSyncProperties inlineSync = new SkillSyncProperties();
        inlineSync.setVersionRules(sync.getVersionRules());
        load(inlineHub, inlineSync);
    }

    /**
     * Loads the visible and version rule sources; an unreadable or contradictory file fails the
     * round instead of silently widening the visible set.
     *
     * @param hub properties carrying the inline lists and file locations
     * @param sync properties carrying the pinned rule entries
     * @return resolved rules together with their fingerprint
     */
    public Rules load(SkillHubMiddlewareProperties hub, SkillSyncProperties sync) {
        Input visible = input(
                hub.getVisibleSkillsFile(), hub.getVisibleSkills(),
                InvalidSkillHubRulesException.RuleSourceKind.VISIBLE);
        Set<String> ids = visibleIds(visible);
        if (visible.file() && ids.isEmpty()) {
            throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VISIBLE, visible,
                    "visible skills file must not be empty");
        }
        Input versions = input(
                sync.getVersionRulesFile(), inlineVersionRows(sync),
                InvalidSkillHubRulesException.RuleSourceKind.VERSION);
        Map<String, Rule> rules = versionRules(versions);
        return new Rules(ids, rules, source(visible, ids.size()), source(versions, rules.size()));
    }

    private static Set<String> visibleIds(Input visible) {
        Set<String> ids = new LinkedHashSet<>();
        for (Object value : list(visible.parsed(), false,
                InvalidSkillHubRulesException.RuleSourceKind.VISIBLE, visible)) {
            if (!ids.add(string(value, InvalidSkillHubRulesException.RuleSourceKind.VISIBLE, visible))) {
                throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VISIBLE, visible,
                        "visible skills must contain unique non-blank identifiers");
            }
        }
        return ids;
    }

    private static List<Map<String, Object>> inlineVersionRows(SkillSyncProperties sync) {
        if (sync.getVersionRules() == null) {
            throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VERSION, inlineInput("", null),
                    "version rules must not be null");
        }
        List<Map<String, Object>> inline = new ArrayList<>();
        for (SkillSyncProperties.VersionRule rule : sync.getVersionRules()) {
            if (rule == null) {
                throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VERSION, inlineInput("", null),
                        "version rules must not contain null entries");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("skill-id", rule.getSkillId());
            row.put("mode", rule.getMode() == null ? null : rule.getMode().name());
            if (rule.getName() != null) {
                row.put("name", rule.getName());
            }
            if (rule.getVersion() != null) {
                row.put("version", rule.getVersion());
            }
            inline.add(row);
        }
        return inline;
    }

    private static Map<String, Rule> versionRules(Input versions) {
        Map<String, Rule> rules = new LinkedHashMap<>();
        for (Object item : list(versions.parsed(), true,
                InvalidSkillHubRulesException.RuleSourceKind.VERSION, versions)) {
            if (!(item instanceof Map<?, ?> row)
                    || !Set.of("skill-id", "name", "mode", "version").containsAll(row.keySet())) {
                throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VERSION, versions,
                        "each version rule must be a map with skill-id, name, mode and version");
            }
            Rule rule = versionRule(row, versions);
            if (rules.putIfAbsent(rule.skillId(), rule) != null) {
                throw invalid(InvalidSkillHubRulesException.RuleSourceKind.VERSION, versions,
                        "version rules must contain unique skill identifiers");
            }
        }
        return rules;
    }

    private static Rule versionRule(Map<?, ?> row, Input versions) {
        var kind = InvalidSkillHubRulesException.RuleSourceKind.VERSION;
        String id = string(row.get("skill-id"), kind, versions);
        if (row.containsKey("name")) {
            string(row.get("name"), kind, versions);
        }
        SkillSyncProperties.Mode mode;
        try {
            mode = SkillSyncProperties.Mode.valueOf(string(row.get("mode"), kind, versions));
        } catch (IllegalArgumentException ex) {
            throw invalid(kind, versions, "mode must be LATEST or PIN");
        }
        String version = row.containsKey("version") ? string(row.get("version"), kind, versions) : null;
        boolean pinWithoutVersion = mode == SkillSyncProperties.Mode.PIN && version == null;
        boolean latestWithVersion = mode == SkillSyncProperties.Mode.LATEST && version != null;
        if (pinWithoutVersion || latestWithVersion) {
            throw invalid(kind, versions, "PIN requires a version and LATEST must not set one");
        }
        return new Rule(id, mode, version);
    }

    private static Source source(Input input, int count) {
        return new Source(input.file() ? "FILE" : "INLINE", input.path(), input.fingerprint(), count);
    }

    private static List<?> list(
            Object value, boolean emptyAllowed, InvalidSkillHubRulesException.RuleSourceKind kind, Input input) {
        if (value == null && emptyAllowed) {
            return List.of();
        }
        if (!(value instanceof List<?> result)) {
            throw invalid(kind, input, "rule source must be a list");
        }
        return result;
    }

    private static String string(
            Object value, InvalidSkillHubRulesException.RuleSourceKind kind, Input input) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw invalid(kind, input, "rule values must be non-blank strings");
        }
        return text;
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Builds a typed rule validation failure for a specific source.
     *
     * @param kind configured rule source kind
     * @param input rule source that failed validation
     * @param detail structural reason without rule content
     * @return typed configuration failure
     */
    private static InvalidSkillHubRulesException invalid(
            InvalidSkillHubRulesException.RuleSourceKind kind, Input input, String detail) {
        return new InvalidSkillHubRulesException(kind, input, detail);
    }

    public record Source(String kind, String path, String fingerprint, int count) {
    }

    public record Rule(String skillId, SkillSyncProperties.Mode mode, String version) {
    }

    public record Rules(Set<String> visible, Map<String, Rule> versions, Source visibleSource, Source versionSource) {
        public Rules {
            visible = Set.copyOf(visible);
            versions = Map.copyOf(versions);
        }
    }
}
