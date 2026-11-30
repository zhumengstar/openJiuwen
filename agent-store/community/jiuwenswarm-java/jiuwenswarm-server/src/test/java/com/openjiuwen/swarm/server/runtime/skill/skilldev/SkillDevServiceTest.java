/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class SkillDevServiceTest {
    @TempDir
    Path temporary;

    @Test
    void directRespondParametersCompleteAndPersistAcrossRestart() {
        StateStore store = new StateStore(temporary.resolve("state"));
        String taskId = "skilldev-resume";
        SkillDevState initial = new SkillDevState(taskId)
                .setStage(SkillDevEnums.SkillDevStage.DESC_OPTIMIZE_CONFIRM);
        store.saveState(taskId, initial.toCheckpointDict());
        SkillDevService first = service(store);

        AgentResponseChunk response = first.handle(Map.of("method", "skilldev.respond", "task_id", taskId,
                "action", "skip"), "request-1", "web").toCompletableFuture().join();

        assertThat(response.isComplete()).isTrue();
        assertThat(response.getPayload()).containsEntry("event_type", "skilldev.completed")
                .containsEntry("stage", "completed");
        SkillDevState restored = SkillDevState.fromCheckpointDict(store.loadStateSync(taskId));
        assertThat(restored.stage()).isEqualTo(SkillDevEnums.SkillDevStage.COMPLETED);
        assertThat(restored.attempt()).isEqualTo(1);
        assertThat(restored.eventSequence()).isPositive();
        assertThat(service(store).handle(Map.of("method", "skilldev.status", "task_id", taskId),
                "request-2", "web").toCompletableFuture().join().getPayload())
                .containsEntry("stage", "completed").containsEntry("attempt", 1);
    }

    @Test
    void cancelPersistsExplicitTerminalState() {
        StateStore store = new StateStore(temporary.resolve("state"));
        String taskId = "skilldev-cancel";
        store.saveState(taskId, new SkillDevState(taskId).toCheckpointDict());

        AgentResponseChunk response = service(store).handle(Map.of("method", "skilldev.cancel",
                "task_id", taskId), "request-1", "web").toCompletableFuture().join();

        assertThat(response.getPayload()).containsEntry("cancelled", true);
        SkillDevState restored = SkillDevState.fromCheckpointDict(store.loadStateSync(taskId));
        assertThat(restored.cancelled()).isTrue();
        assertThat(restored.stage()).isEqualTo(SkillDevEnums.SkillDevStage.ERROR);
    }

    @Test
    void downloadOnlyExposesRegularArtifactInsideTaskOutput() throws IOException {
        StateStore store = new StateStore(temporary.resolve("state"));
        String taskId = "skilldev-download";
        Path artifact = temporary.resolve("workspaces").resolve(taskId)
                .resolve("output").resolve("example.skill");
        Files.createDirectories(artifact.getParent());
        Files.writeString(artifact, "archive");
        store.saveState(taskId, new SkillDevState(taskId)
                .setZipPath(artifact.toString()).setZipSize(7).toCheckpointDict());

        AgentResponseChunk response = service(store).handle(Map.of("method", "skilldev.download",
                "task_id", taskId), "request-1", "web").toCompletableFuture().join();

        assertThat(response.getPayload()).containsKey("artifact");
    }

    @Test
    void downloadRejectsArtifactOutsideTaskWorkspace() throws IOException {
        StateStore store = new StateStore(temporary.resolve("state"));
        String taskId = "skilldev-escape";
        Path artifact = temporary.resolve("escaped.skill");
        Files.writeString(artifact, "archive");
        store.saveState(taskId, new SkillDevState(taskId)
                .setZipPath(artifact.toString()).setZipSize(7).toCheckpointDict());

        AgentResponseChunk response = service(store).handle(Map.of("method", "skilldev.download",
                "task_id", taskId), "request-1", "web").toCompletableFuture().join();

        assertThat(response.getPayload().toString()).contains("产物路径非法或文件不存在");
    }

    private SkillDevService service(StateStore store) {
        WorkspaceProvider workspace = new WorkspaceProvider(temporary.resolve("workspaces"));
        SkillDevDeps dependencies = SkillDevDeps.withoutSysop("test", Map.of(), List::of, store, workspace);
        return new SkillDevService(dependencies, workspace::getLocalPath, store);
    }
}
