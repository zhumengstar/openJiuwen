/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.harness.rails.memory.CodingMemoryRail;

/**
 * Tests for {@link CodingMemoryRailBuilder}.
 */
class CodingMemoryRailBuilderTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void codePlanAllowedToolsContainsPlanEntries() {
            assertThat(CodingMemoryRailBuilder.CODE_PLAN_ALLOWED_TOOLS)
                    .containsExactly("enter_plan_mode", "exit_plan_mode");
        }
    }

    @Nested
    @DisplayName("resolveCodingMemoryDir")
    class ResolveDir {

        @Test
        void nullProjectDirReturnsBaseCodingMemory() {
            String dir = CodingMemoryRailBuilder.resolveCodingMemoryDir(
                    null, "/tmp/agent");
            assertThat(dir).endsWith(".coding_memory");
        }

        @Test
        void emptyProjectDirReturnsBaseCodingMemory() {
            String dir = CodingMemoryRailBuilder.resolveCodingMemoryDir(
                    "", "/tmp/agent");
            assertThat(dir).endsWith(".coding_memory");
        }

        @Test
        void nonEmptyProjectDirReturnsProjectCodingMemory() {
            String dir = CodingMemoryRailBuilder.resolveCodingMemoryDir(
                    "/repo", "/tmp/agent");
            assertThat(dir).contains("/repo");
            assertThat(dir).endsWith(".coding_memory");
        }

        @Test
        void nullAgentWorkspaceDirDefaultsToCurrentDir() {
            String dir = CodingMemoryRailBuilder.resolveCodingMemoryDir(
                    null, null);
            assertThat(dir).endsWith(".coding_memory");
        }
    }

    @Nested
    @DisplayName("isEmbeddingConfigComplete")
    class EmbeddingComplete {

        @Test
        void nullConfigIsIncomplete() {
            assertThat(CodingMemoryRailBuilder.isEmbeddingConfigComplete(null))
                    .isFalse();
        }

        @Test
        void emptyConfigIsIncomplete() {
            assertThat(CodingMemoryRailBuilder.isEmbeddingConfigComplete(Map.of()))
                    .isFalse();
        }

        @Test
        void allThreeFieldsPresentIsComplete() {
            Map<String, Object> cfg = Map.of(
                    "embed_api_key", "k",
                    "embed_base_url", "https://x",
                    "embed_model", "m");
            assertThat(CodingMemoryRailBuilder.isEmbeddingConfigComplete(cfg))
                    .isTrue();
        }

        @Test
        void baseUrlFallsBackToApiBase() {
            Map<String, Object> cfg = Map.of(
                    "embed_api_key", "k",
                    "embed_api_base", "https://x",
                    "embed_model", "m");
            assertThat(CodingMemoryRailBuilder.isEmbeddingConfigComplete(cfg))
                    .isTrue();
        }

        @Test
        void blankFieldIsIncomplete() {
            Map<String, Object> cfg = Map.of(
                    "embed_api_key", "",
                    "embed_base_url", "https://x",
                    "embed_model", "m");
            assertThat(CodingMemoryRailBuilder.isEmbeddingConfigComplete(cfg))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("extractEmbedConfig")
    class ExtractConfig {

        @Test
        void nonMapInputReturnsEmpty() {
            assertThat(CodingMemoryRailBuilder.extractEmbedConfig(null)).isEmpty();
            assertThat(CodingMemoryRailBuilder.extractEmbedConfig(Map.of()))
                    .isEmpty();
        }

        @Test
        void mapWithoutEmbedKeyReturnsEmpty() {
            assertThat(CodingMemoryRailBuilder.extractEmbedConfig(Map.of("k", "v")))
                    .isEmpty();
        }

        @Test
        void mapWithEmbedKeyReturnsEmbedSubmap() {
            Map<String, Object> in = Map.of("embed", Map.of("a", 1));
            assertThat(CodingMemoryRailBuilder.extractEmbedConfig(in))
                    .containsEntry("a", 1);
        }
    }

    @Nested
    @DisplayName("buildCodingMemoryRail")
    class BuildSpec {

        @Test
        void incompleteConfigReturnsConcreteRailWithDir() {
            CodingMemoryRail rail = CodingMemoryRailBuilder.buildCodingMemoryRail(
                    "/repo", "/agent", Map.of("embed", Map.of()));
            assertThat(rail.getCodingMemoryDir()).endsWith(".coding_memory");
        }

        @Test
        void nullConfigDoesNotThrow() {
            CodingMemoryRail rail = CodingMemoryRailBuilder.buildCodingMemoryRail(
                    "/repo", "/agent", null);
            assertThat(rail).isNotNull();
        }
    }
}
