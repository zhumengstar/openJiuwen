package com.openjiuwen.swarm.extensions.agentos.router;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentOsFilePathsTest {
    @Test
    void normalizesUploadAndDownloadRoots() {
        assertThat(AgentOsFilePaths.uploadPath("report/a.pdf", "docs"))
                .isEqualTo("/home/agentos/docs/report/a.pdf");
        assertThat(AgentOsFilePaths.downloadPath("/home/agentos/docs/a.pdf"))
                .isEqualTo("/home/agentos/docs/a.pdf");
    }

    @Test
    void rejectsTraversalAndPathsOutsideAgentRoot() {
        assertThatThrownBy(() -> AgentOsFilePaths.uploadPath("../secret", ""))
                .isInstanceOf(AgentOsFileTransferException.class);
        assertThatThrownBy(() -> AgentOsFilePaths.downloadPath("/etc/passwd"))
                .isInstanceOf(AgentOsFileTransferException.class);
    }

    @Test
    void extractsOnlySupportedAuthorizationHeaders() {
        assertThat(AgentOsFilePaths.authHeaders(Map.of("Host", "bad", "X-Token", "secret")))
                .containsExactly(Map.entry("Authorization", "Bearer secret"));
    }
}
