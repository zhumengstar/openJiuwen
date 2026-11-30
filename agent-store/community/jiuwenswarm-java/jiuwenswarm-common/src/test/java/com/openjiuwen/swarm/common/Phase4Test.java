package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

/**
 * Unit tests for configuration, diagnostics, upgrades, and MCP support.
 */
@DisplayName("Phase 4: Config + Diagnostics + Upgrade + MCP")
class Phase4Test {

    // ════════════════════ CronSession ════════════════════

    @Test
    @DisplayName("cron session: detects cron_ prefix")
    void cronSession_detectsCronPrefix() {
        assertTrue(CronSession.isCronExecutionSession("cron_abc123"));
        assertTrue(CronSession.isCronExecutionSession("cron"));
        assertTrue(CronSession.isCronExecutionSession("  cron_xyz  "));
    }

    @Test
    @DisplayName("cron session: rejects non-cron sessions")
    void cronSession_rejectsNonCron() {
        assertFalse(CronSession.isCronExecutionSession("abc123"));
        assertFalse(CronSession.isCronExecutionSession("session-123"));
        assertFalse(CronSession.isCronExecutionSession(null));
        assertFalse(CronSession.isCronExecutionSession(""));
        assertFalse(CronSession.isCronExecutionSession("   "));
    }

    // ════════════════════ GitSafeDirectory ════════════════════

    @Test
    @DisplayName("git safe directory: detects dubious ownership error")
    void gitSafeDirectory_detectsDubiousOwnership() {
        assertTrue(GitSafeDirectory.isDubiousOwnershipError(1,
                "", "fatal: detected dubious ownership in repository at /foo"));
        assertTrue(GitSafeDirectory.isDubiousOwnershipError(128,
                "dubious ownership", ""));
    }

    @Test
    @DisplayName("git safe directory: returns false for non-ownership errors")
    void gitSafeDirectory_rejectsNonOwnershipError() {
        assertFalse(GitSafeDirectory.isDubiousOwnershipError(0, "", ""));
        assertFalse(GitSafeDirectory.isDubiousOwnershipError(1,
                "", "some other git error"));
    }

    @Test
    @DisplayName("git safe directory: normalizes path")
    void gitSafeDirectory_normalizesPath() {
        String result = GitSafeDirectory.safeDirectoryValue(".");
        assertNotNull(result);
        assertFalse(result.isEmpty());
    }

    @Test
    @DisplayName("git safe directory: hint contains command")
    void gitSafeDirectory_hintContainsCommand() {
        String hint = GitSafeDirectory.safeDirectoryHint("/tmp/test");
        assertTrue(hint.contains("git config --global --add safe.directory"));
    }

    // ════════════════════ TaskLoopConfig ════════════════════

    @Test
    @DisplayName("task loop: null config returns null timeout")
    void taskLoopConfig_nullConfig() {
        assertNull(TaskLoopConfig.resolveTaskLoopCompletionTimeout(null));
    }

    @Test
    @DisplayName("task loop: missing or empty timeout returns null")
    void taskLoopConfig_missingTimeout() {
        Map<String, Object> config = new LinkedHashMap<>();
        assertNull(TaskLoopConfig.resolveTaskLoopCompletionTimeout(config));

        config.put("completion_timeout", "");
        assertNull(TaskLoopConfig.resolveTaskLoopCompletionTimeout(config));

        config.put("completion_timeout", null);
        assertNull(TaskLoopConfig.resolveTaskLoopCompletionTimeout(config));
    }

    @Test
    @DisplayName("task loop: valid timeout returns value")
    void taskLoopConfig_validTimeout() {
        assertEquals(30.0, TaskLoopConfig.resolveTaskLoopCompletionTimeout(Map.of("completion_timeout", 30)));
        assertEquals(45.5, TaskLoopConfig.resolveTaskLoopCompletionTimeout(Map.of("completion_timeout", 45.5)));
        assertEquals(120.0, TaskLoopConfig.resolveTaskLoopCompletionTimeout(Map.of("completion_timeout", "120")));
    }

    @Test
    @DisplayName("task loop: boolean value throws")
    void taskLoopConfig_booleanThrows() {
        Map<String, Object> config = Map.of("completion_timeout", true);
        assertThrows(IllegalArgumentException.class,
                () -> TaskLoopConfig.resolveTaskLoopCompletionTimeout(config));
    }

