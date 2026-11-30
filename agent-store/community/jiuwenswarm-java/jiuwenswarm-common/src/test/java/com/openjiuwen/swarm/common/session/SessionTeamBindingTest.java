package com.openjiuwen.swarm.common.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class SessionTeamBindingTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsAndClearsTeamModeBinding() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = store.create(new SessionCreateRequest("token", "web", "user", "",
                "agent", "work", "model", "default", "")).metadata().sessionId();

        SessionMetadata bound = store.bindTeam(sessionId, "alpha", "template-a").orElseThrow();
        assertThat(bound.mode()).isEqualTo("team");
        assertThat(bound.teamName()).isEqualTo("alpha");
        assertThat(bound.teamTemplateId()).isEqualTo("template-a");
        assertThat(new FileSessionStore(temporaryDirectory).get(sessionId).orElseThrow()).satisfies(reloaded -> {
            assertThat(reloaded.teamName()).isEqualTo("alpha");
            assertThat(reloaded.teamTemplateId()).isEqualTo("template-a");
            assertThat(reloaded.toMap()).containsEntry("team_template_id", "template-a");
        });

        SessionMetadata cleared = store.bindTeam(sessionId, "").orElseThrow();
        assertThat(cleared.mode()).isEqualTo("agent");
        assertThat(cleared.teamName()).isEmpty();
        assertThat(cleared.teamTemplateId()).isEmpty();
    }

    @Test
    void rejectsTraversalTeamName() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = store.create(new SessionCreateRequest("token", "web", "user", "",
                "agent", "work", "model", "default", "")).metadata().sessionId();

        assertThatThrownBy(() -> store.bindTeam(sessionId, "../other"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
