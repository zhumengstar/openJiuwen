package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.MemberSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class TeamPersistenceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void bindingCatalogPersistsSnapshotAndMovesSessionBetweenTeams() {
        TeamBindingStore store = new TeamBindingStore(temporaryDirectory.resolve("teams"));
        store.create("alpha", "template-a", Map.of("agents", Map.of("lead", Map.of("role", "leader"))));
        store.create("beta", "template-b", Map.of("agents", Map.of()));
        store.bindSession("alpha", "session-1");
        store.bindSession("beta", "session-1");

        TeamBindingStore reopened = new TeamBindingStore(temporaryDirectory.resolve("teams"));
        assertThat(reopened.get("alpha").sessionIds()).isEmpty();
        assertThat(reopened.get("beta").sessionIds()).containsExactly("session-1");
        assertThat(reopened.get("alpha").templateSnapshot()).containsKey("agents");
        assertThat(reopened.getCatalogPath()).hasFileName("bindings.json");
    }

    @Test
    void corruptBindingCatalogFailsClosed() throws Exception {
        Path root = temporaryDirectory.resolve("teams");
        TeamBindingStore store = new TeamBindingStore(root);
        Files.writeString(store.getCatalogPath(), "not-json");

        assertThatThrownBy(store::list).isInstanceOf(TeamBindingStore.TeamBindingStoreError.class)
                .extracting(error -> ((TeamBindingStore.TeamBindingStoreError) error).getCode())
                .isEqualTo("INTERNAL_ERROR");
    }

    @Test
    void entityStoreUsesPythonPathAndRejectsSymlinkEscape() throws Exception {
        Path root = temporaryDirectory.resolve("teams");
        TeamEntityStore store = new TeamEntityStore(root);
        TeamEntityStore.TeamEntity entity = store.write("alpha", "template-a", Map.of("agents", Map.of()),
                Map.of("lead", Map.of("role", "leader")), Map.of("state", "active"));

        assertThat(store.entityPath("alpha").toString())
                .endsWith("alpha/team-workspace/.team-meta/team.yaml");
        assertThat(store.get("alpha")).isEqualTo(entity);

        Path outside = temporaryDirectory.resolve("outside");
        Files.createDirectories(outside);
        Files.createSymbolicLink(root.resolve("evil"), outside);
        assertThatThrownBy(() -> store.get("evil"))
                .isInstanceOf(TeamEntityStore.TeamEntityStoreError.class)
                .hasMessageContaining("Symbolic links");
        assertThat(Files.exists(outside)).isTrue();
    }

    @Test
    void missingEntityReadDoesNotCreateTeamDirectories() {
        Path root = temporaryDirectory.resolve("teams");
        TeamEntityStore store = new TeamEntityStore(root);

        assertThat(store.get("missing")).isNull();
        assertThat(root.resolve("missing")).doesNotExist();
    }

    @Test
    void legacyAgentBlueprintRowsAreNotRestoredAsActiveMembers() {
        TeamEntityStore store = new TeamEntityStore(temporaryDirectory.resolve("legacy-teams"));
        Map<String, Object> blueprint = Map.of("model", "default", "max_iterations", 200);
        store.write("legacy", "template-a", Map.of("agents", Map.of("leader", blueprint)),
                Map.of("leader", blueprint), Map.of());

        assertThat(store.get("legacy").members()).isEmpty();
    }

    @Test
    void runtimeSnapshotsRecoverOnlyActiveRunsAndPreserveMemberIdentity() {
        FileTeamRunRepository store = new FileTeamRunRepository(temporaryDirectory.resolve("teams"));
        TeamRunSnapshot active = snapshot("active", "remote-task");
        store.save(active);

        FileTeamRunRepository reopened = new FileTeamRunRepository(temporaryDirectory.resolve("teams"));
        assertThat(reopened.get("alpha", "session-1")).contains(active);
        assertThat(reopened.get("alpha", "session-1").orElseThrow().tasks().get("task-1").dependencies())
                .containsExactly("task-0");
        assertThat(reopened.recoverable()).containsExactly(active);

        reopened.save(snapshot("completed", "remote-task"));
        assertThat(reopened.recoverable()).isEmpty();
    }

    private static TeamRunSnapshot snapshot(String state, String remoteTaskId) {
        return new TeamRunSnapshot(1, "session-1", "tenant-1", "alpha", "owner-1", "skills-rev", state, 42L,
                Map.of("lead", new MemberSnapshot("lead", "a2a", state, "request-1", "stream-1", 3,
                        "remote-lead", "context-1", remoteTaskId, "")),
                Map.of("task-1", new TaskSnapshot("task-1", "Research", "Find evidence", state,
                        "lead", List.of("task-0"), 41L)));
    }
}
