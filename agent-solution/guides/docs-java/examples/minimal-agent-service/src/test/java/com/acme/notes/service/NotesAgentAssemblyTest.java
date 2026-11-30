/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * NotesAgentAssemblyTest.
 *
 * @since 2026-09-24
 */
class NotesAgentAssemblyTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(NotesAgentRuntimeConfiguration.class)
            .withPropertyValues(
                    "notes.api-key=",
                    "notes.api-base=",
                    "notes.model-name=gpt-4o-mini");

    @Test
    void assemblesTheRuntimeHandlerWithoutLlmCredentials() {
        contextRunner.run(context ->
                assertThat(context.getBeansOfType(AgentHandler.class)).hasSize(1));
    }
}
