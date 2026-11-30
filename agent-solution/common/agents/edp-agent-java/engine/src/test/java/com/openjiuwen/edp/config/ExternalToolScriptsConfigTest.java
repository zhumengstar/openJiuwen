/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Opt-in verification of an external scenario against independently reviewed expected text.
 * No production scenario or expected business text is stored in this test.
 *
 * @since 2026-09-15
 */
class ExternalToolScriptsConfigTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private record ScriptCase(String intent, String description, String tool, String start, String end) {
    }

    @Test
    @EnabledIfSystemProperty(named = "edpa.test.wealthScripts", matches = ".+")
    void externalConfigurationMatchesReviewedCases() throws IOException {
        Path configFile = Path.of(System.getProperty("edpa.test.wealthScripts"));
        String casesPath = System.getProperty("edpa.test.toolScriptCases", "");
        assertFalse(casesPath.isBlank(), "External config requires independently reviewed edpa.test.toolScriptCases");
        assertTrue(Files.isRegularFile(configFile), "External script config must be an existing file");
        Path casesFile = Path.of(casesPath);
        assertTrue(Files.isRegularFile(casesFile), "Expected cases must be an existing JSON file");
        List<ScriptCase> cases = JSON.readValue(Files.readString(casesFile), new TypeReference<>() { });
        assertFalse(cases.isEmpty(), "At least one reviewed case is required");
        SysScriptsConfig config = new SysScriptsConfig();
        config.load(configFile.toString());
        config.freezeIntentToolTexts();
        assertFalse(config.getIntentToolTexts().isEmpty(), "External intent configuration must load successfully");
        for (int i = 0; i < cases.size(); i++) {
            ScriptCase expected = cases.get(i);
            assertTrue(expected.intent() != null && expected.tool() != null, "Case identity is required");
            String start = ScriptResolver.resolveToolStartByIntent(config, expected.intent(),
                    expected.description(), expected.tool()).orElse(null);
            String end = ScriptResolver.resolveToolEndByIntent(config, expected.intent(),
                    expected.description(), expected.tool()).orElse(null);
            assertTrue(Objects.equals(expected.start(), start), "External start mismatch at case index " + i);
            assertTrue(Objects.equals(expected.end(), end), "External end mismatch at case index " + i);
        }
    }
}