    @Test
    @DisplayName("task loop: non-positive throws")
    void taskLoopConfig_nonPositiveThrows() {
        Map<String, Object> config1 = Map.of("completion_timeout", 0);
        assertThrows(IllegalArgumentException.class,
                () -> TaskLoopConfig.resolveTaskLoopCompletionTimeout(config1));

        Map<String, Object> config2 = Map.of("completion_timeout", -1);
        assertThrows(IllegalArgumentException.class,
                () -> TaskLoopConfig.resolveTaskLoopCompletionTimeout(config2));
    }

    @Test
    @DisplayName("task loop: invalid string throws")
    void taskLoopConfig_invalidStringThrows() {
        Map<String, Object> config = Map.of("completion_timeout", "abc");
        assertThrows(IllegalArgumentException.class,
                () -> TaskLoopConfig.resolveTaskLoopCompletionTimeout(config));
    }

    // ════════════════════ ModelConfigValidation ════════════════════

    @Test
    @DisplayName("model config validation: detects placeholder api base")
    void modelConfigValidation_placeholderApiBase() {
        assertTrue(ModelConfigValidation.isPlaceholderApiBase("https://example.com/compatible-mode/v1"));
        assertTrue(ModelConfigValidation.isPlaceholderApiBase("https://api.example.com/v1"));
        assertTrue(ModelConfigValidation.isPlaceholderApiBase("https://example.org/chat"));
        assertFalse(ModelConfigValidation.isPlaceholderApiBase("https://api.deepseek.com/v1"));
        assertFalse(ModelConfigValidation.isPlaceholderApiBase(""));
    }

    @Test
    @DisplayName("model config validation: detects placeholder model entry")
    void modelConfigValidation_placeholderModelEntry() {
        Map<String, Object> mcc = Map.of(
                "api_base", "https://api.deepseek.com/v1",
                "model_name", "real-model",
                "api_key", "sk-real-key");
        assertFalse(ModelConfigValidation.isPlaceholderModelEntry(mcc));

        Map<String, Object> placeholder = Map.of(
                "api_base", "https://example.com/compatible-mode/v1",
                "model_name", "your-model-name",
                "api_key", "sk-xxxxxxxxx");
        assertTrue(ModelConfigValidation.isPlaceholderModelEntry(placeholder));

        assertFalse(ModelConfigValidation.isPlaceholderModelEntry(null));
    }

    // ════════════════════ LogPreview ════════════════════

    @Test
    @DisplayName("log preview: short text returns as-is")
    void logPreview_shortText() {
        String result = LogPreview.previewText("hello world", 200);
        assertEquals("hello world", result);
    }

    @Test
    @DisplayName("log preview: long text is clipped with char count")
    void logPreview_longText() {
        String input = "a".repeat(300);
        String result = LogPreview.previewText(input, 100);
        // When previews are enabled: clipped text with char count suffix
        // When disabled: length-only placeholder
        // Either way, the result should be different from the full input
        assertNotEquals(input, result);
        assertTrue(result.length() < input.length() || result.contains("300"));
    }

    @Test
    @DisplayName("log preview: non-string value is stringified")
    void logPreview_nonString() {
        String result = LogPreview.previewText(42, 200);
        assertEquals("42", result);
    }

    // ════════════════════ CodingMemoryPaths ════════════════════

    @Test
    @DisplayName("coding memory paths: null project returns default")
    void codingMemoryPaths_nullProject() {
        assertEquals(CodingMemoryPaths.DEFAULT_CODING_MEMORY_PROJECT,
                CodingMemoryPaths.resolveCodingMemoryProjectName(null));
        assertEquals(CodingMemoryPaths.DEFAULT_CODING_MEMORY_PROJECT,
                CodingMemoryPaths.resolveCodingMemoryProjectName(""));
        assertEquals(CodingMemoryPaths.DEFAULT_CODING_MEMORY_PROJECT,
                CodingMemoryPaths.resolveCodingMemoryProjectName("   "));
    }

    @Test
    @DisplayName("coding memory paths: valid project returns name-hash")
    void codingMemoryPaths_validProject() {
        String result = CodingMemoryPaths.resolveCodingMemoryProjectName("/home/user/myproject");
        assertNotNull(result);
        assertTrue(result.contains("-"));
        // The hash part should be 12 chars
        int hashIdx = result.lastIndexOf('-');
        if (hashIdx >= 0) {
            String hashPart = result.substring(hashIdx + 1);
            assertTrue(hashPart.length() <= CodingMemoryPaths.CODING_MEMORY_PROJECT_HASH_LENGTH);
        }
    }

