/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SkillValidation}, mirroring the early guard helpers
 * in Python's {@code jiuwenswarm/server/runtime/skill/skill_manager.py}.
 */
class SkillValidationTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void invalidCharsCoverWindowsReserved() {
            assertThat(SkillValidation.INVALID_SKILL_NAME_CHARS)
                    .contains("<", ">", ":", "\"", "|", "?", "*");
        }

        @Test
        void reservedStemsIncludeWindowsDevices() {
            assertThat(SkillValidation.RESERVED_SKILL_NAME_STEMS)
                    .contains("CON", "PRN", "AUX", "NUL", "COM1", "LPT1", "COM9", "LPT9");
        }

        @Test
        void maxNameLengthIs128() {
            assertThat(SkillValidation.MAX_SKILL_NAME_LENGTH).isEqualTo(128);
        }
    }

    @Nested
    @DisplayName("safePathName")
    class SafePathName {

        @Test
        void normalNamePassesThrough() {
            assertThat(SkillValidation.safePathName("reviewer", "skill"))
                    .isEqualTo("reviewer");
        }

        @Test
        void surroundingWhitespaceIsTrimmed() {
            assertThat(SkillValidation.safePathName("  reviewer  ", "skill"))
                    .isEqualTo("reviewer");
        }

        @Test
        void emptyNameRaises() {
            assertThatThrownBy(() -> SkillValidation.safePathName("   ", "skill"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("invalid skill name");
        }

        @Test
        void nullNameRaises() {
            assertThatThrownBy(() -> SkillValidation.safePathName(null, "skill"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void dotAndDotDotRejected() {
            assertThatThrownBy(() -> SkillValidation.safePathName(".", "skill"));
            assertThatThrownBy(() -> SkillValidation.safePathName("..", "skill"));
        }

        @Test
        void slashRejected() {
            assertThatThrownBy(() -> SkillValidation.safePathName("a/b", "skill"));
        }

        @Test
        void absolutePathRejected() {
            assertThatThrownBy(() -> SkillValidation.safePathName("/abs/path", "skill"));
        }
    }

    @Nested
    @DisplayName("validateSkillName")
    class ValidateName {

        @Test
        void simpleNamePasses() {
            assertThat(SkillValidation.validateSkillName("reviewer"))
                    .isEqualTo("reviewer");
        }

        @Test
        void namesWithDashesDotsUnderscoresSpacesAreAccepted() {
            assertThat(SkillValidation.validateSkillName("my-skill.v2_0"))
                    .isEqualTo("my-skill.v2_0");
            assertThat(SkillValidation.validateSkillName("Skill With Space"))
                    .isEqualTo("Skill With Space");
        }

        @Test
        void namesWithInvalidCharsAreRejected() {
            for (String invalid : Arrays.asList("a<b", "a>b", "a:b", "a\"b", "a|b", "a?b", "a*b")) {
                assertThatThrownBy(() -> SkillValidation.validateSkillName(invalid))
                        .as("name with invalid char: %s", invalid)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }

        @Test
        void leadingDotRejected() {
            assertThatThrownBy(() -> SkillValidation.validateSkillName(".hidden"))
                    .hasMessageContaining("invalid skill name");
        }

        @Test
        void trailingDotRejected() {
            assertThatThrownBy(() -> SkillValidation.validateSkillName("trailing."))
                    .hasMessageContaining("invalid skill name");
        }

        @Test
        void allDotsRejected() {
            assertThatThrownBy(() -> SkillValidation.validateSkillName("..."));
        }

        @Test
        void controlCharacterRejected() {
            assertThatThrownBy(() -> SkillValidation.validateSkillName("name\u0001"))
                    .hasMessageContaining("control character");
        }

        @Test
        void reservedWindowsDeviceStemRejected() {
            assertThatThrownBy(() -> SkillValidation.validateSkillName("CON"))
                    .hasMessageContaining("invalid skill name");
            assertThatThrownBy(() -> SkillValidation.validateSkillName("CON.txt"))
                    .hasMessageContaining("invalid skill name");
            assertThatThrownBy(() -> SkillValidation.validateSkillName("COM1"))
                    .hasMessageContaining("invalid skill name");
        }

        @Test
        void tooLongNameRejected() {
            String longName = "a".repeat(SkillValidation.MAX_SKILL_NAME_LENGTH + 1);
            assertThatThrownBy(() -> SkillValidation.validateSkillName(longName))
                    .hasMessageContaining("longer than 128 characters");
        }

        @Test
        void boundaryLengthAccepted() {
            String okName = "a".repeat(SkillValidation.MAX_SKILL_NAME_LENGTH);
            assertThat(SkillValidation.validateSkillName(okName)).hasSize(128);
        }
    }

    @Nested
    @DisplayName("coerceSkillNameList")
    class CoerceList {

        @Test
        void nullReturnsEmpty() {
            assertThat(SkillValidation.coerceSkillNameList(null, "skill")).isEmpty();
        }

        @Test
        void listInputIsValidated() {
            List<String> out = SkillValidation.coerceSkillNameList(
                    List.of("reviewer", "tester", "CON"), "skill");
            // "CON" is rejected, others pass.
            assertThat(out).containsExactly("reviewer", "tester");
        }

        @Test
        void blankEntriesAreSkipped() {
            List<String> out = SkillValidation.coerceSkillNameList(
                    Arrays.asList("a", "  ", "", "b"), "skill");
            assertThat(out).containsExactly("a", "b");
        }

        @Test
        void nonCollectionIsWrapped() {
            List<String> out = SkillValidation.coerceSkillNameList("solo", "skill");
            assertThat(out).containsExactly("solo");
        }
    }

    @Nested
    @DisplayName("coerceStrList")
    class CoerceStrList {

        @Test
        void nullReturnsEmpty() {
            assertThat(SkillValidation.coerceStrList(null)).isEmpty();
        }

        @Test
        void listElementsAreTrimmed() {
            assertThat(SkillValidation.coerceStrList(List.of(" a ", "  b", "")))
                    .containsExactly("a", "b");
        }

        @Test
        void commaSeparatedStringIsSplit() {
            assertThat(SkillValidation.coerceStrList("a, b ,c"))
                    .containsExactly("a", "b", "c");
        }

        @Test
        void singleValueStringIsWrapped() {
            assertThat(SkillValidation.coerceStrList("solo")).containsExactly("solo");
        }

        @Test
        void otherTypeIsStringified() {
            assertThat(SkillValidation.coerceStrList(42)).containsExactly("42");
        }
    }

    @Nested
    @DisplayName("convertYamlDate")
    class ConvertYamlDate {

        @Test
        void nestedMapIsRecursivelyConverted() {
            java.util.Date d = new java.util.Date(0); // 1970-01-01T00:00:00Z
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("date", d);
            input.put("name", "stable");
            Object out = SkillValidation.convertYamlDate(input);
            assertThat(out).isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) out;
            assertThat(m.get("name")).isEqualTo("stable");
            assertThat(m.get("date")).isInstanceOf(String.class);
        }

        @Test
        void listItemsAreConverted() {
            java.util.Date d = new java.util.Date(0);
            Object out = SkillValidation.convertYamlDate(List.of(d, "a"));
            assertThat(out).isInstanceOf(List.class);
            List<?> list = (List<?>) out;
            assertThat(list.get(0)).isInstanceOf(String.class);
            assertThat(list.get(1)).isEqualTo("a");
        }

        @Test
        void plainStringPassesThrough() {
            assertThat(SkillValidation.convertYamlDate("hello")).isEqualTo("hello");
        }
    }

    @Nested
    @DisplayName("isLinkOrJunction")
    class IsLink {

        @Test
        void nullPathReturnsFalse() {
            assertThat(SkillValidation.isLinkOrJunction(null)).isFalse();
        }
    }
}
