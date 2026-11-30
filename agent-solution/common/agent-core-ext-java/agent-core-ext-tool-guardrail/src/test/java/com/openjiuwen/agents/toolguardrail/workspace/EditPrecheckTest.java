/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * EditPrecheck: an edit that cannot apply is reported before the confirmation.
 */
class EditPrecheckTest {
    @Test
    void missingOrAmbiguousOldTextReported() {
        assertThat(EditPrecheck.problem("a b a", "c", false, "f.md")).hasValue("old_string not found in f.md");
        assertThat(EditPrecheck.problem("a b a", "a", false, "f.md")).hasValueSatisfying(text ->
                assertThat(text).startsWith("old_string appears multiple times (2) in f.md"));
    }

    @Test
    void uniqueOrReplaceAllPasses() {
        assertThat(EditPrecheck.problem("a b a", "b", false, "f.md")).isEmpty();
        assertThat(EditPrecheck.problem("a b a", "a", true, "f.md")).isEmpty();
        assertThat(EditPrecheck.problem("a b a", "", false, "f.md")).isEmpty();
    }
}