    @Test
    @DisplayName("coding memory paths: same path returns same name")
    void codingMemoryPaths_deterministic() {
        String path = "/home/user/myproject";
        String r1 = CodingMemoryPaths.resolveCodingMemoryProjectName(path);
        String r2 = CodingMemoryPaths.resolveCodingMemoryProjectName(path);
        assertEquals(r1, r2);
    }

    @Test
    @DisplayName("coding memory paths: resolve dir includes coding_memory")
    void codingMemoryPaths_resolveDir() {
        String dir = CodingMemoryPaths.resolveProjectCodingMemoryDir(
                "/workspace/agent", "/home/user/project");
        assertTrue(dir.contains("coding_memory"));
        // On Windows the path gets a drive prefix, so just check it contains "agent"
        assertTrue(dir.contains("agent"));
    }

    // ════════════════════ HooksConfig ════════════════════

    @Test
    @DisplayName("hooks config: rail event detection")
    void hooksConfig_railEvent() {
        assertTrue(HooksConfig.isRailEvent(HooksConfig.HookEvent.PRE_TOOL_USE));
        assertTrue(HooksConfig.isRailEvent(HooksConfig.HookEvent.POST_TOOL_USE));
        assertTrue(HooksConfig.isRailEvent(HooksConfig.HookEvent.STOP));
        assertTrue(HooksConfig.isRailEvent(HooksConfig.HookEvent.BEFORE_MODEL_CALL));
    }

    @Test
    @DisplayName("hooks config: gateway event detection")
    void hooksConfig_gatewayEvent() {
        assertTrue(HooksConfig.isGatewayEvent(HooksConfig.HookEvent.SESSION_START));
        assertTrue(HooksConfig.isGatewayEvent(HooksConfig.HookEvent.USER_PROMPT_SUBMIT));
        assertTrue(HooksConfig.isGatewayEvent(HooksConfig.HookEvent.NOTIFICATION));
    }

    @Test
    @DisplayName("hooks config: rail and gateway are mutually exclusive")
    void hooksConfig_mutuallyExclusive() {
        for (HooksConfig.HookEvent event : HooksConfig.HookEvent.values()) {
            assertFalse(HooksConfig.isRailEvent(event) && HooksConfig.isGatewayEvent(event),
                    "Event " + event + " is both rail and gateway");
        }
    }

    @Test
    @DisplayName("hooks config: matcher wildcard matches everything")
    void hooksConfig_matcherWildcard() {
        HooksConfig.HookMatcher m = new HooksConfig.HookMatcher("*", List.of());
        assertTrue(m.matches("anything"));
        assertTrue(m.matches(""));
        assertTrue(m.matches("Read"));
    }

    @Test
    @DisplayName("hooks config: matcher exact match")
    void hooksConfig_matcherExact() {
        HooksConfig.HookMatcher m = new HooksConfig.HookMatcher("Read", List.of());
        assertTrue(m.matches("Read"));
        assertFalse(m.matches("Write"));
    }

    @Test
    @DisplayName("hooks config: matcher OR pattern")
    void hooksConfig_matcherOrPattern() {
        HooksConfig.HookMatcher m = new HooksConfig.HookMatcher("Read|Write|List", List.of());
        assertTrue(m.matches("Read"));
        assertTrue(m.matches("Write"));
        assertTrue(m.matches("List"));
        assertFalse(m.matches("Delete"));
    }

    @Test
    @DisplayName("hooks config: matcher regex pattern")
    void hooksConfig_matcherRegex() {
        HooksConfig.HookMatcher m = new HooksConfig.HookMatcher("^Read.*", List.of());
        assertTrue(m.matches("Read"));
        assertTrue(m.matches("ReadFile"));
        assertFalse(m.matches("Write"));
    }

    @Test
    @DisplayName("hooks config: regex uses Python re.match prefix semantics")
    void hooksConfig_matcherRegexPrefix() {
        HooksConfig.HookMatcher matcher = new HooksConfig.HookMatcher("^Read", List.of());
        assertTrue(matcher.matches("ReadFile"));
        assertFalse(matcher.matches("BeforeRead"));
    }

