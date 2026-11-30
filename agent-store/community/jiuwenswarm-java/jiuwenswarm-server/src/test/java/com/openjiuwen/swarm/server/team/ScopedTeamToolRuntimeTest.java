/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MessageDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

class ScopedTeamToolRuntimeTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void routesModelToolsToAuthoritativeTaskBoardAndRoster() {
        TeamEntityStore entities = entityStore();
        MemoryRepository repository = new MemoryRepository();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "alpha", "request-1",
                    TeamPermissionScope.denyAll(), ignored -> { });
            coordinator.createTask("session-1", "alpha", "initial", "Initial", "Start", "leader", List.of());
            ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities);

            try (var scope = runtime.openScope(
                    "session-1-team-leader", "session-1", "alpha", "leader", "leader")) {
                Map<String, Object> created = runtime.createTasks("session-1-team-leader", List.of(
                        new TaskDraft("third", "Third", "Finish", "worker", List.of("second")),
                        new TaskDraft("second", "Second", "Continue", "worker", List.of("initial"))));

                assertThat(created).containsEntry("count", 2);
                assertThat(runtime.viewTasks("session-1-team-leader", new TaskQuery("list", "", ""))
                        .get("tasks")).asList().hasSize(3);
                assertThat(runtime.updateTask("session-1-team-leader",
                        new TaskUpdate("second", "", "Revised", null, "leader", List.of()))
                        .toString()).contains("Revised", "leader");
                assertThat(runtime.listMembers("session-1-team-leader").get("members")).asList().hasSize(3);
                assertThat(coordinator.snapshot("session-1", "alpha").orElseThrow().tasks())
                        .containsKeys("initial", "second", "third");
                assertThat(runtime.hasScope("session-1-team-leader")).isTrue();
            }

            assertThat(runtime.hasScope("session-1-team-leader")).isFalse();
            assertThatThrownBy(() -> runtime.viewTasks(
                    "session-1-team-leader", new TaskQuery("list", "", "")))
                    .isInstanceOf(TeamToolException.class)
                    .extracting(error -> ((TeamToolException) error).code())
                    .isEqualTo("TEAM_CONTEXT_UNAVAILABLE");
        }
    }

    @Test
    void enforcesRoleAssigneeAndDependencyBoundaries() {
        TeamEntityStore entities = entityStore();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository())) {
            coordinator.openRun("session-1", "tenant-1", "alpha", "request-1",
                    TeamPermissionScope.denyAll(), ignored -> { });
            coordinator.createTask("session-1", "alpha", "human-task", "Review", "Approve", "human", List.of());
            ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities);
            try (var member = runtime.openScope(
                    "session-1-team-worker", "session-1", "alpha", "worker", "teammate")) {
                assertThatThrownBy(() -> runtime.createTasks("session-1-team-worker", List.of(
                        new TaskDraft("x", "X", "X", "worker", List.of()))))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_TOOL_FORBIDDEN");
            }
            try (var leader = runtime.openScope(
                    "session-1-team-leader", "session-1", "alpha", "leader", "leader")) {
                assertThatThrownBy(() -> runtime.createTasks("session-1-team-leader", List.of(
                        new TaskDraft("cycle-a", "A", "A", "worker", List.of("cycle-b")),
                        new TaskDraft("cycle-b", "B", "B", "worker", List.of("cycle-a")))))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_TASK_DEPENDENCY_CYCLE");
                assertThatThrownBy(() -> runtime.createTasks("session-1-team-leader", List.of(
                        new TaskDraft("unknown", "Unknown", "Unknown", "missing", List.of()))))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_MEMBER_NOT_FOUND");
                assertThatThrownBy(() -> runtime.updateTask("session-1-team-leader",
                        new TaskUpdate("human-task", "cancelled", null, null, null, List.of())))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_TASK_LOCKED");
            }
        }
    }

    @Test
    void delegatesBuildAndSpawnToCoreToolsThenPersistsTheSwarmRoster() {
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("dynamic-teams"));
        entities.write("dynamic", "default", Map.of(
                "leader", Map.of("member_name", "leader"), "teammate_mode", "build_mode"),
                Map.of(), Map.of());
        CoreTeamToolsAdapter coreTools = new CoreTeamToolsAdapter();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository());
                ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities, coreTools)) {
            coordinator.openRun("session-dynamic", "tenant-1", "dynamic", "request-1",
                    TeamPermissionScope.denyAll(), ignored -> { });
            try (var scope = runtime.openScope(
                    "session-dynamic-team-leader", "session-dynamic", "dynamic", "leader", "leader")) {
                assertThat(runtime.buildTeam("session-dynamic-team-leader",
                        new TeamDraft("Dynamic Team", "Coordinate work", "Lead", "Own delivery", false)))
                        .containsEntry("bound", true)
                        .containsEntry("team_name", "dynamic")
                        .containsEntry("display_name", "dynamic")
                        .containsEntry("team_mode", "default");

                assertThat(runtime.spawnTeammate("session-dynamic-team-leader",
                        new MemberDraft("researcher", "Researcher", "Find evidence",
                                "Investigate independently", "model-a")))
                        .containsEntry("member_name", "researcher")
                        .containsEntry("status", "unstarted");
                assertThat(entities.get("dynamic").members()).containsKey("researcher");
                assertThat(entities.get("dynamic").members().get("researcher"))
                        .containsEntry("role", "teammate")
                        .containsEntry("model_name", "model-a");
                assertThat(runtime.listMembers("session-dynamic-team-leader").get("members"))
                        .asList().hasSize(2);
                assertThatThrownBy(() -> runtime.spawnTeammate("session-dynamic-team-leader",
                        new MemberDraft("researcher", "Duplicate", "Duplicate", "", "")))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_MEMBER_EXISTS");
                assertThatThrownBy(() -> runtime.spawnTeammate("session-dynamic-team-leader",
                        new MemberDraft("Invalid_Name", "Invalid", "Invalid", "", "")))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("INVALID_TEAM_TOOL_INPUT");
            }
            assertThat(coreTools.activeBackendCount()).isZero();
        }
    }

    @Test
    void explicitPredefinedModeRejectsDynamicSpawn() {
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("predefined-teams"));
        entities.write("locked", "default", Map.of(
                "team_mode", "predefined", "leader", Map.of("member_name", "leader")),
                Map.of(), Map.of());
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository());
                ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities)) {
            coordinator.openRun("session-locked", "tenant-1", "locked", "request-1",
                    TeamPermissionScope.denyAll(), ignored -> { });
            try (var scope = runtime.openScope(
                    "session-locked-team-leader", "session-locked", "locked", "leader", "leader")) {
                assertThatThrownBy(() -> runtime.spawnTeammate("session-locked-team-leader",
                        new MemberDraft("worker", "Worker", "Work", "", "")))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_ROSTER_LOCKED");
            }
        }
    }

    @Test
    void enforcesDelegatedToolScopeAtTheExecutionBoundary() {
        TeamEntityStore entities = entityStore();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository());
                ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities)) {
            coordinator.openRun("session-permissions", "tenant-1", "alpha", "request-1",
                    TeamPermissionScope.unrestricted(), ignored -> { });
            try (var denied = runtime.openScope("session-permissions-team-leader", "session-permissions",
                    "alpha", "leader", "leader", TeamPermissionScope.denyAll())) {
                assertThatThrownBy(() -> runtime.viewTasks("session-permissions-team-leader",
                        new TaskQuery("list", "", "")))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_TOOL_FORBIDDEN");
            }
            TeamPermissionScope viewOnly = new TeamPermissionScope(Set.of("view_task"), Set.of(), Set.of(),
                    Set.of(), Set.of(), Set.of(), Set.of());
            try (var allowed = runtime.openScope("session-permissions-team-worker", "session-permissions",
                    "alpha", "worker", "teammate", viewOnly)) {
                assertThat(runtime.viewTasks("session-permissions-team-worker",
                        new TaskQuery("list", "", ""))).containsEntry("count", 0);
                assertThatThrownBy(() -> runtime.createTasks("session-permissions-team-worker", List.of(
                        new TaskDraft("forbidden", "Forbidden", "Forbidden", "worker", List.of()))))
                        .isInstanceOf(TeamToolException.class)
                        .extracting(error -> ((TeamToolException) error).code())
                        .isEqualTo("TEAM_TOOL_FORBIDDEN");
            }
        }
    }

    @Test
    void publishesValidatedMemberMessagesThroughTheAuthoritativeRunStream() {
        TeamEntityStore entities = entityStore();
        List<TeamRunCoordinator.TeamEvent> events = new CopyOnWriteArrayList<>();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository());
                ScopedTeamToolRuntime runtime = new ScopedTeamToolRuntime(coordinator, entities)) {
            coordinator.openRun("session-message", "tenant-1", "alpha", "request-1",
                    TeamPermissionScope.unrestricted(), events::add);
            try (var run = runtime.bindRun("session-message", "alpha",
                    new ScopedTeamToolRuntime.RunListener() { })) {
                try (var leader = runtime.openScope("session-message-team-leader", "session-message",
                        "alpha", "leader", "leader", TeamPermissionScope.unrestricted())) {
                    assertThat(runtime.sendMessage("session-message-team-leader",
                            new MessageDraft(List.of("worker"), "Investigate this", "Delegation", false)))
                            .containsEntry("queued", true)
                            .containsEntry("recipients", List.of("worker"));
                    assertThat(runtime.sendMessage("session-message-team-leader",
                            new MessageDraft(List.of(), "Status update", "Update", true)))
                            .containsEntry("type", "broadcast");
                    assertThatThrownBy(() -> runtime.sendMessage("session-message-team-leader",
                            new MessageDraft(List.of("missing"), "Invalid", "", false)))
                            .isInstanceOf(TeamToolException.class)
                            .extracting(error -> ((TeamToolException) error).code())
                            .isEqualTo("TEAM_MEMBER_NOT_FOUND");
                }
                try (var worker = runtime.openScope("session-message-team-worker", "session-message",
                        "alpha", "worker", "teammate", TeamPermissionScope.unrestricted())) {
                    assertThat(runtime.sendMessage("session-message-team-worker",
                            new MessageDraft(List.of("leader"), "Member report", "Done", false)))
                            .containsEntry("from", "worker")
                            .containsEntry("delivery_status", "mailbox_queued");
                }

                assertThat(runtime.drainMailbox("session-message", "alpha", "leader"))
                        .anySatisfy(message -> assertThat(message)
                                .extracting(CoreTeamToolsAdapter.MailboxMessage::sender,
                                        CoreTeamToolsAdapter.MailboxMessage::content)
                                .containsExactly("worker", "Member report"));
            }

            await().untilAsserted(() -> assertThat(events).filteredOn(
                    event -> "team.message".equals(event.type())).hasSize(3));
            assertThat(events).anySatisfy(event -> assertThat(event.payload())
                    .containsEntry("type", "team.message.p2p")
                    .containsEntry("from_member", "leader")
                    .containsEntry("to_member", "worker")
                    .containsEntry("content", "Investigate this"));
        }
    }

    private TeamEntityStore entityStore() {
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("alpha", "default", Map.of("leader", Map.of("member_name", "leader")),
                Map.of("leader", Map.of("role", "leader", "display_name", "Leader"),
                        "worker", Map.of("role", "teammate", "display_name", "Worker"),
                        "human", Map.of("role", "human_agent", "display_name", "Human")), Map.of());
        return entities;
    }

    private static final class MemoryRepository implements TeamRunRepository {
        private TeamRunSnapshot latest;

        @Override
        public void save(TeamRunSnapshot snapshot) {
            latest = snapshot;
        }

        @Override
        public Optional<TeamRunSnapshot> get(String teamId, String sessionId) {
            return Optional.ofNullable(latest).filter(snapshot -> snapshot.teamId().equals(teamId)
                    && snapshot.sessionId().equals(sessionId));
        }

        @Override
        public List<TeamRunSnapshot> recoverable() {
            return latest == null || !Set.of("active").contains(latest.state())
                    ? List.of() : List.of(latest);
        }
    }
}
