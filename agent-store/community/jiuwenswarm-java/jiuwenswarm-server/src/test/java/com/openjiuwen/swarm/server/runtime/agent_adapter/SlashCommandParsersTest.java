/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.SkillsUseResult;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.StatuslinePromptResult;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.CommandType;

/**
 * Tests for the migrated slash-command parsers from
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface.py}.
 */
class SlashCommandParsersTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void knownSubcommandsMatchPythonSet() {
            assertThat(SlashCommandParsers.STATUSLINE_KNOWN_SUBCOMMANDS)
                    .containsExactlyInAnyOrder("set", "padding", "clear", "help", "json", "get");
        }
    }

    @Nested
    @DisplayName("handleSkillsUseSlashCommand")
    class SkillsUse {

        @Test
        void nullReturnsEmpty() {
            SkillsUseResult r = SlashCommandParsers.handleSkillsUseSlashCommand(null);
            assertThat(r.skillList()).isEmpty();
            assertThat(r.remainingQuery()).isEmpty();
        }

        @Test
        void nonCommandReturnsOriginal() {
            SkillsUseResult r = SlashCommandParsers.handleSkillsUseSlashCommand("hello world");
            assertThat(r.skillList()).isEmpty();
            assertThat(r.remainingQuery()).isEqualTo("hello world");
        }

        @Test
        void bareCommandReturnsOriginal() {
            SkillsUseResult r = SlashCommandParsers.handleSkillsUseSlashCommand("/skills use");
            assertThat(r.skillList()).isEmpty();
            assertThat(r.remainingQuery()).isEqualTo("/skills use");
        }

        @Test
        void commandWithSkillAndQueryExtractsBoth() {
            SkillsUseResult r = SlashCommandParsers.handleSkillsUseSlashCommand(
                    "/skills use review, please review the PR");
            assertThat(r.skillList()).containsExactly("review");
            assertThat(r.remainingQuery()).isEqualTo("please review the PR");
        }

        @Test
        void commandWithSpacesAroundCommaStillMatches() {
            SkillsUseResult r = SlashCommandParsers.handleSkillsUseSlashCommand(
                    "/skills use review   ,   do this");
            assertThat(r.skillList()).containsExactly("review");
            assertThat(r.remainingQuery()).isEqualTo("do this");
        }
    }

    @Nested
    @DisplayName("handleStatuslinePromptCommand")
    class StatuslinePrompt {

        @Test
        void nullReturnsEmptyDispatch() {
            StatuslinePromptResult r = SlashCommandParsers.handleStatuslinePromptCommand(null);
            assertThat(r.dispatchPrompt()).isEmpty();
            assertThat(r.description()).isEmpty();
        }

        @Test
        void nonStatuslineReturnsEmpty() {
            StatuslinePromptResult r = SlashCommandParsers.handleStatuslinePromptCommand("hello");
            assertThat(r.dispatchPrompt()).isEmpty();
            assertThat(r.description()).isEqualTo("hello");
        }

        @Test
        void plainStatuslineReturnsEmpty() {
            // /statusline with no argument is handled locally by the TUI.
            StatuslinePromptResult r = SlashCommandParsers.handleStatuslinePromptCommand("/statusline");
            assertThat(r.dispatchPrompt()).isEmpty();
            assertThat(r.description()).isEqualTo("/statusline");
        }

        @Test
        void knownSubcommandReturnsEmpty() {
            // /statusline set is a known TUI subcommand; must NOT be
            // interpreted as a prompt.
            StatuslinePromptResult r = SlashCommandParsers.handleStatuslinePromptCommand(
                    "/statusline set 0");
            assertThat(r.dispatchPrompt()).isEmpty();
            assertThat(r.description()).isEqualTo("/statusline set 0");
        }

        @Test
        void promptDispatchCarriesTaskToolHint() {
            StatuslinePromptResult r = SlashCommandParsers.handleStatuslinePromptCommand(
                    "/statusline show me git status");
            assertThat(r.description()).isEqualTo("show me git status");
            assertThat(r.dispatchPrompt()).contains(StatuslineSetupAgent.STATUSLINE_SETUP_AGENT_TYPE);
            assertThat(r.dispatchPrompt()).contains("task_tool");
        }
    }

    @Nested
    @DisplayName("typed parse")
    class TypedParse {
        @Test
        void rewindDefaultsToOneTurn() {
            var intent = SlashCommandParsers.parse("/rewind");
            assertThat(intent.type()).isEqualTo(CommandType.REWIND);
            assertThat(intent.options()).containsEntry("turns", 1);
            assertThat(intent.valid()).isTrue();
        }

        @Test
        void invalidRewindHasNoSideEffectIntent() {
            var intent = SlashCommandParsers.parse("/rewind nope");
            assertThat(intent.type()).isEqualTo(CommandType.REWIND);
            assertThat(intent.valid()).isFalse();
            assertThat(intent.errorCode()).isEqualTo("INVALID_ARGUMENT");
        }

        @Test
        void compactAndEvolutionAreClassified() {
            assertThat(SlashCommandParsers.parse("/compact summary").type())
                    .isEqualTo(CommandType.COMPACT);
            assertThat(SlashCommandParsers.parse("/evolve skill improve docs").type())
                    .isEqualTo(CommandType.EVOLUTION);
        }
    }
}