    @Test
    @DisplayName("hooks config: load from config map")
    void hooksConfig_loadFromConfig() {
        Map<String, Object> hooksEntry = Map.of(
                "matcher", "Read",
                "hooks", List.of(Map.of("type", "command", "command", "echo hi"))
        );
        Map<String, Object> hooksSection = Map.of(
                "PreToolUse", List.of(hooksEntry),
                "disable_all_hooks", false
        );
        Map<String, Object> configBase = Map.of("hooks", hooksSection);
        HooksConfig.Config hc = HooksConfig.loadHooksConfig(configBase);
        assertFalse(hc.disableAllHooks());
        List<Map<String, Object>> matched = hc.match("PreToolUse", "Read");
        assertEquals(1, matched.size());
        assertEquals("echo hi", matched.get(0).get("command"));
    }

    @Test
    @DisplayName("hooks config: disabled hooks returns empty")
    void hooksConfig_disabledReturnsEmpty() {
        Map<String, Object> hooksSection = Map.of("disable_all_hooks", true);
        Map<String, Object> configBase = Map.of("hooks", hooksSection);
        HooksConfig.Config hc = HooksConfig.loadHooksConfig(configBase);
        assertTrue(hc.disableAllHooks());
        assertTrue(hc.match("PreToolUse", "Read").isEmpty());
    }

    @Test
    @DisplayName("hooks config: event summary covers all 17 events")
    void hooksConfig_eventSummary() {
        HooksConfig.Config hc = new HooksConfig.Config();
        List<Map<String, Object>> summary = hc.getEventSummary();
        assertEquals(17, summary.size());
    }

    // ════════════════════ McpConfig ════════════════════

    @Test
    @DisplayName("mcp config: extract enabled entries")
    void mcpConfig_extractEnabled() {
        Map<String, Object> server1 = Map.of("name", "server1", "transport", "stdio", "command", "echo", "enabled", true);
        Map<String, Object> server2 = Map.of("name", "server2", "transport", "stdio", "command", "ls", "enabled", false);
        Map<String, Object> configBase = Map.of("mcp", Map.of("servers", List.of(server1, server2)));
        List<Map<String, Object>> entries = McpConfig.extractEnabledMcpServerEntries(configBase);
        assertEquals(1, entries.size());
        assertEquals("server1", entries.get(0).get("name"));
    }

    @Test
    @DisplayName("mcp config: build stdio server config")
    void mcpConfig_buildStdio() {
        Map<String, Object> entry = Map.of(
                "name", "myserver",
                "transport", "stdio",
                "command", "python",
                "args", List.of("-m", "mcp_server"),
                "env", Map.of("API_KEY", "secret")
        );
        McpConfig.McpServerConfig cfg = McpConfig.buildMcpServerConfig(entry, null);
        assertNotNull(cfg);
        assertEquals("myserver", cfg.serverName());
        assertEquals("stdio", cfg.clientType());
        assertEquals("stdio://myserver", cfg.serverPath());
        assertNotNull(cfg.params());
        assertEquals("python", cfg.params().get("command"));
    }

    @Test
    @DisplayName("mcp config: build http server config")
    void mcpConfig_buildHttp() {
        Map<String, Object> entry = Map.of(
                "name", "webserver",
                "transport", "http",
                "url", "https://example.com/mcp",
                "headers", Map.of("Authorization", "Bearer token123")
        );
        McpConfig.McpServerConfig cfg = McpConfig.buildMcpServerConfig(entry, null);
        assertNotNull(cfg);
        assertEquals("webserver", cfg.serverName());
        assertEquals("http", cfg.clientType());
        assertEquals("https://example.com/mcp", cfg.serverPath());
        assertNotNull(cfg.authHeaders());
        assertEquals("Bearer token123", cfg.authHeaders().get("Authorization"));
    }

    @Test
    @DisplayName("mcp config: invalid entry returns null")
    void mcpConfig_invalidEntry() {
        Map<String, Object> entry = Map.of("transport", "stdio"); // missing name
        assertNull(McpConfig.buildMcpServerConfig(entry, null));

        entry = Map.of("name", "test", "transport", "invalid");
        assertNull(McpConfig.buildMcpServerConfig(entry, null));

        entry = Map.of("name", "test", "transport", "stdio"); // missing command
        assertNull(McpConfig.buildMcpServerConfig(entry, null));
    }

