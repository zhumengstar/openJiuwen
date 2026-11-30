/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.support.Json;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Verifies lead-out field diagnostics without exposing reply or request content.
 *
 * @since 0.1.0
 */
class ServiceLeadOutDiagnosticsTest {
    @Test
    void summarizesReplyPresenceWithoutExposingContent() {
        List<?> items = List.of(
                Map.of("capabilityId", "cap.ready", "declineResponse", "private-decline-reply"),
                Map.of("capabilityId", "cap.empty", "declineResponse", ""),
                Map.of("capabilityId", "cap.missing"),
                Map.of("capabilityId", "cap.invalid", "declineResponse", "x".repeat(2049)));
        Map<String, Object> summary = ServiceLeadOutDiagnostics.summary(Map.of("items", items,
                "token", "private-token", "metadata", Map.of("secret", "credential")));
        assertThat(summary).containsEntry("itemCount", 4).containsEntry("declineResponseCount", 1)
                .containsEntry("declineFieldsMissing", 1).containsEntry("declineFieldsInvalid", 1);
        assertThat(Json.write(summary)).contains("cap.ready", "declineChars")
                .doesNotContain("private-decline-reply", "private-token", "credential", "metadata");
        assertThat(ServiceLeadOutDiagnostics.summary(Map.of("offers", items))).isEqualTo(summary);
    }

    @Test
    void summarizesTypedLeadOutAndMalformedOrAbsentPayloads() {
        var leadOut = new ServiceLeadOut(null, null, null, List.of(new ServiceLeadOutItem("cap.next", "下一项",
                "继续吗", "BUTTON", "LOW", "private-reply", "task")));
        assertThat(ServiceLeadOutDiagnostics.summary(leadOut)).containsEntry("itemCount", 1)
                .containsEntry("declineResponseCount", 1);
        assertThat(ServiceLeadOutDiagnostics.summary(null)).containsEntry("itemCount", 0);
        assertThat(ServiceLeadOutDiagnostics.summary("not-json")).containsEntry("itemCount", 0);
    }
}
