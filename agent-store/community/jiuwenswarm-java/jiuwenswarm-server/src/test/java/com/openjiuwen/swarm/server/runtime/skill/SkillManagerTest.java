/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.swarm.server.runtime.agent.AgentManager;
import com.openjiuwen.swarm.server.runtime.agent.AgentRuntime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

class SkillManagerTest {
    @TempDir
    Path temporary;

    @Test
    void localRpcSurfaceUsesOneRevisionedCatalog() throws Exception {
        Path source = temporary.resolve("source");
        Files.createDirectories(source);
        Files.writeString(source.resolve("SKILL.md"),
                "---\nname: local-demo\ndescription: local fixture\n---\nbody\n");
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"))) {
            Map<String, Object> installed = manager.handleSkillsImportLocal(
                    Map.of("path", source.toString())).toCompletableFuture().join();
            Map<String, Object> listed = manager.handleSkillsList(Map.of()).toCompletableFuture().join();
            Map<String, Object> fetched = manager.handleSkillsGet(
                    Map.of("name", "local-demo")).toCompletableFuture().join();

            assertThat(installed).containsEntry("success", true);
            assertThat((List<?>) listed.get("skills")).hasSize(1);
            assertThat(fetched.get("content")).asString().contains("body");
            assertThat((List<?>) manager.handleSkillsSearch(Map.of("query", "fixture"))
                    .toCompletableFuture().join().get("skills")).hasSize(1);
            assertThat(manager.handleSkillsToggle(Map.of("name", "local-demo", "enabled", false))
                    .toCompletableFuture().join()).containsEntry("enabled", false);
            assertThat(manager.handleSkillsUninstall(Map.of("name", "local-demo"))
                    .toCompletableFuture().join()).containsEntry("success", true);
        }
    }

    @Test
    void visibilityPersistsAndComposesInstalledSkills() throws Exception {
        Path source = temporary.resolve("source");
        Files.createDirectories(source);
        Files.writeString(source.resolve("SKILL.md"),
                "---\nname: local-demo\ndescription: local fixture\n---\nbody\n");
        Map<String, Object> identity = Map.of("scope", "member", "team_name", "team-a",
                "member_name", "member-a");
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"))) {
            manager.handleSkillsImportLocal(Map.of("path", source.toString())).toCompletableFuture().join();
            manager.handleSkillsVisibilitySet(Map.of("scope", "team", "team_name", "team-a",
                    "deny", List.of("local-demo"))).toCompletableFuture().join();
            Map<String, Object> update = new java.util.LinkedHashMap<>(identity);
            update.put("allow", List.of("local-demo"));
            manager.handleSkillsVisibilitySet(update).toCompletableFuture().join();

            Map<String, Object> result = manager.handleSkillsVisibilityGet(identity).toCompletableFuture().join();
            assertThat(result.get("allow")).isEqualTo(List.of("local-demo"));
            assertThat(result.get("disabled_skills")).isEqualTo(List.of("local-demo"));
        }
    }

    @Test
    void concurrentVisibilityUpdatesKeepBothChanges() throws Exception {
        Map<String, Object> identity = Map.of("scope", "team", "team_name", "team-a");
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"))) {
            CompletableFuture<Map<String, Object>> first = manager.handleSkillsVisibilityUpdate(merge(identity,
                    Map.of("add_allow", List.of("skill-a")))).toCompletableFuture();
            CompletableFuture<Map<String, Object>> second = manager.handleSkillsVisibilityUpdate(merge(identity,
                    Map.of("add_allow", List.of("skill-b")))).toCompletableFuture();
            CompletableFuture.allOf(first, second).join();

            assertThat(manager.handleSkillsVisibilityGet(identity).toCompletableFuture().join().get("allow"))
                    .isEqualTo(List.of("skill-a", "skill-b"));
        }
    }

    @Test
    void builtInInstallWithoutPackagedSkillFailsStableAndPublishesNoRevision() {
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"));
                AgentManager agents = new AgentManager(key -> CompletableFuture.completedFuture(new NoopRuntime()))) {
            manager.bindAgentManager(agents);
            Object revisionBefore = manager.snapshot().revision();

            assertThatThrownBy(() -> manager.handleSkillsInstallBuiltin(
                    Map.of("name", "cross-channel-history-retrieval")).toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(SkillCatalog.SkillCatalogException.class)
                    .hasRootCauseMessage("Built-in skill is not available: cross-channel-history-retrieval");
            assertThat(manager.snapshot().entries()).isEmpty();
            assertThat(manager.snapshot().revision()).isEqualTo(revisionBefore);
        }
    }

    @Test
    void remoteInstallRequiresApprovalAndChecksum() {
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"))) {
            assertThatThrownBy(() -> manager.handleSkillsInstall(Map.of(
                    "url", "https://example.invalid/demo.zip",
                    "checksum_sha256", "0".repeat(64))).toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(SkillCatalog.SkillCatalogException.class)
                    .hasRootCauseMessage("Remote installation requires explicit approval");
        }
    }

    @Test
    void unconfiguredRemoteCapabilityFailsInsteadOfReturningFakeSuccess() {
        try (SkillManager manager = new SkillManager(temporary.resolve("workspace"))) {
            assertThatThrownBy(() -> manager.handleSkillsGraphBuild(Map.of()).toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(SkillManager.SkillCapabilityUnavailableException.class);
        }
    }

    private static Map<String, Object> merge(Map<String, Object> left, Map<String, Object> right) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(left);
        result.putAll(right);
        return result;
    }

    private static final class NoopRuntime implements AgentRuntime {
        @Override
        public CompletableFuture<Void> start() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public CompletableFuture<Void> cancel(String sessionId, String ownerId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> close() {
            return CompletableFuture.completedFuture(null);
        }
    }
}
