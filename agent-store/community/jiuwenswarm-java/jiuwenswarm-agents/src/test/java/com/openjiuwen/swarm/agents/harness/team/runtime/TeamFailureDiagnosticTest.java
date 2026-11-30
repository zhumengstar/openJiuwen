package com.openjiuwen.swarm.agents.harness.team.runtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TeamFailureDiagnosticTest {
    @Test
    void boundsAndRedactsMessagesWithoutDroppingExceptionType() {
        assertThat(TeamFailureDiagnostic.message(null)).contains("without an error message");
        assertThat(TeamFailureDiagnostic.message(" ")).contains("without an error message");
        assertThat(TeamFailureDiagnostic.message("x".repeat(900))).hasSize(513);
        assertThat(TeamFailureDiagnostic.message("C:\\private\\secret https://host/secret /private/file\n"))
                .doesNotContain("private", "secret", "host", "\n");
        var diagnostic = TeamFailureDiagnostic.describe(new IllegalStateException("wrapper",
                new java.io.IOException("disk failed")));
        assertThat(diagnostic).containsEntry("error_type", "IOException").containsEntry("error", "disk failed");
    }
}
