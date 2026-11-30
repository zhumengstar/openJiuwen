/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.agent_adapter.EvolutionSlash.EvolutionSlashContext;

/**
 * Compatibility tests for the migrated parts of {@link EvolutionSlash},
 * mirroring Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/evolution_slash.py}.
 *
 * <p>The compatibility overload reports a stable unavailable result; service-backed
 * persistence and apply behavior is covered by the evolution workflow tests.
 */
class EvolutionSlashTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void commandsMatchPythonList() {
            assertThat(EvolutionSlash.COMMANDS)
                    .containsExactly("evolve_simplify", "evolve_rebuild",
                            "evolve_rollback", "evolve_list");
        }

        @Test
        void allowedModesCoversAgentAndTeam() {
            assertThat(EvolutionSlash.ALLOWED_MODES)
                    .containsExactlyInAnyOrder("agent", "agent.plan", "team");
        }

        @Test
        void defaultReviewAgentNameMatchesPython() {
            assertThat(EvolutionSlash.DEFAULT_REVIEW_AGENT_NAME)
                    .isEqualTo("evolution_reviewer");
        }
    }

    @Nested
    @DisplayName("commandName")
    class CommandName {

        @Test
        void nullReturnsNull() {
            assertThat(EvolutionSlash.commandName(null)).isNull();
        }

        @Test
        void blankReturnsNull() {
            assertThat(EvolutionSlash.commandName("   ")).isNull();
        }

        @Test
        void plainEvolveMatches() {
            assertThat(EvolutionSlash.commandName("/evolve")).isEqualTo("evolve");
        }

        @Test
        void evolveWithArgsMatches() {
            assertThat(EvolutionSlash.commandName("/evolve foo bar")).isEqualTo("evolve");
        }

        @Test
        void eachRegisteredCommandIsRecognized() {
            for (String cmd : EvolutionSlash.COMMANDS) {
                assertThat(EvolutionSlash.commandName("/" + cmd)).isEqualTo(cmd);
                assertThat(EvolutionSlash.commandName("/" + cmd + " x")).isEqualTo(cmd);
            }
        }

        @Test
        void unknownCommandReturnsNull() {
            assertThat(EvolutionSlash.commandName("/unknown_command")).isNull();
        }
    }

    @Nested
    @DisplayName("response builders")
    class Builders {

        @Test
        void followupResponseCarriesAllFields() {
            Map<String, Object> r = EvolutionSlash.followupResponse(
                    "run_evolve_followup", "prompt-text", "reviewer");
            assertThat(r).containsEntry("action", "run_evolve_followup");
            assertThat(r).containsEntry("followup_prompt", "prompt-text");
            assertThat(r).containsEntry("skill_name", "reviewer");
            assertThat(r).containsEntry("result_type", "followup");
        }

        @Test
        void errorResultType() {
            Map<String, Object> r = EvolutionSlash.errorResult("bad input");
            assertThat(r).containsEntry("result_type", "error");
            assertThat(r).containsEntry("output", "bad input");
        }

        @Test
        void answerResultType() {
            Map<String, Object> r = EvolutionSlash.answerResult("skill list");
            assertThat(r).containsEntry("result_type", "answer");
            assertThat(r).containsEntry("output", "skill list");
        }
    }

    @Nested
    @DisplayName("mode guards")
    class ModeGuards {

        @Test
        void modeSupportedRecognizesAgent() {
            assertThat(EvolutionSlash.isModeSupported("agent")).isTrue();
        }

        @Test
        void modeSupportedRecognizesAgentPlan() {
            assertThat(EvolutionSlash.isModeSupported("agent.plan")).isTrue();
        }

        @Test
        void modeSupportedRecognizesTeam() {
            assertThat(EvolutionSlash.isModeSupported("team")).isTrue();
        }

        @Test
        void modeSupportedRejectsUnknown() {
            assertThat(EvolutionSlash.isModeSupported("code")).isFalse();
        }

        @Test
        void modeSupportedRejectsNull() {
            assertThat(EvolutionSlash.isModeSupported(null)).isFalse();
        }

        @Test
        void modeNotSupportedReturnsError() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "code", "s1", "/skills", true, "en", "reviewer");
            Map<String, Object> r = EvolutionSlash.modeNotSupported(ctx);
            assertThat(r).containsEntry("result_type", "error");
            assertThat((String) r.get("output")).contains("code");
        }

        @Test
        void notEnabledReturnsStandardMessage() {
            Map<String, Object> r = EvolutionSlash.notEnabled();
            assertThat((String) r.get("output")).contains("未启用");
        }
    }

    @Nested
    @DisplayName("EvolutionSlashContext record")
    class ContextRecord {

        @Test
        void nullReviewAgentFallsBackToDefault() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "agent", "s1", "/skills", true, "en", null);
            assertThat(ctx.reviewAgentName()).isEqualTo(EvolutionSlash.DEFAULT_REVIEW_AGENT_NAME);
        }

        @Test
        void nullLanguageDefaultsToCn() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "agent", "s1", "/skills", true, null, null);
            assertThat(ctx.language()).isEqualTo("cn");
        }

        @Test
        void explicitValuesAreRetained() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "team", "session-42", "/skills/dir", false, "en", "custom_reviewer");
            assertThat(ctx.mode()).isEqualTo("team");
            assertThat(ctx.sessionId()).isEqualTo("session-42");
            assertThat(ctx.skillsDir()).isEqualTo("/skills/dir");
            assertThat(ctx.evolutionEnabled()).isFalse();
            assertThat(ctx.language()).isEqualTo("en");
            assertThat(ctx.reviewAgentName()).isEqualTo("custom_reviewer");
        }
    }

    @Nested
    @DisplayName("handleEvolutionSlashCommand")
    class Handler {

        @Test
        void nonCommandQueryReturnsNull() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "agent", "s1", "/skills", true, "en", null);
            assertThat(EvolutionSlash.handleEvolutionSlashCommand("hello", ctx)).isNull();
        }

        @Test
        void unsupportedModeShortCircuitsBeforeThrowing() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "code", "s1", "/skills", true, "en", null);
            Map<String, Object> r = EvolutionSlash.handleEvolutionSlashCommand("/evolve", ctx);
            assertThat(r).containsEntry("result_type", "error");
            assertThat((String) r.get("output")).contains("code");
        }

        @Test
        void disabledEvolutionShortCircuitsBeforeThrowing() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "agent", "s1", "/skills", false, "en", null);
            Map<String, Object> r = EvolutionSlash.handleEvolutionSlashCommand("/evolve", ctx);
            assertThat(r).containsEntry("result_type", "error");
            assertThat((String) r.get("output")).contains("未启用");
        }

        @Test
        void evolutionCommandWithoutServiceReturnsTypedError() {
            EvolutionSlashContext ctx = new EvolutionSlashContext(
                    "agent", "s1", "/skills", true, "en", null);
            assertThat(EvolutionSlash.handleEvolutionSlashCommand("/evolve reviewer", ctx))
                    .containsEntry("result_type", "error")
                    .containsEntry("code", "EVOLUTION_SERVICE_UNAVAILABLE");
        }
    }
}
