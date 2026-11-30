/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Skill-state pure helpers.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/state_utils.py}
 * (164 lines). Every method here is a pure function over a
 * {@code Map<String,Object>} state dict — no SkillManager
 * dependency, no I/O aside from the single optional
 * {@link #loadExecutionDisabledSkills()} call. The file path
 * resolution itself is delegated to
 * {@link com.openjiuwen.swarm.common.Paths#getAgentSkillsDir()}
 * which is already in the Java port.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All helpers: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillStateUtils {

    private static final Logger LOG = LoggerFactory.getLogger(SkillStateUtils.class);

    private SkillStateUtils() {
    }

    /**
     * Resolves the {@code skills_state.json} file path under the agent
     * skills dir. Mirrors Python's
     * {@code jiuwenswarm.server.runtime.skill.skilldev.state_utils.get_state_file}.
     */
    public static java.nio.file.Path getStateFile() {
        return Paths.getAgentSkillsDir().resolve("skills_state.json");
    }

    /**
     * Normalize per-skill config records. Mirrors Python's
     * {@code normalize_skill_configs}.
     */
    public static Map<String, Map<String, Object>> normalizeSkillConfigs(Object rawConfigs) {
        if (!(rawConfigs instanceof Map<?, ?> outer)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : outer.entrySet()) {
            Object key = e.getKey();
            if (!(key instanceof String name)) {
                continue;
            }
            String trimmed = name.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            Object v = e.getValue();
            boolean enabled = (v instanceof Map<?, ?> m && m.get("enabled") instanceof Boolean b)
                    ? b
                    : true;
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("enabled", enabled);
            normalized.put(trimmed, cfg);
        }
        return normalized;
    }

    /** Collect all skill names recorded in installed / local state lists. */
    public static Set<String> getRegisteredSkillNames(Map<String, Object> state) {
        Set<String> names = new LinkedHashSet<>();
        if (state == null) {
            return names;
        }
        for (String key : List.of("installed_plugins", "local_skills")) {
            Object v = state.get(key);
            if (v instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        Object n = m.get("name");
                        if (n != null) {
                            String s = String.valueOf(n).trim();
                            if (!s.isEmpty()) {
                                names.add(s);
                            }
                        }
                    }
                }
            }
        }
        return names;
    }

    /** Keep only local skill records that still exist in the local skills dir. */
    public static List<Map<String, Object>> normalizeLocalSkills(
            Object rawLocalSkills, Set<String> existingLocalSkillNames) {
        if (!(rawLocalSkills instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            Object n = m.get("name");
            String name = n == null ? "" : String.valueOf(n).trim();
            if (name.isEmpty() || !existingLocalSkillNames.contains(name)) {
                continue;
            }
            out.add(new LinkedHashMap<>((Map<String, Object>) m));
        }
        return out;
    }

    /** Read a skill enabled flag with backward-compatible default true. */
    public static boolean getSkillEnabled(Map<String, Object> state, String skillName) {
        if (skillName == null || skillName.isEmpty()) {
            return true;
        }
        Object configs = state == null ? null : state.get("skill_configs");
        if (!(configs instanceof Map<?, ?> m)) {
            return true;
        }
        Object c = m.get(skillName);
        if (!(c instanceof Map<?, ?> cm)) {
            return true;
        }
        return cm.containsKey("enabled") ? Boolean.TRUE.equals(cm.get("enabled"))
                : true;
    }

    /** Persist a skill enabled flag into the in-memory state. */
    public static void setSkillEnabled(Map<String, Object> state, String skillName,
                                          boolean enabled) {
        if (state == null || skillName == null) {
            return;
        }
        Object existing = state.get("skill_configs");
        Map<String, Object> configs;
        if (existing instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            configs = typed;
        } else {
            configs = new LinkedHashMap<>();
            state.put("skill_configs", configs);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("enabled", enabled);
        configs.put(skillName, entry);
    }

    /** Drop a skill's per-skill config record. Returns true if removed. */
    public static boolean removeSkillConfig(Map<String, Object> state, String skillName) {
        if (state == null || skillName == null || skillName.isEmpty()) {
            return false;
        }
        Object configs = state.get("skill_configs");
        if (!(configs instanceof Map<?, ?> m) || !m.containsKey(skillName)) {
            return false;
        }
        m.remove(skillName);
        return true;
    }

    /** Return sorted disabled skill names from the canonical config. */
    public static List<String> listDisabledSkills(Map<String, Object> state) {
        if (state == null) {
            return List.of();
        }
        Object configs = state.get("skill_configs");
        if (!(configs instanceof Map<?, ?> m)) {
            return List.of();
        }
        Set<String> names = new TreeSet<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!(e.getKey() instanceof String name)) {
                continue;
            }
            if (!(e.getValue() instanceof Map<?, ?> cm)) {
                continue;
            }
            if (Boolean.FALSE.equals(cm.get("enabled"))) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    /** Return disabled skill names that are currently installed. */
    public static List<String> listExecutionDisabledSkills(Map<String, Object> state) {
        Set<String> registered = getRegisteredSkillNames(state);
        if (registered.isEmpty()) {
            return List.of();
        }
        List<String> disabled = listDisabledSkills(state);
        if (disabled.isEmpty()) {
            return List.of();
        }
        return disabled.stream().filter(registered::contains).toList();
    }

    /** Read skills_state.json and return disabled + installed skill names. */
    public static List<String> loadExecutionDisabledSkills() {
        try {
            java.nio.file.Path file = getStateFile();
            if (Files.exists(file)) {
                String text = Files.readString(file);
                @SuppressWarnings("unchecked")
                Map<String, Object> state = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(text, Map.class);
                return listExecutionDisabledSkills(state);
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Failed to load disabled skills: {}", ex.getMessage());
        }
        return List.of();
    }

    /** Filter out skill names that are currently disabled. */
    public static List<String> filterVisibleSkillNames(List<String> names) {
        if (names == null) {
            return List.of();
        }
        Set<String> disabled = Set.copyOf(loadExecutionDisabledSkills());
        if (disabled.isEmpty()) {
            return names;
        }
        return names.stream().filter(n -> !disabled.contains(n)).toList();
    }
}
