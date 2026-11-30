package com.openjiuwen.swarm.agents.harness.team.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Set;

class TeamPermissionScopeTest {
    @Test
    void childScopeCanOnlyNarrowParentAndCarriesCredentialNames() {
        TeamPermissionScope parent = new TeamPermissionScope(Set.of("read", "write"), Set.of("/workspace"),
                Set.of("/workspace/output"), Set.of("example.com"), Set.of("report"), Set.of("model-a"),
                Set.of("remote-a2a"));
        TeamPermissionScope requested = new TeamPermissionScope(Set.of("read", "shell"),
                Set.of("/workspace", "/etc"), Set.of("/workspace/output", "/tmp"),
                Set.of("example.com", "internal.invalid"), Set.of("report", "admin"),
                Set.of("model-a", "model-b"), Set.of("remote-a2a", "root-token"));

        TeamPermissionScope effective = parent.intersect(requested);

        assertThat(effective.tools()).containsExactly("read");
        assertThat(effective.readRoots()).containsExactly("/workspace");
        assertThat(effective.writeRoots()).containsExactly("/workspace/output");
        assertThat(effective.networkHosts()).containsExactly("example.com");
        assertThat(effective.skills()).containsExactly("report");
        assertThat(effective.models()).containsExactly("model-a");
        assertThat(effective.credentials()).containsExactly("remote-a2a");
    }

    @Test
    void missingChildOverrideInheritsParentWhileExplicitEmptyScopeDenies() {
        TeamPermissionScope parent = TeamPermissionScope.unrestricted();

        assertThat(parent.intersect(null)).isSameAs(parent);
        assertThat(parent.intersect(TeamPermissionScope.denyAll()).tools()).isEmpty();
    }
}
