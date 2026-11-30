/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated constants + data records in
 * {@link ProjectStore}.
 */
class ProjectStoreTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void versionIsOne() {
            assertThat(ProjectStore.VERSION).isEqualTo(1);
        }

        @Test
        void projectIdPrefixAndLength() {
            assertThat(ProjectStore.PROJECT_ID_PREFIX).isEqualTo("proj_");
            assertThat(ProjectStore.PROJECT_ID_HEX_LEN).isEqualTo(8);
        }

        @Test
        void lockSuffixAndTimeout() {
            assertThat(ProjectStore.LOCK_SUFFIX).isEqualTo(".lock");
            assertThat(ProjectStore.LOCK_TIMEOUT_SEC).isEqualTo(10.0);
        }
    }

    @Nested
    @DisplayName("Project record")
    class ProjectRecord {

        @Test
        void preservesAllFields() {
            ProjectStore.Project p = new ProjectStore.Project(
                    "proj_abcdef01", "/tmp/repo", "code", false,
                    "reviewer", "review code",
                    "use when reviewing",
                    List.of("Read", "Grep"),
                    Map.of("k", "v"));
            assertThat(p.projectId()).isEqualTo("proj_abcdef01");
            assertThat(p.projectDir()).isEqualTo("/tmp/repo");
            assertThat(p.workMode()).isEqualTo("code");
            assertThat(p.hidden()).isFalse();
            assertThat(p.displayName()).isEqualTo("reviewer");
            assertThat(p.skills()).containsExactly("Read", "Grep");
            assertThat(p.metadata()).containsEntry("k", "v");
        }

        @Test
        void recordEqualityAndHashCode() {
            ProjectStore.Project a = new ProjectStore.Project(
                    "p1", "/d", "work", false, "n", "d", "w",
                    List.of(), Map.of());
            ProjectStore.Project b = new ProjectStore.Project(
                    "p1", "/d", "work", false, "n", "d", "w",
                    List.of(), Map.of());
            assertThat(a).isEqualTo(b);
            assertThat(a.hashCode()).isEqualTo(b.hashCode());
        }
    }

    @Nested
    @DisplayName("CronProjectBinding record")
    class CronBindingRecord {

        @Test
        void preservesAllFields() {
            ProjectStore.CronProjectBinding b = new ProjectStore.CronProjectBinding(
                    "proj_abcdef02", "/var/data", "code");
            assertThat(b.projectId()).isEqualTo("proj_abcdef02");
            assertThat(b.projectDir()).isEqualTo("/var/data");
            assertThat(b.workMode()).isEqualTo("code");
        }
    }

    @Nested
    @DisplayName("isDefaultWorkMode")
    class IsDefaultWorkMode {

        @Test
        void webIsDefault() {
            assertThat(ProjectStore.isDefaultWorkMode("work")).isTrue();
        }

        @Test
        void codeIsDefault() {
            assertThat(ProjectStore.isDefaultWorkMode("code")).isTrue();
        }

        @Test
        void unknownIsNotDefault() {
            assertThat(ProjectStore.isDefaultWorkMode("production")).isFalse();
            assertThat(ProjectStore.isDefaultWorkMode(null)).isFalse();
        }
    }
}
