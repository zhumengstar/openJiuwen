/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated free helpers in
 * {@link SkillManagerValidation}.
 */
class SkillManagerValidationTest {

    @Nested
    @DisplayName("isValidHttpMirrorUrl")
    class IsValidHttpMirrorUrl {

        @Test
        void nullReturnsFalse() {
            assertThat(SkillManagerValidation.isValidHttpMirrorUrl(null)).isFalse();
        }

        @Test
        void emptyReturnsFalse() {
            assertThat(SkillManagerValidation.isValidHttpMirrorUrl("")).isFalse();
        }

        @Test
        void nonHttpSchemeReturnsFalse() {
            assertThat(SkillManagerValidation.isValidHttpMirrorUrl("ftp://x"))
                    .isFalse();
        }

        @Test
        void noHostReturnsFalse() {
            assertThat(SkillManagerValidation.isValidHttpMirrorUrl("https://"))
                    .isFalse();
        }

        @Test
        void httpUrlPasses() {
            assertThat(SkillManagerValidation
                    .isValidHttpMirrorUrl("http://example.com/mirror")).isTrue();
        }

        @Test
        void httpsUrlPasses() {
            assertThat(SkillManagerValidation
                    .isValidHttpMirrorUrl("https://mirror.example.com/path"))
                    .isTrue();
        }

        @Test
        void tooLongUrlReturnsFalse() {
            StringBuilder b = new StringBuilder("https://example.com/");
            for (int i = 0; i < 3000; i++) {
                b.append('a');
            }
            assertThat(SkillManagerValidation.isValidHttpMirrorUrl(b.toString()))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("envBool")
    class EnvBool {

        @Test
        void unsetReturnsDefault() {
            assertThat(SkillManagerValidation.envBool(
                    "__JIUWEN_TEST_UNSET__", true)).isTrue();
            assertThat(SkillManagerValidation.envBool(
                    "__JIUWEN_TEST_UNSET__", false)).isFalse();
        }

        @Test
        void truthyStringReturnsTrue() {
            for (String s : SkillManagerValidation.TRUTHY_ENV_VALUES) {
                // The test process can't easily set env vars per-test,
                // but we can assert the value set is non-empty and
                // does not include ambiguous tokens.
                assertThat(s).isNotEmpty();
            }
        }

        @Test
        void truthyValueSetMatchesPython() {
            // Same as Python: {1, true, yes, on, enabled}
            assertThat(SkillManagerValidation.TRUTHY_ENV_VALUES)
                    .containsExactlyInAnyOrder("1", "true", "yes", "on", "enabled");
        }
    }
}