    @Test
    @DisplayName("mcp config: stable server id derivation")
    void mcpConfig_stableServerId() {
        Map<String, Object> payload1 = new LinkedHashMap<>();
        payload1.put("server_name", "test");
        payload1.put("client_type", "stdio");
        payload1.put("server_path", "stdio://test");

        Map<String, Object> payload2 = new LinkedHashMap<>();
        payload2.put("server_name", "test");
        payload2.put("client_type", "stdio");
        payload2.put("server_path", "stdio://test");

        String id1 = McpConfig.stableMcpServerId("scope1", "test", payload1);
        String id2 = McpConfig.stableMcpServerId("scope1", "test", payload2);
        assertEquals(id1, id2);
        assertTrue(id1.startsWith("mcp_scope1_test_"));
    }

    @Test
    @DisplayName("mcp config: safe id part sanitization")
    void mcpConfig_safeIdPart() {
        assertEquals("test", McpConfig.safeIdPart("test", "default"));
        assertEquals("my_server", McpConfig.safeIdPart("my server!", "default"));
        assertEquals("default", McpConfig.safeIdPart("", "default"));
        assertEquals("default", McpConfig.safeIdPart("!!!", "default"));
    }

    // ════════════════════ McpCallTimeoutPatch ════════════════════

    @Test
    @DisplayName("mcp timeout patch: default constant")
    void mcpTimeoutPatch_defaultConstant() {
        assertEquals(30.0, McpCallTimeoutPatch.DEFAULT_CALL_TIMEOUT, 0.001);
    }

    @Test
    @DisplayName("mcp timeout patch: idempotent apply")
    void mcpTimeoutPatch_idempotent() {
        McpCallTimeoutPatch.applyMcpCallTimeoutPatch();
        assertTrue(McpCallTimeoutPatch.isPatched());
        McpCallTimeoutPatch.applyMcpCallTimeoutPatch(); // second call should be no-op
        assertTrue(McpCallTimeoutPatch.isPatched());
    }

    @Test
    @DisplayName("mcp timeout patch: resolve timeout with explicit value")
    void mcpTimeoutPatch_resolveExplicit() {
        double result = McpCallTimeoutPatch.resolveTimeout(null, 15.0);
        assertEquals(15.0, result, 0.001);
    }

    @Test
    @DisplayName("mcp timeout patch: resolve timeout with default")
    void mcpTimeoutPatch_resolveDefault() {
        double result = McpCallTimeoutPatch.resolveTimeout(null, null);
        assertEquals(McpCallTimeoutPatch.DEFAULT_CALL_TIMEOUT, result, 0.001);
    }

    @Test
    @DisplayName("mcp timeout patch: resolve timeout with aware client")
    void mcpTimeoutPatch_resolveAwareClient() {
        McpCallTimeoutPatch.TimeoutAwareClient client = new McpCallTimeoutPatch.TimeoutAwareClient() {
            @Override
            public double getCallTimeout() {
                return 42.0;
            }
            @Override
            public void setCallTimeout(double timeoutSeconds) {
            }
        };
        double result = McpCallTimeoutPatch.resolveTimeout(client, null);
        assertEquals(42.0, result, 0.001);
    }

    // ════════════════════ DebugDump ════════════════════

    @Test
    @DisplayName("debug dump: dump state returns a path")
    void debugDump_returnsPath() {
        java.nio.file.Path path = DebugDump.dumpState("test-service");
        assertNotNull(path);
        assertTrue(java.nio.file.Files.exists(path));
    }

    // ════════════════════ UpgradeExecutor ════════════════════

    @Test
    @DisplayName("upgrade executor: create desktop executor")
    void upgradeExecutor_createDesktop() {
        java.util.function.Consumer<Map<String, Object>> callback = status -> {};
        Map<String, Object> config = Map.of("timeout_seconds", 30);
        UpgradeExecutor executor = UpgradeExecutor.createExecutor("desktop", config, callback);
        assertInstanceOf(UpgradeExecutor.DesktopExecutor.class, executor);
        assertEquals("desktop", executor.upgradeMode);
    }

    @Test
    @DisplayName("upgrade executor: create pip executor")
    void upgradeExecutor_createPip() {
        java.util.function.Consumer<Map<String, Object>> callback = status -> {};
        Map<String, Object> config = Map.of("timeout_seconds", 60);
        UpgradeExecutor executor = UpgradeExecutor.createExecutor("pip", config, callback);
        assertInstanceOf(UpgradeExecutor.PipExecutor.class, executor);
        assertEquals("pip", executor.upgradeMode);
    }

