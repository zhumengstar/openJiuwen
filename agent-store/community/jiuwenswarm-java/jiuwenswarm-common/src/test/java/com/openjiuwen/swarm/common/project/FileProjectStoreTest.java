/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileProjectStoreTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsCreateRenameHideAndRestoreAcrossInstances() {
        Path registry = temporaryDirectory.resolve("agent/projects.json");
        Path workspace = temporaryDirectory.resolve("workspace");
        FileProjectStore store = new FileProjectStore(registry, workspace);

        ProjectCreateResult created = store.createOrRestore("Alpha", "", "work");
        assertThat(created.restored()).isFalse();
        assertThat(created.project().projectId()).matches("proj_[0-9a-f]{8}");
        assertThat(Path.of(created.project().projectDir())).isDirectory();
        assertThat(store.rename(created.project().projectId(), "Beta")).get()
                .extracting(ProjectMetadata::name).isEqualTo("Beta");
        assertThat(store.hide(created.project().projectId())).get()
                .extracting(ProjectMetadata::hidden).isEqualTo(true);

        FileProjectStore restarted = new FileProjectStore(registry, workspace);
        assertThat(restarted.list(false)).isEmpty();
        assertThat(restarted.restore(created.project().projectId())).get().satisfies(project -> {
            assertThat(project.hidden()).isFalse();
            assertThat(project.name()).isEqualTo("Beta");
        });
        assertThat(Files.exists(registry.resolveSibling("projects.json.lock"))).isTrue();
    }

    @Test
    void restoresHiddenProjectByPathAndRejectsDuplicatesAndInvalidNames() throws Exception {
        FileProjectStore store = new FileProjectStore(temporaryDirectory.resolve("projects.json"),
                temporaryDirectory.resolve("workspace"));
        Path explicit = Files.createDirectories(temporaryDirectory.resolve("external"));
        ProjectMetadata original = store.createOrRestore("External", explicit.toString(), "code").project();
        store.hide(original.projectId());

        ProjectCreateResult restored = store.createOrRestore("Restored", explicit.toString(), "code");
        assertThat(restored.restored()).isTrue();
        assertThat(restored.project().projectId()).isEqualTo(original.projectId());
        assertThatThrownBy(() -> store.createOrRestore("Restored", "", "code"))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("CONFLICT");
        assertThatThrownBy(() -> store.createOrRestore("../escape", "", "work"))
                .isInstanceOf(ProjectStoreException.class);
        assertThatThrownBy(() -> store.createOrRestore("CON", "", "work"))
                .isInstanceOf(ProjectStoreException.class);
    }

    @Test
    void pinningMovesNewestProjectFirstAndCompactsOrders() {
        FileProjectStore store = new FileProjectStore(temporaryDirectory.resolve("projects.json"),
                temporaryDirectory.resolve("workspace"));
        String first = store.createOrRestore("One", "", "work").project().projectId();
        String second = store.createOrRestore("Two", "", "work").project().projectId();

        store.pin(first, true);
        store.pin(second, true);
        assertThat(store.get(second)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(1);
        assertThat(store.get(first)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(2);

        store.pin(second, false);
        assertThat(store.get(first)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(1);
        assertThat(store.get(second)).get().extracting(ProjectMetadata::pinned).isEqualTo(false);
    }

    @Test
    void rejectsRelativeMissingAndSymlinkProjectDirectories() throws Exception {
        FileProjectStore store = new FileProjectStore(temporaryDirectory.resolve("projects.json"),
                temporaryDirectory.resolve("workspace"));
        assertThatThrownBy(() -> store.createOrRestore("Relative", "relative", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("absolute");
        assertThatThrownBy(() -> store.createOrRestore("Missing",
                temporaryDirectory.resolve("missing").toString(), "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("does not exist");

        Path target = Files.createDirectories(temporaryDirectory.resolve("target"));
        Path link = temporaryDirectory.resolve("linked");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        assertThatThrownBy(() -> store.createOrRestore("Linked", link.toString(), "work"))
                .isInstanceOf(ProjectStoreException.class);
    }

    @Test
    void reportsCorruptRegistryInsteadOfReplacingIt() throws Exception {
        Path registry = temporaryDirectory.resolve("projects.json");
        Files.writeString(registry, "{not-json");
        FileProjectStore store = new FileProjectStore(registry, temporaryDirectory.resolve("workspace"));

        assertThatThrownBy(() -> store.list(true)).isInstanceOf(RuntimeException.class);
        assertThat(Files.readString(registry)).isEqualTo("{not-json");
    }
}
