/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link PackageStageConstants}.
 */
class PackageStageConstantsTest {

    @Test
    @DisplayName("EXCLUDE_DIRS matches Python module-level set")
    void excludeDirs() {
        assertThat(PackageStageConstants.EXCLUDE_DIRS)
                .containsExactlyInAnyOrder("__pycache__", "node_modules", ".git");
    }

    @Test
    @DisplayName("EXCLUDE_FILES matches Python module-level set")
    void excludeFiles() {
        assertThat(PackageStageConstants.EXCLUDE_FILES)
                .containsExactlyInAnyOrder(".DS_Store");
    }

    @Test
    @DisplayName("EXCLUDE_GLOBS matches Python module-level set")
    void excludeGlobs() {
        assertThat(PackageStageConstants.EXCLUDE_GLOBS)
                .containsExactlyInAnyOrder("*.pyc");
    }

    @Test
    @DisplayName("ROOT_EXCLUDE_DIRS matches Python module-level set")
    void rootExcludeDirs() {
        assertThat(PackageStageConstants.ROOT_EXCLUDE_DIRS)
                .containsExactlyInAnyOrder("evals");
    }

    @Test
    @DisplayName("EXCLUDE_DIRS and EXCLUDE_FILES are disjoint")
    void setsAreDisjoint() {
        assertThat(PackageStageConstants.EXCLUDE_DIRS)
                .doesNotContainAnyElementsOf(PackageStageConstants.EXCLUDE_FILES);
    }
}
