/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Filesystem-backed unit tests for {@link Config} CRUD operations not
 * exercised by {@link ConfigTest} (env-substitution + template migration).
 *
 * <p>Redirects {@link Paths#getUserHome()} to a {@link TempDir} so tests stay
 * hermetic and read/write a real {@code config.yaml}.
 *
 * @since 0.2.0
 */
class ConfigCrudTest {

    @TempDir
    Path tmp;

    private Path savedHomeCache;
    private boolean savedInitFlag;

    @BeforeEach
    void redirectPaths() throws IOException {
        // Snapshot Paths' internal state so we can restore it after the test.
        savedHomeCache = Paths.getUserHome();
        Paths.setUserHome(tmp, false);
        // Touch the config dir so getConfigFile() exists as a parent.
        Files.createDirectories(Paths.getConfigDir());
        // Seed an empty config.
        Config.setConfig(new LinkedHashMap<>());
    }

    @AfterEach
    void restorePaths() {
        // Reset to the real user home. We can't easily snapshot the original
        // init flag; force re-resolve on next use.
        Paths.setUserHome(savedHomeCache, false);
    }

    @Test
    void permissionsTools_createReadUpdateDelete() {
        // Initially empty
        Map<String, Object> initial = Config.getPermissionsTools();
        assertTrue(((Map<?, ?>) initial.getOrDefault("tools", new LinkedHashMap<>())).isEmpty());

        // Update a tool level
        Config.updatePermissionsToolInConfig("read_file", "allow");
        Map<String, Object> afterCreate = Config.getPermissionsTools();
        @SuppressWarnings("unchecked")
        Map<String, String> tools = (Map<String, String>) afterCreate.get("tools");
        assertEquals("allow", tools.get("read_file"));

        // Update again (overwrite) — valid levels are allow|ask|deny
        Config.updatePermissionsToolInConfig("read_file", "ask");
        assertEquals("ask",
                ((Map<?, ?>) Config.getPermissionsTools().get("tools")).get("read_file"));

        // Delete
        boolean deleted = Config.deletePermissionsToolInConfig("read_file");
        assertTrue(deleted);
        assertNull(((Map<?, ?>) Config.getPermissionsTools().getOrDefault("tools", new LinkedHashMap<>()))
                .get("read_file"));
    }

    @Test
    void permissionsTools_replaceAll() {
        Map<String, Object> replacement = new LinkedHashMap<>();
        Map<String, Object> tools = new LinkedHashMap<>();
        tools.put("write_file", "deny");
        tools.put("exec_command", "ask");
        replacement.put("tools", tools);

        Config.replacePermissionsToolsInConfig(tools);
        Map<String, Object> read = Config.getPermissionsTools();
        @SuppressWarnings("unchecked")
        Map<String, String> got = (Map<String, String>) read.get("tools");
        assertEquals(2, got.size());
        assertEquals("deny", got.get("write_file"));
    }

    @Test
    void permissionsTools_legacyStarLevelPreserved() {
        // Legacy form: {"*": "allow"}
        Map<String, Object> tools = new LinkedHashMap<>();
        tools.put("*", "allow");
        Config.replacePermissionsToolsInConfig(tools);

        Map<String, Object> read = Config.getPermissionsTools();
        @SuppressWarnings("unchecked")
        Map<String, String> got = (Map<String, String>) read.get("tools");
        assertEquals("allow", got.get("*"));
    }

    @Test
    void permissionsRules_createUpdateDelete() {
        // Create a rule
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("pattern", "rm -rf");
        rule.put("tools", List.of("exec_command"));
        rule.put("severity", "high");
        rule.put("action", "deny");
        Map<String, Object> created = Config.createPermissionsRuleInConfig(rule);
        assertNotNull(created.get("id"));

        // Read it back
        Map<String, Object> rules = Config.getPermissionsRules();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) rules.get("rules");
        assertEquals(1, list.size());

        // Patch
        String ruleId = String.valueOf(created.get("id"));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("action", "ask");
        Config.updatePermissionsRuleInConfig(ruleId, patch);

        Map<String, Object> after = Config.getPermissionsRules();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list2 = (List<Map<String, Object>>) after.get("rules");
        assertEquals("ask", list2.get(0).get("action"));

        // Delete
        boolean deleted = Config.deletePermissionsRuleInConfig(ruleId);
        assertTrue(deleted);
        Map<String, Object> afterDel = Config.getPermissionsRules();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list3 = (List<Map<String, Object>>) afterDel.get("rules");
        assertTrue(list3.isEmpty());
    }

    @Test
    void permissionsRuleCreate_emptyToolsRejected() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("pattern", "x");
        rule.put("tools", List.of());
        assertThrows(IllegalArgumentException.class,
                () -> Config.createPermissionsRuleInConfig(rule));
    }

    @Test
    void mcpServers_upsertGetRemove() {
        // Upsert a new server
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("name", "weather");
        server.put("url", "http://localhost:8080");
        Config.McpUpsertResult r1 = Config.upsertMcpServerInConfig(server);
        assertTrue(r1.created());

        // Get it back
        Map<String, Object> got = Config.getMcpServerConfig("weather");
        assertEquals("http://localhost:8080", got.get("url"));

        // Upsert same name → update, not create
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("name", "weather");
        update.put("url", "http://localhost:9999");
        Config.McpUpsertResult r2 = Config.upsertMcpServerInConfig(update);
        assertFalse(r2.created());
        assertEquals("http://localhost:9999",
                Config.getMcpServerConfig("weather").get("url"));

        // List
        assertEquals(1, Config.getMcpServers().size());

        // Remove
        Map<String, Object> removed = Config.removeMcpServerInConfig("weather");
        assertEquals("weather", removed.get("name"));
        assertTrue(Config.getMcpServers().isEmpty());
    }

    @Test
    void mcpServer_removeUnknown_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> Config.removeMcpServerInConfig("does-not-exist"));
    }

    @Test
    void mcpServer_setEnabledTogglesFlag() {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("name", "fs");
        server.put("url", "http://localhost:1");
        server.put("enabled", true);
        Config.upsertMcpServerInConfig(server);

        Config.setMcpServerEnabledInConfig("fs", false);
        assertEquals(false, Config.getMcpServerConfig("fs").get("enabled"));

        Config.setMcpServerEnabledInConfig("fs", true);
        assertEquals(true, Config.getMcpServerConfig("fs").get("enabled"));
    }

    @Test
    void heartbeatUpdate_persistsKnownKeys() {
        // update_heartbeat_in_config only persists every/target/active_hours (per Python).
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("every", "5m");
        payload.put("target", "backend");
        payload.put("active_hours", "09-18");
        payload.put("status", "ignored"); // not a recognized key → dropped
        Config.updateHeartbeatInConfig(payload);

        Map<String, Object> cfg = Config.getConfig();
        @SuppressWarnings("unchecked")
        Map<String, Object> hb = (Map<String, Object>) cfg.get("heartbeat");
        assertNotNull(hb);
        assertEquals("5m", hb.get("every"));
        assertEquals("backend", hb.get("target"));
        assertEquals("09-18", hb.get("active_hours"));
        assertNull(hb.get("status"));
    }

    @Test
    void preferredLanguageUpdate_persists() {
        Config.updatePreferredLanguageInConfig("en");
        Map<String, Object> raw = Config.getConfigRaw();
        assertEquals("en", raw.get("preferred_language"));
    }

    @Test
    void getModelConfig_indexSelectsOriginalListPosition_notSubsetPosition() {
        // Regression for the index-selection bug: Python tracks (original_list_index, entry)
        // so `index` refers to position in the ORIGINAL defaults list, not the filtered matches.
        // Setup: defaults = [A(model=X), B(model=Y), C(model=X)] — X matches at positions 0 and 2.
        Map<String, Object> data = new LinkedHashMap<>();
        Map<String, Object> models = new LinkedHashMap<>();
        List<Map<String, Object>> defaults = new java.util.ArrayList<>();

        defaults.add(modelDefaultsEntry("X", "alpha", false));   // position 0 — matches "X"
        defaults.add(modelDefaultsEntry("Y", "bravo", false));   // position 1 — does NOT match
        defaults.add(modelDefaultsEntry("X", "charlie", true));  // position 2 — matches "X"

        models.put("defaults", defaults);
        data.put("models", models);
        Config.setConfig(data);

        // index=2 must return the entry at ORIGINAL position 2 (charlie), not the 2nd match
        // (which doesn't exist in a 2-element subset → would return null before the fix).
        Map<String, Object> byIndex2 = Config.getModelConfig("X", 2);
        assertNotNull(byIndex2, "index=2 should find the entry at original-list position 2");
        assertEquals("charlie", byIndex2.get("alias"));

        // index=1 should return null — position 1 in the original list is model Y, not X.
        // Before the fix, Java returned the 2nd match (charlie) for index=1 — wrong.
        assertNull(Config.getModelConfig("X", 1),
                "index=1 should return null (position 1 is model Y, not a match)");

        // index=0 returns the first match (alpha).
        Map<String, Object> byIndex0 = Config.getModelConfig("X", 0);
        assertNotNull(byIndex0);
        assertEquals("alpha", byIndex0.get("alias"));

        // No index → returns the is_default=True entry (charlie).
        Map<String, Object> byDefault = Config.getModelConfig("X", null);
        assertNotNull(byDefault);
        assertEquals("charlie", byDefault.get("alias"));
    }

    @Test
    void migrateConfigFromTemplate_nullTemplatePath_doesNotThrow() {
        // Regression for the JAR-mode NPE: classpathResourcePath returns null when the resource
        // is inside a JAR, and Files.exists(null) threw NPE. The fix null-checks templatePath.
        Path userConfig = Paths.getConfigDir().resolve("config.yaml");
        // Should return false (no migration), NOT throw NPE.
        boolean migrated = Config.migrateConfigFromTemplate(null, userConfig);
        assertFalse(migrated, "null templatePath should return false, not throw NPE");
    }

    private static Map<String, Object> modelDefaultsEntry(String modelName, String alias,
            boolean isDefault) {
        Map<String, Object> entry = new LinkedHashMap<>();
        Map<String, Object> mcc = new LinkedHashMap<>();
        mcc.put("model_name", modelName);
        entry.put("model_client_config", mcc);
        entry.put("alias", alias);
        entry.put("is_default", isDefault);
        return entry;
    }
}
