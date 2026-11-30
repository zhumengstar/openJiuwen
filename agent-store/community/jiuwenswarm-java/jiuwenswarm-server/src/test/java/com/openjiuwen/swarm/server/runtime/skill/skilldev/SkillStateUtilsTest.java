/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SkillStateUtils}.
 */
class SkillStateUtilsTest {

    @Nested
    @DisplayName("normalizeSkillConfigs")
    class Normalize {

        @Test
        void nullReturnsEmpty() {
            assertThat(SkillStateUtils.normalizeSkillConfigs(null)).isEmpty();
        }

        @Test
        void nonMapReturnsEmpty() {
            assertThat(SkillStateUtils.normalizeSkillConfigs("not a map")).isEmpty();
        }

        @Test
        void validConfigKeepsEnabledFlag() {
            Map<String, Object> input = Map.of("a", Map.of("enabled", false));
            assertThat(SkillStateUtils.normalizeSkillConfigs(input))
                    .containsEntry("a", Map.of("enabled", false));
        }

        @Test
        void missingEnabledDefaultsToTrue() {
            Map<String, Object> input = Map.of("a", Map.of());
            assertThat(SkillStateUtils.normalizeSkillConfigs(input))
                    .containsEntry("a", Map.of("enabled", true));
        }

        @Test
        void blankNameIsSkipped() {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("", Map.of("enabled", true));
            input.put(" ", Map.of("enabled", true));
            assertThat(SkillStateUtils.normalizeSkillConfigs(input)).isEmpty();
        }
    }

    @Nested
    @DisplayName("getRegisteredSkillNames")
    class Registered {

        @Test
        void emptyStateReturnsEmptySet() {
            assertThat(SkillStateUtils.getRegisteredSkillNames(null)).isEmpty();
        }

        @Test
        void extractsNamesFromInstalledAndLocal() {
            Map<String, Object> state = Map.of(
                    "installed_plugins", List.of(
                            Map.of("name", "a"),
                            Map.of("no_name", "x")),
                    "local_skills", List.of(Map.of("name", "b")));
            assertThat(SkillStateUtils.getRegisteredSkillNames(state))
                    .containsExactlyInAnyOrder("a", "b");
        }
    }

    @Nested
    @DisplayName("getSkillEnabled")
    class GetEnabled {

        @Test
        void emptyNameReturnsTrue() {
            assertThat(SkillStateUtils.getSkillEnabled(new LinkedHashMap<>(), ""))
                    .isTrue();
        }

        @Test
        void noConfigsReturnsTrue() {
            assertThat(SkillStateUtils.getSkillEnabled(Map.of("k", "v"), "k"))
                    .isTrue();
        }

        @Test
        void explicitFalseIsRespected() {
            Map<String, Object> state = Map.of("skill_configs",
                    Map.of("k", Map.of("enabled", false)));
            assertThat(SkillStateUtils.getSkillEnabled(state, "k")).isFalse();
        }
    }

    @Nested
    @DisplayName("setSkillEnabled + removeSkillConfig")
    class Mutate {

        @Test
        void setEnablesKey() {
            Map<String, Object> state = new LinkedHashMap<>();
            SkillStateUtils.setSkillEnabled(state, "k", true);
            assertThat(SkillStateUtils.getSkillEnabled(state, "k")).isTrue();
        }

        @Test
        void removeReturnsTrueWhenKeyPresent() {
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("skill_configs", new LinkedHashMap<>(Map.of("k", Map.of("enabled", true))));
            assertThat(SkillStateUtils.removeSkillConfig(state, "k")).isTrue();
            assertThat(SkillStateUtils.removeSkillConfig(state, "k")).isFalse();
        }

        @Test
        void removeReturnsFalseForUnknownKey() {
            assertThat(SkillStateUtils.removeSkillConfig(new LinkedHashMap<>(), "k"))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("listDisabledSkills + listExecutionDisabledSkills")
    class Lists {

        @Test
        void listDisabledReturnsSortedDisabledNames() {
            Map<String, Object> state = Map.of("skill_configs",
                    Map.of("z", Map.of("enabled", false),
                            "a", Map.of("enabled", true),
                            "m", Map.of("enabled", false)));
            assertThat(SkillStateUtils.listDisabledSkills(state))
                    .containsExactly("m", "z");
        }

        @Test
        void listExecutionFiltersByRegistered() {
            Map<String, Object> state = Map.of(
                    "skill_configs", Map.of(
                            "a", Map.of("enabled", false),
                            "b", Map.of("enabled", false),
                            "c", Map.of("enabled", true)),
                    "installed_plugins", List.of(Map.of("name", "a")));
            assertThat(SkillStateUtils.listExecutionDisabledSkills(state))
                    .containsExactly("a");
        }
    }

    @Nested
    @DisplayName("normalizeLocalSkills + filterVisibleSkillNames")
    class Filter {

        @Test
        void normalizeLocalKeepsOnlyExisting() {
            List<Map<String, Object>> in = List.of(
                    Map.of("name", "a"),
                    Map.of("name", "b"),
                    Map.of("name", "c"));
            Set<String> existing = Set.of("a", "b");
            assertThat(SkillStateUtils.normalizeLocalSkills(in, existing))
                    .extracting(m -> m.get("name"))
                    .containsExactly("a", "b");
        }

        @Test
        void normalizeLocalHandlesNull() {
            assertThat(SkillStateUtils.normalizeLocalSkills(null, Set.of())).isEmpty();
        }
    }
}
