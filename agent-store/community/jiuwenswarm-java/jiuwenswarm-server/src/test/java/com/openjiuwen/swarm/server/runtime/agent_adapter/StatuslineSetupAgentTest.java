/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Compatibility tests for {@link StatuslineSetupAgent}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/statusline_setup_agent.py}.
 */
class StatuslineSetupAgentTest {

    @Test
    void agentTypeMatchesPython() {
        assertThat(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_TYPE)
                .isEqualTo("statusline-setup");
    }

    @Test
    void maxIterationsConstantMatchesPython() {
        assertThat(StatuslineSetupAgent.DEFAULT_STATUSLINE_SETUP_MAX_ITERATIONS).isEqualTo(15);
    }

    @Test
    void descriptionMentionsStatusline() {
        assertThat(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_DESCRIPTION)
                .contains("TUI status line");
    }

    @Test
    void systemPromptMentionsConfigAndScript() {
        String p = StatuslineSetupAgent.STATUSLINE_SETUP_SYSTEM_PROMPT;
        assertThat(p).contains("~/.jiuwenswarm-tui/config.json");
        assertThat(p).contains("statusLine");
        assertThat(p).contains("statusline.sh");
        assertThat(p).contains("statusline.ps1");
    }

    @Nested
    @DisplayName("buildStatuslineSetupDispatch")
    class Dispatch {

        @Test
        void dispatchesToStatuslineSetupSubagent() {
            String d = StatuslineSetupAgent.buildStatuslineSetupDispatch("setup my status line");
            assertThat(d).contains("task_tool");
            assertThat(d).contains(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_TYPE);
            assertThat(d).contains("setup my status line");
            assertThat(d).contains("Do not configure the status line in the parent agent");
        }

        @Test
        void nullDescriptionIsHandled() {
            String d = StatuslineSetupAgent.buildStatuslineSetupDispatch(null);
            assertThat(d).contains(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_TYPE);
        }

        @Test
        void descriptionWithQuotesIsProperlyEscaped() {
            String d = StatuslineSetupAgent.buildStatuslineSetupDispatch("set prompt to \"hello\"");
            // The embedded description should be valid JSON (escaped quotes).
            assertThat(d).contains("\\\"hello\\\"");
        }
    }

    @Nested
    @DisplayName("buildStatuslineSetupAgentConfig")
    class BuildConfig {

        @Test
        void buildsSubAgentConfigWithExpectedCard() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, "en");
            assertThat(cfg).isNotNull();
            assertThat(cfg.getAgentCard().getId()).isEqualTo("jiuwenswarm.statusline-setup");
            assertThat(cfg.getAgentCard().getName())
                    .isEqualTo(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_TYPE);
            assertThat(cfg.getAgentCard().getDescription())
                    .isEqualTo(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_DESCRIPTION);
        }

        @Test
        void systemPromptMirrorsPythonConstant() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, "en");
            assertThat(cfg.getSystemPrompt())
                    .isEqualTo(StatuslineSetupAgent.STATUSLINE_SETUP_SYSTEM_PROMPT);
        }

        @Test
        void languageDefaultsToEnWhenNull() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, null);
            assertThat(cfg.getLanguage()).isEqualTo("en");
        }

        @Test
        void languageDefaultsToEnWhenEmpty() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, "");
            assertThat(cfg.getLanguage()).isEqualTo("en");
        }

        @Test
        void railsContainsSysOperationRail() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, "en");
            assertThat(cfg.getRails()).isNotEmpty();
            assertThat(cfg.getRails().get(0))
                    .isInstanceOf(com.openjiuwen.harness.rails.SysOperationRail.class);
        }

        @Test
        void factoryKwargsDisablesAutoCreateWorkspace() {
            com.openjiuwen.harness.subagents.SubAgentConfig cfg =
                    StatuslineSetupAgent.buildStatuslineSetupAgentConfig(
                            new Object(), "/tmp/repo", null, "en");
            assertThat(cfg.getFactoryKwargs())
                    .containsEntry("auto_create_workspace", false)
                    .containsEntry("restrict_to_work_dir", false)
                    .containsEntry("add_general_purpose_agent", false);
        }
    }
}