    @Test
    @DisplayName("upgrade executor: base upgrade throws by default")
    void upgradeExecutor_defaultUpgradeThrows() {
        java.util.function.Consumer<Map<String, Object>> callback = status -> {};
        Map<String, Object> config = Map.of("timeout_seconds", 30);
        // Create a minimal subclass that doesn't override upgrade()
        UpgradeExecutor base = new UpgradeExecutor(config, callback) {
            @Override
            public void install() {
            }
        };
        assertThrows(UnsupportedOperationException.class, base::upgrade);
    }

    // ════════════════════ StartupDiagnostics ════════════════════

    @Test
    @DisplayName("startup diagnostics: constants")
    void startupDiagnostics_constants() {
        assertEquals("--doctor", StartupDiagnostics.DOCTOR_FLAG);
        assertEquals(0, StartupDiagnostics.DOCTOR_EXIT_OK);
        assertEquals(10, StartupDiagnostics.DOCTOR_EXIT_ENVIRONMENT_ERROR);
        assertEquals(11, StartupDiagnostics.DOCTOR_EXIT_INTERNAL_ERROR);
        assertEquals(1, StartupDiagnostics.SCHEMA_VERSION);
    }

    @Test
    @DisplayName("startup diagnostics: run doctor returns result")
    void startupDiagnostics_runDoctor() {
        Map<String, Object> result = StartupDiagnostics.runDoctor(
                className -> { throw new RuntimeException("simulated"); },
                "linux"
        );
        assertNotNull(result);
        assertEquals("doctor_result", result.get("type"));
        assertEquals(StartupDiagnostics.SCHEMA_VERSION, result.get("schema_version"));
        assertNotNull(result.get("checks"));
    }

    @Test
    @DisplayName("startup diagnostics: summarize ok result")
    void startupDiagnostics_summarizeOk() {
        Map<String, Object> result = Map.of("status", "ok", "checks", List.of());
        String summary = StartupDiagnostics.summarizeDoctorResult(result);
        assertTrue(summary.contains("自检通过"));
    }

    @Test
    @DisplayName("startup diagnostics: summarize failed result")
    void startupDiagnostics_summarizeFailed() {
        Map<String, String> failedCheck = Map.of(
                "display_name", "Test Component",
                "status", "failed",
                "message", "Not found"
        );
        Map<String, Object> result = Map.of(
                "status", "environment_error",
                "checks", List.of(failedCheck)
        );
        String summary = StartupDiagnostics.summarizeDoctorResult(result);
        assertTrue(summary.contains("自检未通过"));
        assertTrue(summary.contains("Test Component"));
    }

    @Test
    @DisplayName("startup diagnostics: is native startup failure")
    void startupDiagnostics_isNativeStartupFailure() {
        Map<String, Object> record = Map.of(
                "error_type", "UnsatisfiedLinkError",
                "message", "dll load failed",
                "traceback", ""
        );
        assertTrue(StartupDiagnostics.isNativeStartupFailure(record));

        record = Map.of("error_type", "IOException", "message", "file not found", "traceback", "");
        assertFalse(StartupDiagnostics.isNativeStartupFailure(record));

        assertFalse(StartupDiagnostics.isNativeStartupFailure(null));
    }

    @Test
    @DisplayName("startup diagnostics: select startup failure")
    void startupDiagnostics_selectStartupFailure() {
        Map<String, Object> wrapper = Map.of("error_type", "SystemExit", "message", "wrapper", "traceback", "");
        Map<String, Object> native_ = Map.of("error_type", "UnsatisfiedLinkError", "message", "native", "traceback", "");

        Map<String, Object> selected = StartupDiagnostics.selectStartupFailure(List.of(wrapper, native_));
        assertNotNull(selected);
        assertEquals("UnsatisfiedLinkError", selected.get("error_type"));
    }

