/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class ProjectDiffServiceTest {
    @TempDir
    Path temporaryDirectory;

    private Path projectRoot;
    private Path sessionsRoot;
    private ProjectMetadata project;

    @BeforeEach
    void initializeRepository() throws Exception {
        projectRoot = Files.createDirectories(temporaryDirectory.resolve("project"));
        sessionsRoot = Files.createDirectories(temporaryDirectory.resolve("sessions"));
        project = new ProjectMetadata("proj_1234abcd", "Code", projectRoot.toString(), false, 0,
                false, 0.0D, 0.0D, "code", Map.of());
        git("init", "--initial-branch=main", ".");
        git("config", "user.name", "JiuwenSwarm Test");
        git("config", "user.email", "test@example.invalid");
        Files.writeString(projectRoot.resolve("source.txt"), "before\n");
        git("add", "source.txt");
        git("commit", "-m", "initial");
    }

    @Test
    void persistsRestoresAndReappliesOneCodeTurnAcrossServiceRestart() throws Exception {
        ProjectDiffService service = new ProjectDiffService(sessionsRoot);
        ProjectDiffService.TurnCapture capture = service.beginTurn("session-code", project,
                "request-1", "request-1:user", "Update source");
        Files.writeString(projectRoot.resolve("source.txt"), "after\n");
        Files.writeString(projectRoot.resolve("created.txt"), "created\n");

        Map<String, Object> completed = service.completeTurn(capture, "request-1:assistant", "completed");
        Map<String, Object> status = service.projectStatus(project, "session-code", true, true);

        assertThat(completed).containsEntry("turn_index", 1).containsEntry("status", "completed");
        assertThat(map(completed.get("stats"))).containsEntry("files_changed", 2);
        assertThat(map(completed.get("files"))).containsKeys("source.txt", "created.txt");
        assertThat(map(status.get("current")).get("is_dirty")).isEqualTo(true);

        ProjectDiffService restarted = new ProjectDiffService(sessionsRoot);
        Map<String, Object> restoredTurn = restarted.listTurns("session-code", 1, 0, true, true).get(0);
        String changeSetId = String.valueOf(restoredTurn.get("change_set_id"));
        Map<String, Object> discarded = restarted.discard("session-code", changeSetId, null);
        assertThat(discarded).containsEntry("partial", false);
        assertThat(Files.readString(projectRoot.resolve("source.txt"))).isEqualTo("before\n");
        assertThat(projectRoot.resolve("created.txt")).doesNotExist();

        Map<String, Object> redone = restarted.redo("session-code", changeSetId, null);
        assertThat(redone).containsEntry("partial", false);
        assertThat(Files.readString(projectRoot.resolve("source.txt"))).isEqualTo("after\n");
        assertThat(Files.readString(projectRoot.resolve("created.txt"))).isEqualTo("created\n");

        Map<String, Object> stored = Json.parseMap(Files.readString(
                sessionsRoot.resolve("session-code/code-turns/" + changeSetId + ".json")));
        assertThat(stored).containsKey("file_operations");
    }

    @Test
    void refusesToOverwriteAFileChangedAfterTheRecordedTurn() throws Exception {
        ProjectDiffService service = new ProjectDiffService(sessionsRoot);
        ProjectDiffService.TurnCapture capture = service.beginTurn("session-code", project,
                "request-2", "request-2:user", "Update source");
        Files.writeString(projectRoot.resolve("source.txt"), "agent change\n");
        Map<String, Object> completed = service.completeTurn(capture, "request-2:assistant", "completed");
        Files.writeString(projectRoot.resolve("source.txt"), "later user change\n");

        Map<String, Object> result = service.discard("session-code",
                String.valueOf(completed.get("change_set_id")), null);

        assertThat(result).containsEntry("partial", true);
        assertThat((List<?>) result.get("errors")).hasSize(1);
        assertThat(Files.readString(projectRoot.resolve("source.txt"))).isEqualTo("later user change\n");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private void git(String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = projectRoot.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(output).isZero();
    }
}
