/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link StateStore}.
 */
class StateStoreTest {

    @Test
    @DisplayName("stateFile resolves to baseDir/<taskId>/state.json")
    void stateFileResolves(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        assertThat(s.stateFile("t1")).isEqualTo(tmp.resolve("t1/state.json"));
    }

    @Test
    @DisplayName("saveState writes a pretty-printed json")
    void saveStateWritesJson(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("stage", "plan");
        state.put("iteration", 1);
        s.saveState("t1", state);
        assertThat(tmp.resolve("t1/state.json").toFile().exists()).isTrue();
        assertThat(tmp.resolve("t1/state.json").toFile().length()).isPositive();
    }

    @Test
    @DisplayName("loadState round-trips a saved state")
    void loadStateRoundTrip(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("stage", "plan");
        state.put("iteration", 7);
        s.saveState("t1", state);
        Map<String, Object> loaded = s.loadState("t1");
        assertThat(loaded).containsEntry("stage", "plan");
        assertThat(loaded).containsEntry("iteration", 7);
    }

    @Test
    @DisplayName("loadState returns empty for missing file")
    void loadStateMissingFile(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        assertThat(s.loadState("nope")).isEmpty();
    }

    @Test
    @DisplayName("loadStateSync returns the same map as loadState")
    void loadStateSyncMatches(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("stage", "validate");
        s.saveState("t1", state);
        assertThat(s.loadStateSync("t1")).containsEntry("stage", "validate");
    }

    @Test
    @DisplayName("listTasks returns ids with a state.json")
    void listTasks(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp);
        s.saveState("a", Map.of("k", "v"));
        s.saveState("b", Map.of("k", "v"));
        List<String> ids = s.listTasks();
        assertThat(ids).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    @DisplayName("listTasks returns empty for missing base dir")
    void listTasksMissingDir(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp.resolve("does-not-exist"));
        assertThat(s.listTasks()).isEmpty();
    }

    @Test
    @DisplayName("string constructor is accepted")
    void stringConstructor(@TempDir Path tmp) {
        StateStore s = new StateStore(tmp.toString());
        s.saveState("t1", Map.of("k", "v"));
        assertThat(s.loadState("t1")).containsEntry("k", "v");
    }

    @Test
    @DisplayName("task ids cannot escape the state root")
    void taskIdTraversalRejected(@TempDir Path tmp) {
        StateStore store = new StateStore(tmp);

        assertThatThrownBy(() -> store.stateFile("../escape"))
                .isInstanceOf(StateStore.SkillDevStoreException.class)
                .hasMessageContaining("Invalid");
    }

    @Test
    @DisplayName("symbolic-link task directories are rejected")
    void symbolicLinkTaskDirectoryRejected(@TempDir Path tmp) throws Exception {
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        Files.createSymbolicLink(tmp.resolve("task"), outside);
        StateStore store = new StateStore(tmp);

        assertThatThrownBy(() -> store.saveState("task", Map.of("stage", "init")))
                .isInstanceOf(StateStore.SkillDevStoreException.class)
                .hasMessageContaining("symbolic link");
    }

    @Test
    @DisplayName("same-process concurrent checkpoints remain valid JSON")
    void concurrentCheckpointsRemainValid(@TempDir Path tmp) {
        StateStore first = new StateStore(tmp);
        StateStore second = new StateStore(tmp);
        CompletableFuture<Void> left = CompletableFuture.runAsync(
                () -> first.saveState("task", Map.of("writer", "left")));
        CompletableFuture<Void> right = CompletableFuture.runAsync(
                () -> second.saveState("task", Map.of("writer", "right")));

        CompletableFuture.allOf(left, right).join();

        assertThat(first.loadState("task").get("writer")).isIn("left", "right");
    }
}