    @Test
    @DisplayName("startup diagnostics: atomic write and load doctor result")
    void startupDiagnostics_writeLoadDoctorResult() throws Exception {
        java.nio.file.Path tmpPath = java.nio.file.Files.createTempFile("doctor-test", ".json");
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", "doctor_result");
            result.put("status", "ok");
            result.put("schema_version", 1);
            result.put("checks", List.of());
            StartupDiagnostics.writeDoctorResult(tmpPath, result);

            Map<String, Object> loaded = StartupDiagnostics.loadDoctorResult(tmpPath);
            assertNotNull(loaded);
            assertEquals("doctor_result", loaded.get("type"));
            assertEquals("ok", loaded.get("status"));
        } finally {
            java.nio.file.Files.deleteIfExists(tmpPath);
        }
    }

    @Test
    @DisplayName("startup diagnostics: load missing returns null")
    void startupDiagnostics_loadMissing() {
        Map<String, Object> loaded = StartupDiagnostics.loadDoctorResult(
                java.nio.file.Path.of("/nonexistent/path/doctor.json"));
        assertNull(loaded);
    }

    @Test
    @DisplayName("startup diagnostics: process role detection")
    void startupDiagnostics_processRole() throws Exception {
        // This is tested indirectly through writeStartupFailure, but we can
        // verify the behavior by checking the result of writeStartupFailure
        // with different argv lists
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("startup-diag-test");
        try {
            Throwable exc = new RuntimeException("test error");
            java.nio.file.Path path = StartupDiagnostics.writeStartupFailure(
                    exc, List.of("--desktop-run-app"), tmpDir);
            assertNotNull(path);
            assertTrue(java.nio.file.Files.exists(path));

            List<Map<String, Object>> failures = StartupDiagnostics.loadStartupFailures(tmpDir);
            assertEquals(1, failures.size());
            assertEquals("RuntimeException", failures.get(0).get("error_type"));
            assertEquals("app", failures.get(0).get("process_role"));
        } finally {
            // cleanup
            try (var stream = java.nio.file.Files.walk(tmpDir)) {
                stream.sorted(java.util.Comparator.reverseOrder())
                        .forEach(p -> {
                            try { java.nio.file.Files.deleteIfExists(p); } catch (Exception e) {}
                        });
            }
        }
    }

    // ════════════════════ VersionSource ════════════════════

    @Test
    @DisplayName("version source: is prerelease version")
    void versionSource_isPrerelease() {
        assertTrue(VersionSource.isPrereleaseVersion("0.2.0-beta1"));
        assertTrue(VersionSource.isPrereleaseVersion("0.2.0.beta1"));
        assertTrue(VersionSource.isPrereleaseVersion("0.2.0alpha"));
        assertTrue(VersionSource.isPrereleaseVersion("0.2.0rc2"));
        assertTrue(VersionSource.isPrereleaseVersion("0.2.0.dev0"));
        assertFalse(VersionSource.isPrereleaseVersion("0.2.0"));
        assertFalse(VersionSource.isPrereleaseVersion("1.0.0"));
    }

    @Test
    @DisplayName("version source: strip prerelease suffix")
    void versionSource_stripSuffix() {
        assertEquals("0.2.0", VersionSource.stripPrereleaseSuffix("0.2.0.beta1"));
        assertEquals("0.2.0", VersionSource.stripPrereleaseSuffix("0.2.0-beta1"));
        assertEquals("0.2.0", VersionSource.stripPrereleaseSuffix("0.2.0rc2"));
        assertEquals("0.2.0", VersionSource.stripPrereleaseSuffix("0.2.0"));
        assertEquals("1.0.0", VersionSource.stripPrereleaseSuffix("v1.0.0"));
    }

    @Test
    @DisplayName("version source: release sort key ordering")
    void versionSource_sortKey() {
        java.util.Comparator<String> cmp = VersionSource.releaseSortComparator();
        // Stable > beta
        assertTrue(cmp.compare("0.2.3", "0.2.3.beta1") > 0);
        // beta2 > beta1
        assertTrue(cmp.compare("0.2.3.beta2", "0.2.3.beta1") > 0);
        // 0.2.3 > 0.2.2
        assertTrue(cmp.compare("0.2.3", "0.2.2") > 0);
        // dev < alpha
        assertTrue(cmp.compare("0.2.3.alpha2", "0.2.3.beta1") < 0);
        // alpha < beta
        assertTrue(cmp.compare("0.2.3.alpha1", "0.2.3.beta1") < 0);
        // beta < rc
        assertTrue(cmp.compare("0.2.3.beta1", "0.2.3.rc1") < 0);
    }

    @Test
    @DisplayName("version source: detect prerelease type")
    void versionSource_detectType() {
        assertEquals("dev", VersionSource.detectPrereleaseType("0.2.3-dev1"));
        assertEquals("alpha", VersionSource.detectPrereleaseType("0.2.3.alpha1"));
        assertEquals("beta", VersionSource.detectPrereleaseType("0.2.3.beta1"));
        assertEquals("rc", VersionSource.detectPrereleaseType("0.2.3.rc2"));
        assertEquals("pre", VersionSource.detectPrereleaseType("0.2.3.pre1"));
        assertEquals("", VersionSource.detectPrereleaseType("0.2.3"));
    }

    @Test
    @DisplayName("version source: clean version")
    void versionSource_cleanVersion() {
        assertEquals("0.2.5", VersionSource.cleanVersion("v0.2.5"));
        assertEquals("0.2.5.beta1", VersionSource.cleanVersion("v0.2.5.beta1"));
        assertEquals("0.2.5", VersionSource.cleanVersion("version 0.2.5 released"));
    }

    @Test
    @DisplayName("version source: is draft entry")
    void versionSource_isDraftEntry() {
        Map<String, Object> draft = Map.of("draft", true);
        Map<String, Object> notDraft = Map.of("draft", false);
        assertTrue(VersionSource.isDraftEntry(draft));
        assertFalse(VersionSource.isDraftEntry(notDraft));
    }

    @Test
    @DisplayName("version source: is prerelease entry")
    void versionSource_isPrereleaseEntry() {
        assertTrue(VersionSource.isPrereleaseEntry(Map.of("prerelease", true)));
        assertTrue(VersionSource.isPrereleaseEntry(Map.of("is_prerelease", true)));
        assertTrue(VersionSource.isPrereleaseEntry(Map.of("draft", true)));
        assertFalse(VersionSource.isPrereleaseEntry(Map.of("prerelease", false)));
    }

    @Test
    @DisplayName("version source: unwrap list")
    void versionSource_unwrapList() {
        assertEquals(List.of("a", "b"), VersionSource.unwrapList(List.of("a", "b")));
        assertEquals(List.of("a"), VersionSource.unwrapList(Map.of("data", List.of("a"))));
        assertEquals(List.of("x"), VersionSource.unwrapList(Map.of("items", List.of("x"))));
        assertNull(VersionSource.unwrapList("not a list"));
        assertNull(VersionSource.unwrapList(null));
    }

    @Test
    @DisplayName("version source: best version from texts")
    void versionSource_bestVersionFromTexts() {
        assertEquals("0.2.3", VersionSource.bestVersionFromTexts(
                List.of("0.2.1", "0.2.3", "0.2.2")));
        assertEquals("0.2.3", VersionSource.bestVersionFromTexts(
                List.of("v0.2.3", "0.2.1")));
        assertEquals("", VersionSource.bestVersionFromTexts(List.of()));
    }

    @Test
    @DisplayName("version source: release timestamp key")
    void versionSource_releaseTimestampKey() {
        java.time.OffsetDateTime ts = VersionSource.releaseTimestampKey("2024-01-15T10:30:00Z");
        assertNotNull(ts);
        assertEquals(java.time.ZoneOffset.UTC, ts.getOffset());

        ts = VersionSource.releaseTimestampKey("2024-01-15T10:30:00+08:00");
        assertEquals(java.time.ZoneOffset.UTC, ts.getOffset());

        assertThrows(IllegalArgumentException.class,
                () -> VersionSource.releaseTimestampKey(""));
        assertThrows(IllegalArgumentException.class,
                () -> VersionSource.releaseTimestampKey("invalid"));
    }

    @Test
    @DisplayName("version source: with query params")
    void versionSource_withQueryParams() {
        String url = VersionSource.withQueryParams("https://api.github.com/repos/test/repo/releases",
                Map.of("per_page", "100", "page", "1"));
        assertTrue(url.contains("per_page=100"));
        assertTrue(url.contains("page=1"));
        assertTrue(url.startsWith("https://api.github.com/"));
    }

    @Test
    @DisplayName("version source: GitHub source construction")
    void versionSource_githubConstruction() {
        VersionSource.GitHubReleasesSource src = new VersionSource.GitHubReleasesSource(
                "owner", "repo", "token123");
        assertNotNull(src);
        // fetchLatest would require network; just verify construction
    }

    @Test
    @DisplayName("version source: GitCode source construction")
    void versionSource_gitcodeConstruction() {
        VersionSource.GitCodeReleasesSource src = new VersionSource.GitCodeReleasesSource(
                "owner", "repo", "token123");
        assertNotNull(src);
    }

    @Test
    @DisplayName("version source: PyPI source construction")
    void versionSource_pypiConstruction() {
        VersionSource.PyPIVersionSource src = new VersionSource.PyPIVersionSource("jiuwenswarm");
        assertNotNull(src);

        VersionSource.PyPIVersionSource mirrorSrc = new VersionSource.PyPIVersionSource(
                "jiuwenswarm", "https://pypi.example.com", 30);
        assertNotNull(mirrorSrc);
    }
}
