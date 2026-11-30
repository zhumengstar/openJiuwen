/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tests for {@link DemoSandboxSupport} bundle rewriting and mode validation.
 *
 * @since 0.1.3
 */
class DemoSandboxSupportTest {
    private static final String ENV_PROPERTY = "demo.code.exec-env";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @AfterEach
    void clearOverrides() {
        System.clearProperty(ENV_PROPERTY);
        System.clearProperty("studio.dsl.sandbox.server");
    }

    @Test
    void localModeLeavesBundleUntouched(@TempDir Path source) {
        System.setProperty(ENV_PROPERTY, "local");

        assertThat(DemoSandboxSupport.effectiveBundleDir(source)).isEqualTo(source);
    }

    @Test
    void sandboxModeWithoutServerFails() {
        assumeTrue(System.getenv("SECURITY_SANDBOX_SERVER") == null,
                "SECURITY_SANDBOX_SERVER would satisfy the requirement");
        System.setProperty(ENV_PROPERTY, "sandbox");

        assertThatThrownBy(DemoSandboxSupport::initialize)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SECURITY_SANDBOX_SERVER");
    }

    @Test
    void unknownModeFails() {
        System.setProperty(ENV_PROPERTY, "wasm");

        assertThatThrownBy(DemoSandboxSupport::initialize)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("local or sandbox");
    }

    @Test
    void rewriteCodeNodesSetsSandboxForCodeComponents() throws IOException {
        JsonNode root = MAPPER.readTree("""
                {"components":[
                  {"id":"code","type":"jiuwen.code","configs":{"exec_env":"local"}},
                  {"id":"llm","type":"jiuwen.LLMComponent","configs":{}}
                ]}
                """);

        assertThat(DemoSandboxSupport.rewriteCodeNodes(root)).isTrue();
        assertThat(root.path("components").get(0).path("configs").path("exec_env").asText())
                .isEqualTo("sandbox");
        assertThat(root.path("components").get(1).path("configs").has("exec_env")).isFalse();
    }

    @Test
    void rewriteCodeNodesReportsNoChangeWhenNoCodeComponents() throws IOException {
        JsonNode root = MAPPER.readTree("""
                {"components":[{"id":"start","type":"jiuwen.start","configs":{}}]}
                """);

        assertThat(DemoSandboxSupport.rewriteCodeNodes(root)).isFalse();
    }

    @Test
    void rewriteCopiesBundleAndRewritesIr(@TempDir Path source) throws IOException {
        Files.writeString(source.resolve("manifest.json"), "{\"irPathToLocal\":{}}");
        Path irDir = Files.createDirectories(source.resolve("ir"));
        Files.writeString(irDir.resolve("wf.json"), """
                {"components":[
                  {"id":"code","type":"jiuwen.code","configs":{"exec_env":"local"}}
                ]}
                """);
        Files.writeString(irDir.resolve("note.txt"), "plain");

        Path target = DemoSandboxSupport.rewrite(source);

        assertThat(target).isNotEqualTo(source);
        assertThat(MAPPER.readTree(target.resolve("ir/wf.json").toFile())
                .path("components").get(0).path("configs").path("exec_env").asText())
                .isEqualTo("sandbox");
        assertThat(MAPPER.readTree(source.resolve("ir/wf.json").toFile())
                .path("components").get(0).path("configs").path("exec_env").asText())
                .isEqualTo("local");
        assertThat(Files.readString(target.resolve("ir/note.txt"))).isEqualTo("plain");
    }
}
