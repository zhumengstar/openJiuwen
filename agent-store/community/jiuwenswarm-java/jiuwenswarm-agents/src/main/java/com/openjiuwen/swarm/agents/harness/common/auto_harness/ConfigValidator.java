/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration validator for scheduled auto-harness tasks.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.config_validator}.
 *
 * <p>Required fields:
 * <ul>
 *   <li>{@code git.user_name} — Git commit username (also sets fork_owner and gitcode.username)</li>
 *   <li>{@code git.user_email} — Git commit email</li>
 *   <li>{@code gitcode.access_token} — GitCode API token (optional, can use env var)</li>
 * </ul>
 */
public final class ConfigValidator {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigValidator.class);

    /** Field definition for a required config entry. */
    public static final class FieldDef {

        public String id;
        public String key;
        public String prompt;
        public String section;
        public boolean optional = false;
        public String envVar;
        public List<Map<String, String>> alsoSet;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("key", key);
            m.put("prompt", prompt);
            m.put("section", section);
            m.put("optional", optional);
            if (envVar != null) {
                m.put("env_var", envVar);
            }
            if (alsoSet != null) {
                m.put("also_set", alsoSet);
            }
            return m;
        }
    }

    private static List<FieldDef> buildRequiredFields() {
        List<FieldDef> fields = new ArrayList<>();

        FieldDef userName = new FieldDef();
        userName.id = "git.user_name";
        userName.key = "user_name";
        userName.prompt = "请输入用户名（用于 git commit、创建 PR、GitCode 登录）";
        userName.section = "git";
        userName.optional = false;
        List<Map<String, String>> alsoSet = new ArrayList<>();
        Map<String, String> a1 = new LinkedHashMap<>();
        a1.put("section", "git");
        a1.put("key", "fork_owner");
        alsoSet.add(a1);
        Map<String, String> a2 = new LinkedHashMap<>();
        a2.put("section", "gitcode");
        a2.put("key", "username");
        alsoSet.add(a2);
        userName.alsoSet = alsoSet;
        fields.add(userName);

        FieldDef userEmail = new FieldDef();
        userEmail.id = "git.user_email";
        userEmail.key = "user_email";
        userEmail.prompt = "请输入 git 邮箱（用于 commit）";
        userEmail.section = "git";
        userEmail.optional = false;
        fields.add(userEmail);

        FieldDef accessToken = new FieldDef();
        accessToken.id = "gitcode.access_token";
        accessToken.key = "access_token";
        accessToken.prompt = "请输入 GitCode Access Token（或配置环境变量 GITCODE_ACCESS_TOKEN）";
        accessToken.section = "gitcode";
        accessToken.optional = true;
        accessToken.envVar = "GITCODE_ACCESS_TOKEN";
        fields.add(accessToken);

        return fields;
    }

    public static final List<FieldDef> REQUIRED_FIELDS = buildRequiredFields();

    private final Path configPath;
    private final Object baseConfig;

    public ConfigValidator(Path configPath, Object baseConfig) {
        this.configPath = configPath;
        this.baseConfig = baseConfig;
    }

    public ConfigValidator(Path configPath) {
        this(configPath, null);
    }

    // ── YAML helpers ─────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadConfigYaml() {
        if (!Files.isRegularFile(configPath)) {
            return new LinkedHashMap<>();
        }
        try {
            String text = Files.readString(configPath, StandardCharsets.UTF_8);
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(text);
            if (loaded == null) {
                return new LinkedHashMap<>();
            }
            if (loaded instanceof Map<?, ?> m) {
                return (Map<String, Object>) (Map<?, ?>) m;
            }
        } catch (Exception e) {
            LOG.warn("[ConfigValidator] Failed to load config: {}", e.getMessage());
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private void saveConfigYaml(Map<String, Object> config) {
        try {
            DumperOptions opts = new DumperOptions();
            opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            opts.setPrettyFlow(true);
            Yaml yaml = new Yaml(opts);
            String dumped = yaml.dump(config);
            Files.writeString(configPath, dumped, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("[ConfigValidator] Failed to save config: {}", e.getMessage());
        }
    }

    // ── Value lookup ────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private String getConfigValue(String section, String key) {
        // Try base_config first (reflection — AutoHarnessConfig object)
        if (baseConfig != null) {
            try {
                Field sectionField = baseConfig.getClass().getDeclaredField(section);
                sectionField.setAccessible(true);
                Object sectionObj = sectionField.get(baseConfig);
                if (sectionObj != null) {
                    Field keyField = sectionObj.getClass().getDeclaredField(key);
                    keyField.setAccessible(true);
                    Object value = keyField.get(sectionObj);
                    if (value != null && !String.valueOf(value).isEmpty()) {
                        return String.valueOf(value);
                    }
                }
            } catch (NoSuchFieldException | IllegalAccessException ignored) {
                // fall through to YAML
            }
        }
        // Fall back to YAML
        Map<String, Object> config = loadConfigYaml();
        Object sectionObj = config.get(section);
        if (sectionObj instanceof Map<?, ?> secMap) {
            Object val = secMap.get(key);
            return val != null ? String.valueOf(val) : null;
        }
        return null;
    }

    // ── Public API ───────────────────────────────────────────────

    public Map<String, Object> checkConfig() {
        List<Map<String, Object>> missing = new ArrayList<>();
        for (FieldDef field : REQUIRED_FIELDS) {
            // Check env var override for optional fields
            if (field.optional && field.envVar != null) {
                String envVal = System.getenv(field.envVar);
                if (envVal != null && !envVal.isEmpty()) {
                    continue;
                }
            }
            String value = getConfigValue(field.section, field.key);
            if (value == null || value.isEmpty()) {
                missing.add(field.toMap());
            }
        }

        // For merged user_name field, check fork_owner/gitcode.username as fallback
        boolean userNameMissing = missing.stream().anyMatch(f -> "git.user_name".equals(f.get("id")));
        if (userNameMissing) {
            String forkOwner = getConfigValue("git", "fork_owner");
            String gitcodeUsername = getConfigValue("gitcode", "username");
            if ((forkOwner != null && !forkOwner.isEmpty())
                    || (gitcodeUsername != null && !gitcodeUsername.isEmpty())) {
                missing.removeIf(f -> "git.user_name".equals(f.get("id")));
                LOG.info("[ConfigValidator] git.user_name missing but " +
                        "fork_owner/gitcode.username exists, treating as valid");
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", missing.isEmpty());
        result.put("missing_fields", missing);
        result.put("config_path", String.valueOf(configPath));
        return result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> updateConfig(Map<String, Object> fields) {
        Map<String, Object> config = loadConfigYaml();
        List<String> updated = new ArrayList<>();

        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            String fieldId = entry.getKey();
            Object value = entry.getValue();
            for (FieldDef fieldDef : REQUIRED_FIELDS) {
                if (fieldDef.id.equals(fieldId)) {
                    String section = fieldDef.section;
                    String key = fieldDef.key;
                    config.computeIfAbsent(section, k -> new LinkedHashMap<>());
                    ((Map<String, Object>) config.get(section)).put(key, value);
                    updated.add(fieldId);

                    // Handle also_set
                    if (fieldDef.alsoSet != null) {
                        for (Map<String, String> target : fieldDef.alsoSet) {
                            String targetSection = target.get("section");
                            String targetKey = target.get("key");
                            config.computeIfAbsent(targetSection, k -> new LinkedHashMap<>());
                            ((Map<String, Object>) config.get(targetSection)).put(targetKey, value);
                            LOG.info("[ConfigValidator] Also set {}.{} = {}",
                                    targetSection, targetKey, value);
                        }
                    }
                    break;
                }
            }
        }

        saveConfigYaml(config);
        LOG.info("[ConfigValidator] Updated config fields: {}", updated);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("updated_fields", updated);
        return result;
    }
}
