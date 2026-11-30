/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.openjiuwen.swarm.common.WorkMode;
import com.openjiuwen.swarm.server.runtime.session.SessionWorkModeParams.Result;
import com.openjiuwen.swarm.server.runtime.session.SessionWorkModeParams.WorkModeResult;

/**
 * Compatibility tests for {@link SessionWorkModeParams}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/session/work_mode.py}.
 */
class SessionWorkModeParamsTest {

    @Nested
    @DisplayName("defaultWorkModeForChannel")
    class DefaultForChannel {

        @ParameterizedTest(name = "{0} -> {1}")
        @MethodSource("defaultChannelCases")
        void mapsChannelToMode(String channel, String expected) {
            assertThat(SessionWorkModeParams.defaultWorkModeForChannel(channel))
                    .isEqualTo(expected);
        }

        static Stream<Arguments> defaultChannelCases() {
            return Stream.of(
                    Arguments.of("tui", WorkMode.DEFAULT_TUI_WORK_MODE),
                    Arguments.of("TUI", WorkMode.DEFAULT_TUI_WORK_MODE),
                    Arguments.of(" tui ", WorkMode.DEFAULT_TUI_WORK_MODE),
                    Arguments.of("web", WorkMode.DEFAULT_WEB_WORK_MODE),
                    Arguments.of("im", WorkMode.DEFAULT_WEB_WORK_MODE),
                    Arguments.of("", WorkMode.DEFAULT_WEB_WORK_MODE),
                    Arguments.of(null, WorkMode.DEFAULT_WEB_WORK_MODE)
            );
        }
    }

    @Nested
    @DisplayName("inferLegacyProjectWorkMode")
    class InferLegacy {

        @Test
        void nullMapReturnsWebDefault() {
            assertThat(SessionWorkModeParams.inferLegacyProjectWorkMode(null))
                    .isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }

        @Test
        void emptyMapReturnsWebDefault() {
            assertThat(SessionWorkModeParams.inferLegacyProjectWorkMode(Map.of()))
                    .isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }

        @Test
        void validValueReturnedLowercased() {
            Map<String, Object> raw = Map.of("work_mode", "Code");
            assertThat(SessionWorkModeParams.inferLegacyProjectWorkMode(raw))
                    .isEqualTo("code");
        }

        @Test
        void invalidValueFallsBackToDefault() {
            Map<String, Object> raw = Map.of("work_mode", "garbage");
            assertThat(SessionWorkModeParams.inferLegacyProjectWorkMode(raw))
                    .isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }
    }

    @Nested
    @DisplayName("resolveRequestWorkMode")
    class ResolveRequest {

        @Test
        void nullParamsReturnsChannelDefault() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(null, "tui");
            assertThat(r.isError()).isFalse();
            assertThat(r.workMode()).isEqualTo("code");
        }

        @Test
        void missingKeyReturnsChannelDefault() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(Map.of(), "web");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }

        @Test
        void nullValueReturnsChannelDefault() {
            Map<String, Object> params = new HashMap<>();
            params.put("work_mode", null);
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(params, "tui");
            assertThat(r.workMode()).isEqualTo("code");
        }

        @Test
        void emptyStringReturnsChannelDefault() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(
                    Map.of("work_mode", "   "), "web");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }

        @Test
        void supportedValueIsNormalized() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(
                    Map.of("work_mode", "CODE"), null);
            assertThat(r.isError()).isFalse();
            assertThat(r.workMode()).isEqualTo("code");
        }

        @Test
        void invalidValueReturnsBadRequest() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(
                    Map.of("work_mode", "production"), "web");
            assertThat(r.isError()).isTrue();
            assertThat(r.workMode()).isNull();
        }

        @Test
        void nonStringValueReturnsBadRequest() {
            WorkModeResult r = SessionWorkModeParams.resolveRequestWorkMode(
                    Map.of("work_mode", 42), "web");
            assertThat(r.isError()).isTrue();
        }
    }

    @Nested
    @DisplayName("resolveSessionWorkModeParams")
    class ResolveSessionParams {

        @Test
        void emptyParamsGetsChannelDefault() {
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(Map.of(), "web");
            assertThat(r.isError()).isFalse();
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
            assertThat(r.projectId()).isEqualTo(WorkMode.DEFAULT_PROJECT_ID_WORK);
            assertThat(r.hasExplicitWorkMode()).isFalse();
        }

        @Test
        void defaultProjectIdWorkExplicitlyMarksWorkMode() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "default");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
            assertThat(r.projectId()).isEqualTo(WorkMode.DEFAULT_PROJECT_ID_WORK);
        }

        @Test
        void defaultProjectIdCodeOverridesChannelDefault() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "default_code");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_TUI_WORK_MODE);
            assertThat(r.projectId()).isEqualTo(WorkMode.DEFAULT_PROJECT_ID_CODE);
        }

        @Test
        void defaultProjectIdWorkWithExplicitCodeIsConflict() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "default");
            params.put("work_mode", "code");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.isError()).isTrue();
            assertThat(r.code()).isEqualTo("BAD_REQUEST");
        }

        @Test
        void defaultProjectIdCodeWithExplicitWorkIsConflict() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "default_code");
            params.put("work_mode", "work");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "tui");
            assertThat(r.isError()).isTrue();
            assertThat(r.code()).isEqualTo("BAD_REQUEST");
        }

        @Test
        void customProjectIdPassesThrough() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "my-proj");
            params.put("work_mode", "code");
            params.put("project_dir", "/tmp/repo");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.isError()).isFalse();
            assertThat(r.projectId()).isEqualTo("my-proj");
            assertThat(r.projectDir()).isEqualTo("/tmp/repo");
            assertThat(r.workMode()).isEqualTo("code");
            assertThat(r.hasExplicitWorkMode()).isTrue();
            assertThat(r.mustVerifyAgainstProject()).isTrue();
        }

        @Test
        void invalidWorkModeShortCircuits() {
            Map<String, Object> params = new HashMap<>();
            params.put("work_mode", "garbage");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.isError()).isTrue();
            assertThat(r.code()).isEqualTo("BAD_REQUEST");
            assertThat(r.error()).contains("invalid work_mode");
        }

        @Test
        void nullParamsNormalizedToEmptyMap() {
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(null, "tui");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_TUI_WORK_MODE);
        }

        @Test
        void projectDirIsPreservedForDefaultProject() {
            Map<String, Object> params = new HashMap<>();
            params.put("project_id", "default");
            params.put("project_dir", "/tmp/repo");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.projectId()).isEqualTo(WorkMode.DEFAULT_PROJECT_ID_WORK);
            assertThat(r.projectDir()).isEqualTo("/tmp/repo");
        }

        @Test
        void channelsIdIgnoredFromParams() {
            // params.channel_id must NOT be honored — that would let a web
            // client spoof the tui channel and inherit code mode.
            Map<String, Object> params = new HashMap<>();
            params.put("channel_id", "tui");
            params.put("work_mode", "work");
            Result r = SessionWorkModeParams.resolveSessionWorkModeParams(params, "web");
            assertThat(r.workMode()).isEqualTo(WorkMode.DEFAULT_WEB_WORK_MODE);
        }
    }
}
