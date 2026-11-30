/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated prompt constants + record + helper in
 * {@link InterfaceCode}.
 */
class InterfaceCodeTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void planModeSystemNoteMentionsReadOnly() {
            assertThat(InterfaceCode.PLAN_MODE_SYSTEM_NOTE)
                    .contains("NOT allowed")
                    .contains("plan");
        }

        @Test
        void enterPlanModeInstructionsIsMultiStep() {
            assertThat(InterfaceCode.ENTER_PLAN_MODE_INSTRUCTIONS_EN)
                    .contains("1.")
                    .contains("2.")
                    .contains("3.");
        }

        @Test
        void exitPlanModeNotificationMentionsApproval() {
            assertThat(InterfaceCode.EXIT_PLAN_MODE_NOTIFICATION)
                    .contains("approved");
        }
    }

    @Nested
    @DisplayName("resolveCodingMemoryDir")
    class Resolve {

        @Test
        void nullInputReturnsEmpty() {
            InterfaceCode.CodingMemoryToolWorkspace w =
                    InterfaceCode.resolveCodingMemoryDir(null);
            assertThat(w.subPath()).isEmpty();
            assertThat(w.rootPath()).isEmpty();
            assertThat(w.fileNames()).isEmpty();
        }

        @Test
        void emptyInputReturnsEmpty() {
            InterfaceCode.CodingMemoryToolWorkspace w =
                    InterfaceCode.resolveCodingMemoryDir(Map.of());
            assertThat(w.subPath()).isEmpty();
        }

        @Test
        void populatesFromConfig() {
            InterfaceCode.CodingMemoryToolWorkspace w =
                    InterfaceCode.resolveCodingMemoryDir(Map.of(
                            "coding_memory_subpath", "code/",
                            "coding_memory_root", "/tmp/repo",
                            "coding_memory_files", List.of("a.py", "b.py")));
            assertThat(w.subPath()).isEqualTo("code/");
            assertThat(w.rootPath()).isEqualTo("/tmp/repo");
            assertThat(w.fileNames()).containsExactly("a.py", "b.py");
        }

        @Test
        void filtersNullsInFileList() {
            InterfaceCode.CodingMemoryToolWorkspace w =
                    InterfaceCode.resolveCodingMemoryDir(Map.of(
                            "coding_memory_files",
                            java.util.Arrays.asList("a.py", null, "b.py")));
            assertThat(w.fileNames()).containsExactly("a.py", "b.py");
        }
    }

    @Nested
    @DisplayName("record equality")
    class RecordEquality {

        @Test
        void codingMemoryToolWorkspaceEquality() {
            InterfaceCode.CodingMemoryToolWorkspace a =
                    new InterfaceCode.CodingMemoryToolWorkspace("p", "/r", List.of("x"));
            InterfaceCode.CodingMemoryToolWorkspace b =
                    new InterfaceCode.CodingMemoryToolWorkspace("p", "/r", List.of("x"));
            assertThat(a).isEqualTo(b);
            assertThat(a.hashCode()).isEqualTo(b.hashCode());
        }
    }
}
