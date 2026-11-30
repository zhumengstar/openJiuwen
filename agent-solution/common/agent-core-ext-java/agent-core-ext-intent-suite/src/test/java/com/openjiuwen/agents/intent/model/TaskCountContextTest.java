/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies the typed, immutable task-count projection contract.
 *
 * @since 0.1.1
 */
class TaskCountContextTest {
    @Test
    void copiesTypedMessagesAndStringAttributes() {
        List<ProjectedMessage> messages = new ArrayList<>(List.of(new ProjectedMessage("user", "balance")));
        Map<String, String> attributes = new LinkedHashMap<>(Map.of("invocationKind", "NEW_REQUEST"));

        TaskCountContext context = new TaskCountContext("balance", messages, "session", attributes);
        messages.add(new ProjectedMessage("assistant", "late"));
        attributes.put("late", "value");

        assertThat(context.messages()).containsExactly(new ProjectedMessage("user", "balance"));
        assertThat(context.attributes()).containsExactlyEntriesOf(Map.of("invocationKind", "NEW_REQUEST"));
        assertThatThrownBy(() -> context.messages().add(new ProjectedMessage("assistant", "late")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> context.attributes().put("late", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsNonBusinessRolesAndMissingContent() {
        for (String role : List.of("system", "tool", "control")) {
            assertThatThrownBy(() -> new ProjectedMessage(role, "secret")).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new ProjectedMessage("user", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectedMessage("user", null)).isInstanceOf(NullPointerException.class);
    }
}
