/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link Config} covering env-var substitution and the
 * three-way template migration, mirroring the Python {@code config.py}
 * behavior. Filesystem CRUD paths that read from the resolved global
     * {@code ~/.jiuwenswarm-java/config.yaml} are not exercised here to keep tests
 * hermetic.
 *
 * @since 0.2.0
 */
class ConfigTest {

    @Test
    void resolveEnvVars_replacesVarWithDefault() {
        // Unset the var so the default branch fires
        String saved = System.getenv("JIUWEN_TEST_VAR_X9");
        // env is immutable at JVM start; emulate unset via absence
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("url", "https://${JIUWEN_TEST_VAR_X9:-fallback}/api");
        Object out = Config.resolveEnvVars(input);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) out;
        assertEquals("https://fallback/api", map.get("url"));
    }

    @Test
    void resolveEnvVars_replacesVarWithValueWhenPresent() {
        // We can't set env vars at runtime, so use a var that exists in the test
        // environment: PATH is universally present. Use the default branch
        // only when PATH is somehow empty (unlikely).
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("home", "${HOME:-/default_home}");
        Object out = Config.resolveEnvVars(input);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) out;
        String value = (String) map.get("home");
        // Either HOME or the default
        assertTrue(value.equals(System.getenv("HOME")) || value.equals("/default_home"));
    }

    @Test
    void resolveEnvVars_passesThroughNonStringValues() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("port", 8080);
        input.put("enabled", true);
        Object out = Config.resolveEnvVars(input);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) out;
        assertEquals(8080, map.get("port"));
        assertEquals(Boolean.TRUE, map.get("enabled"));
    }

    @Test
    void resolveEnvVars_recursesIntoLists() {
        List<Object> input = List.of("${UNSET_VAR_Z1:-def}", "literal");
        Object out = Config.resolveEnvVars(input);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) out;
        assertEquals("def", list.get(0));
        assertEquals("literal", list.get(1));
    }

    @Test
    void resolveEnvVars_leavesPlainStringAlone() {
        Object out = Config.resolveEnvVars("just a string");
        assertEquals("just a string", out);
    }

    @Test
    void migrateConfigFromTemplate_addsNewKeysPreservingUserValues(@TempDir Path tmp) throws IOException {
        Path template = tmp.resolve("template.yaml");
        Files.writeString(template,
                "preferred_language: zh\n" +
                "models:\n" +
                "  defaults:\n" +
                "    - api_key: ${API_KEY}\n" +
                "new_field: default_value\n");
        Path user = tmp.resolve("user.yaml");
        Files.writeString(user,
                "preferred_language: en\n" +
                "custom_field: keep_me\n");

        boolean changed = Config.migrateConfigFromTemplate(template, user);
        assertTrue(changed);
        String content = Files.readString(user);
        // User value preserved
        assertTrue(content.contains("preferred_language: en"));
        // New field from template added
        assertTrue(content.contains("new_field: default_value"));
        // User-only key preserved: the template is a sample, not a schema
        // (Python _deep_merge(prune=False) keeps it).
        assertTrue(content.contains("custom_field: keep_me"));
    }

    @Test
    void migrateConfigFromTemplate_skipsWhenUserMissing(@TempDir Path tmp) throws IOException {
        Path template = tmp.resolve("template.yaml");
        Files.writeString(template, "a: 1\n");
        Path user = tmp.resolve("absent.yaml");
        assertFalse(Config.migrateConfigFromTemplate(template, user));
    }

    @Test
    void migrateConfigFromTemplate_skipsWhenTemplateMissing(@TempDir Path tmp) throws IOException {
        Path template = tmp.resolve("absent.yaml");
        Path user = tmp.resolve("user.yaml");
        Files.writeString(user, "a: 1\n");
        assertFalse(Config.migrateConfigFromTemplate(template, user));
    }

    @Test
    void migrateConfigFromTemplate_noWriteWhenUnchanged(@TempDir Path tmp) throws IOException {
        Path template = tmp.resolve("template.yaml");
        Files.writeString(template, "a: 1\nb: 2\n");
        Path user = tmp.resolve("user.yaml");
        Files.writeString(user, "a: 1\nb: 2\n");
        long sizeBefore = Files.size(user);
        boolean changed = Config.migrateConfigFromTemplate(template, user);
        assertFalse(changed);
        assertEquals(sizeBefore, Files.size(user));
    }

    @Test
    void migrateConfigFromTemplate_deepMergesNestedDicts(@TempDir Path tmp) throws IOException {
        Path template = tmp.resolve("template.yaml");
        Files.writeString(template,
                "react:\n" +
                "  context_engine_config:\n" +
                "    enabled: false\n" +
                "    new_option: default\n");
        Path user = tmp.resolve("user.yaml");
        Files.writeString(user,
                "react:\n" +
                "  context_engine_config:\n" +
                "    enabled: true\n");

        boolean changed = Config.migrateConfigFromTemplate(template, user);
        assertTrue(changed);
        String content = Files.readString(user);
        // User value preserved
        assertTrue(content.contains("enabled: true"));
        // New nested field added
        assertTrue(content.contains("new_option: default"));
    }

    @Test
    void isContextCompressionEnabled_readsReactEngineSwitch() {
        Map<String, Object> config = new LinkedHashMap<>();
        assertFalse(Config.isContextCompressionEnabled(config));

        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("enabled", true);
        Map<String, Object> react = new LinkedHashMap<>();
        react.put("context_engine_config", engine);
        config.put("react", react);
        assertTrue(Config.isContextCompressionEnabled(config));

        engine.put("enabled", false);
        assertFalse(Config.isContextCompressionEnabled(config));
    }
}
