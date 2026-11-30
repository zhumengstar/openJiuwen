/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Verifies business tool script config merge and intent replacement behavior.
 *
 * @since 2026-09-08
 */
class BusinessToolScriptsConfigTest {
    @TempDir
    Path dir;

    private void load(SysScriptsConfig config, String yaml) throws Exception {
        Path file = Files.createTempFile(dir, "scripts", ".yaml");
        Files.writeString(file, yaml);
        config.load(file.toString());
    }

    @Test
    void wholeIntentReplacementRemovesStaleAliasesButRetainsOtherIntents() throws Exception {
        SysScriptsConfig config = new SysScriptsConfig();
        load(config, """
                scriptconfig:
                  query_intent_tool_text:
                    buy:
                      tool_start: old start
                      tool_end: old end
                      description_keywords:
                        - keyword: old
                          tool_start: old keyword
                    keep:
                      tool_start: retained
                """);
        load(config, """
                scriptconfig:
                  query_intent_tool_text:
                    buy:
                      tool_start: new start
                """);
        config.mergeSkillScripts(Map.of("query_intent_tool_text.buy.tool_end", "stale skill end"));
        config.freezeIntentToolTexts();
        assertEquals("new start", ScriptResolver.resolveToolStartByIntent(config, "buy", "old", "tool").orElseThrow());
        assertTrue(ScriptResolver.resolveToolEndByIntent(config, "buy", "tool").isEmpty());
        assertTrue(config.getTemplate("query_intent_tool_text.buy.tool_end").isEmpty());
        assertEquals("retained", ScriptResolver.resolveToolStartByIntent(config, "keep", "tool").orElseThrow());
        assertThrows(UnsupportedOperationException.class, () -> config.getIntentToolTexts().clear());
        assertThrows(IllegalStateException.class, () -> load(config, "query_intent_tool_text: {}"));
    }

    @Test
    void firstCaseSensitiveKeywordAndPerSideFallback() throws Exception {
        SysScriptsConfig config = new SysScriptsConfig();
        load(config, """
                query_intent_tool_text:
                  buy:
                    tool_start: default start
                    tool_end: default end
                    description_keywords:
                      - keyword: Pay
                        tool_start: first {tool_name}
                      - keyword: PayNow
                        tool_start: second
                        tool_end: second end
                """);
        assertEquals("first transfer",
                ScriptResolver.resolveToolStartByIntent(config, "buy", "PayNow", "transfer").orElseThrow());
        assertEquals("default end",
                ScriptResolver.resolveToolEndByIntent(config, "buy", "PayNow", "transfer").orElseThrow());
        assertEquals("default start",
                ScriptResolver.resolveToolStartByIntent(config, "buy", "pay", "transfer").orElseThrow());
        assertTrue(ScriptResolver.resolveToolStartByIntent(config, "unknown", "PayNow", "transfer").isEmpty());
        assertEquals("default start",
                ScriptResolver.resolveToolStartByIntent(config, "buy", "transfer").orElseThrow());
    }

    @Test
    void syntheticKeywordsUseOwnConfiguredTextWithoutCrossIntentAliases() {
        SysScriptsConfig config = new SysScriptsConfig();
        config.load("tool-scripts/synthetic-keywords.yaml");
        config.freezeIntentToolTexts();
        assertEquals("SECOND_START", ScriptResolver.resolveToolStartByIntent(config,
                "sample_flow", "PRIVATE KEY_SECOND", "call_versatile").orElseThrow());
        assertEquals("SECOND_END", ScriptResolver.resolveToolEndByIntent(config,
                "sample_flow", "PRIVATE KEY_SECOND", "call_versatile").orElseThrow());
        assertEquals("FIRST_START", ScriptResolver.resolveToolStartByIntent(config,
                "sample_flow", "KEY_SECOND KEY_FIRST", "call_versatile").orElseThrow());
        assertEquals("DEFAULT_START", ScriptResolver.resolveToolStartByIntent(config,
                "sample_flow", "no match", "call_versatile").orElseThrow());
        assertEquals("DEFAULT_END", ScriptResolver.resolveToolEndByIntent(config,
                "sample_flow", "", "call_versatile").orElseThrow());
        assertEquals("OTHER_START", ScriptResolver.resolveToolStartByIntent(config,
                "sample_other", "KEY_SECOND", "call_versatile").orElseThrow());
        assertEquals("OTHER_END", ScriptResolver.resolveToolEndByIntent(config,
                "sample_other", "KEY_FIRST", "call_versatile").orElseThrow());
        assertTrue(ScriptResolver.resolveToolStartByIntent(config,
                "unknown", "KEY_SECOND", "call_versatile").isEmpty());
    }

    @Test
    void invalidKeywordsFailRatherThanStringify() {
        for (String rule : new String[]{"{}", "[1]", "[{keyword: ' '}]", "[{keyword: 42}]",
                "[{keyword: x, tool_start: 42}]", "[{keyword: x}, {keyword: ' x '}]"}) {
            Exception error = assertThrows(Exception.class, () -> load(new SysScriptsConfig(),
                    "query_intent_tool_text:\n  buy:\n    description_keywords: " + rule));
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertTrue(cause.getMessage().contains("EDPA-INVALID-DESCRIPTION-KEYWORD"));
        }
    }
}
