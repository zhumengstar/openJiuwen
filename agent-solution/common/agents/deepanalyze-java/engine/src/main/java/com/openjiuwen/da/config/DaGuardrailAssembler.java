/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.da.assembly.DaAssetException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限护栏装配器：actrule 资产 → DeepAgentConfig.permissions 快照。
 *
 * <p>遵循 FEAT-040 范式（形状翻译 → 合并取严 → 快照 → 安装）：
 * 框架级 engine 资源 governance/actrule.yaml 与场景级 scenarios/&lt;场景&gt;/governance/actrule.yaml
 * 合并时取更严级别（deny &gt; ask &gt; allow）；产出快照写入 DeepAgentConfig.permissions，
 * core 装配块（permissions.enabled=true 时 PermissionFactory 注册权限中断 Rail）消费。
 * 不写入 permissions 以外的 core 配置（防双 Rail）。</p>
 *
 * @since 0.1.1
 */
public class DaGuardrailAssembler {
    /**
     * 权限级别：放行。
     */
    public static final String LEVEL_ALLOW = "allow";

    /**
     * 权限级别：需确认。
     */
    public static final String LEVEL_ASK = "ask";

    /**
     * 权限级别：拒绝。
     */
    public static final String LEVEL_DENY = "deny";

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_TOOLS = "tools";
    private static final String KEY_DEFAULTS = "defaults";
    private static final List<String> LEVELS_BY_STRICTNESS = List.of(LEVEL_ALLOW, LEVEL_ASK, LEVEL_DENY);

    /**
     * 把 actrule YAML 文本翻译为 permissions map（单来源）。
     *
     * @param actruleYaml actrule YAML 文本
     * @param sourceName 来源名（错误描述用）
     * @return permissions map（含 enabled/tools/defaults 键）
     */
    public Map<String, Object> translate(String actruleYaml, String sourceName) {
        Map<String, Object> raw;
        try {
            raw = YAML_MAPPER.readValue(actruleYaml, new TypeReference<Map<String, Object>>() {
            });
        } catch (JsonProcessingException ex) {
            throw new DaAssetException("actrule yaml parse failed source=" + sourceName
                    + " reason=" + ex.getMessage(), ex);
        }
        if (raw == null) {
            throw new DaAssetException("actrule yaml empty source=" + sourceName);
        }
        validateLevels(raw, sourceName);
        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put(KEY_ENABLED, Boolean.TRUE.equals(raw.get(KEY_ENABLED)));
        permissions.put(KEY_TOOLS, copyStringMap(raw.get(KEY_TOOLS)));
        permissions.put(KEY_DEFAULTS, copyStringMap(raw.get(KEY_DEFAULTS)));
        return permissions;
    }

    /**
     * 合并两个 permissions 快照，取更严级别（deny &gt; ask &gt; allow）。
     *
     * @param base 基础快照（框架级）
     * @param overlay 覆盖快照（场景级）
     * @return 合并快照（任一来源 enabled=true 则 enabled=true）
     */
    public Map<String, Object> mergeStricter(Map<String, Object> base, Map<String, Object> overlay) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put(KEY_ENABLED, Boolean.TRUE.equals(base.get(KEY_ENABLED))
                || Boolean.TRUE.equals(overlay.get(KEY_ENABLED)));
        merged.put(KEY_TOOLS, mergeLevelMaps(asMap(base.get(KEY_TOOLS)), asMap(overlay.get(KEY_TOOLS))));
        merged.put(KEY_DEFAULTS, mergeLevelMaps(asMap(base.get(KEY_DEFAULTS)), asMap(overlay.get(KEY_DEFAULTS))));
        return merged;
    }

    private static Map<String, String> mergeLevelMaps(Map<String, Object> base, Map<String, Object> overlay) {
        Map<String, String> merged = new LinkedHashMap<>();
        base.forEach((key, value) -> merged.put(key, String.valueOf(value)));
        overlay.forEach((key, value) -> merged.merge(key, String.valueOf(value),
                DaGuardrailAssembler::stricterOf));
        return merged;
    }

    private static String stricterOf(String first, String second) {
        int firstRank = LEVELS_BY_STRICTNESS.indexOf(first);
        int secondRank = LEVELS_BY_STRICTNESS.indexOf(second);
        return secondRank > firstRank ? second : first;
    }

    private static void validateLevels(Map<String, Object> raw, String sourceName) {
        validateLevelMap(raw.get(KEY_TOOLS), KEY_TOOLS, sourceName);
        validateLevelMap(raw.get(KEY_DEFAULTS), KEY_DEFAULTS, sourceName);
    }

    private static void validateLevelMap(Object levels, String key, String sourceName) {
        if (!(levels instanceof Map<?, ?> levelMap)) {
            return;
        }
        for (Map.Entry<?, ?> entry : levelMap.entrySet()) {
            String level = String.valueOf(entry.getValue());
            if (!LEVELS_BY_STRICTNESS.contains(level)) {
                throw new DaAssetException("actrule invalid permission level source=" + sourceName + " key=" + key
                        + "." + entry.getKey() + " value=" + level + " reason=must-be-allow-ask-or-deny");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    private static Map<String, String> copyStringMap(Object value) {
        Map<String, String> copy = new LinkedHashMap<>();
        asMap(value).forEach((key, mapValue) -> copy.put(key, String.valueOf(mapValue)));
        return copy;
    }
}
