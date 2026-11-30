/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link UserTurnBuilder}. The class is a thin wrapper over
 * {@link UserTurn#render}, so the body test asserts the same
 * rendering behaviour. Argument-parsing paths are covered by
 * the wrapping test of the {@code UserTurnRec} constructor.
 */
class UserTurnBuilderTest {

    @Test
    @DisplayName("non-null args produce the user-turn envelope")
    void nonNullArgsTriggerRender() {
        assertThat(UserTurnBuilder.buildUserPrompt(
                "hello", Map.of(), "web", "en",
                List.of("/d"), Map.of("k", "v"), List.of("Read")).toString())
                .contains("\"content\":\"hello\"")
                .contains("\"skills_to_use\":[\"Read\"]")
                .contains("\"trusted_dirs\":\"[\\\"/d\\\"]\"");
    }

    @Test
    void nullFilesBecomesEmptyMap() {
        assertThat(UserTurnBuilder.buildUserPrompt(
                "hi", null, "web", "en", null, null, null).toString())
                .contains("\"files_updated_by_user\":\"{}\"");
    }

    @Test
    void nullSkillsParsesContent() {
        assertThat(UserTurnBuilder.buildUserPrompt(
                "/skills use Read, inspect", Map.of(), "web", "en", null, null, null).toString())
                .contains("\"skills_to_use\":[\"Read\"]");
    }

    @Test
    void nullChannelDefaultsToEmpty() {
        assertThat(UserTurnBuilder.buildUserPrompt(
                "hi", Map.of(), null, "en", null, null, null).toString())
                .contains("\"source\":\"\"");
    }
}
