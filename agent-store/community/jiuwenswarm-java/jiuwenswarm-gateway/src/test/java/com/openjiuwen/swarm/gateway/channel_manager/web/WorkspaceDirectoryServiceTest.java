/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.openjiuwen.swarm.gateway.channel_manager.web.WorkspaceDirectoryService.DirectoryAccessException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

class WorkspaceDirectoryServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void listsCreatesAndSelectsDirectoriesInsideAllowedRoot() throws Exception {
        Path root = Files.createDirectory(temporaryDirectory.resolve("root"));
        Files.createDirectory(root.resolve("existing"));
        Files.writeString(root.resolve("ignored.txt"), "not a directory");
        WorkspaceDirectoryService service = new WorkspaceDirectoryService(List.of(root));

        Map<String, Object> listing = service.listDirectories(root.toString(), false);
        assertThat(String.valueOf(listing.get("entries"))).contains("existing").doesNotContain("ignored.txt");

        Map<String, Object> created = service.createDirectory(root.toString(), "created");
        assertThat(created).containsEntry("created", true).containsEntry("cancelled", false);
        assertThat(service.createDirectory(root.toString(), "created")).containsEntry("created", false);
        assertThat(service.selectDirectory(root.resolve("created").toString()))
                .containsEntry("path", root.resolve("created").toRealPath().toString())
                .containsEntry("name", "created");
    }

    @Test
    void rejectsOutsidePathsUnsafeNamesAndSymbolicLinks() throws Exception {
        Path root = Files.createDirectory(temporaryDirectory.resolve("root"));
        Path outside = Files.createDirectory(temporaryDirectory.resolve("outside"));
        Path link = root.resolve("escape");
        Files.createSymbolicLink(link, outside);
        WorkspaceDirectoryService service = new WorkspaceDirectoryService(List.of(root));

        assertThatThrownBy(() -> service.listDirectories(outside.toString(), false))
                .isInstanceOf(DirectoryAccessException.class)
                .extracting(error -> ((DirectoryAccessException) error).code())
                .isEqualTo("PATH_OUTSIDE_ALLOWED_ROOTS");
        assertThatThrownBy(() -> service.selectDirectory(link.toString()))
                .isInstanceOf(DirectoryAccessException.class)
                .extracting(error -> ((DirectoryAccessException) error).code())
                .isEqualTo("SYMLINK_NOT_ALLOWED");
        assertThatThrownBy(() -> service.createDirectory(root.toString(), "../outside"))
                .isInstanceOf(DirectoryAccessException.class)
                .extracting(error -> ((DirectoryAccessException) error).code())
                .isEqualTo("BAD_REQUEST");
        assertThatThrownBy(() -> service.createDirectory(root.toString(), "line\nbreak"))
                .isInstanceOf(DirectoryAccessException.class)
                .extracting(error -> ((DirectoryAccessException) error).code())
                .isEqualTo("BAD_REQUEST");
    }

    @Test
    void nativeSelectionAllowsExplicitDirectoryOutsideBrowserRoots() throws Exception {
        Path browserRoot = Files.createDirectory(temporaryDirectory.resolve("browser-root"));
        Path selected = Files.createDirectory(temporaryDirectory.resolve("selected"));
        AtomicReference<Path> initial = new AtomicReference<>();
        NativeDirectorySelector selector = start -> {
            initial.set(start);
            return CompletableFuture.completedFuture(Optional.of(selected));
        };
        WorkspaceDirectoryService service = new WorkspaceDirectoryService(List.of(browserRoot), selector);

        Map<String, Object> result = service.selectDirectoryNative(browserRoot.toString()).join();

        assertThat(initial.get()).isEqualTo(browserRoot.toRealPath());
        assertThat(result).containsEntry("path", selected.toRealPath().toString())
                .containsEntry("name", "selected")
                .containsEntry("cancelled", false);
    }

    @Test
    void nativeSelectionPreservesCancellationAndRejectsSelectedSymbolicLink() throws Exception {
        Path browserRoot = Files.createDirectory(temporaryDirectory.resolve("browser-root"));
        WorkspaceDirectoryService cancelled = new WorkspaceDirectoryService(List.of(browserRoot),
                start -> CompletableFuture.completedFuture(Optional.empty()));

        assertThat(cancelled.selectDirectoryNative(null).join())
                .containsEntry("path", null)
                .containsEntry("cancelled", true);

        Path target = Files.createDirectory(temporaryDirectory.resolve("target"));
        Path link = temporaryDirectory.resolve("selected-link");
        Files.createSymbolicLink(link, target);
        WorkspaceDirectoryService linked = new WorkspaceDirectoryService(List.of(browserRoot),
                start -> CompletableFuture.completedFuture(Optional.of(link)));

        CompletionException failure = catchThrowableOfType(
                () -> linked.selectDirectoryNative(null).join(), CompletionException.class);
        assertThat(failure.getCause()).isInstanceOf(DirectoryAccessException.class);
        assertThat(((DirectoryAccessException) failure.getCause()).code())
                .isEqualTo("SYMLINK_NOT_ALLOWED");
    }

    @Test
    void windowsAndMacExposeFileSystemRootsWhileLinuxRemainsConfined() throws Exception {
        Path conventional = Files.createDirectory(temporaryDirectory.resolve("workspace"));
        Path managed = Files.createDirectory(temporaryDirectory.resolve("managed"));
        Path firstVolume = Files.createDirectory(temporaryDirectory.resolve("volume-a"));
        Path secondVolume = Files.createDirectory(temporaryDirectory.resolve("volume-b"));

        assertThat(WorkspaceDirectoryService.platformRoots("Windows 11", List.of(firstVolume, secondVolume),
                conventional, managed)).containsExactly(firstVolume, secondVolume, managed);
        assertThat(WorkspaceDirectoryService.platformRoots("Mac OS X", List.of(firstVolume),
                conventional, managed)).containsExactly(firstVolume, managed);
        assertThat(WorkspaceDirectoryService.platformRoots("Darwin", List.of(firstVolume),
                conventional, managed)).containsExactly(firstVolume, managed);
        assertThat(WorkspaceDirectoryService.platformRoots("Linux", List.of(firstVolume),
                conventional, managed)).containsExactly(conventional, managed);
        assertThat(SwingNativeDirectorySelector.supports("Windows 11")).isTrue();
        assertThat(SwingNativeDirectorySelector.supports("Mac OS X")).isTrue();
        assertThat(SwingNativeDirectorySelector.supports("Darwin")).isTrue();
        assertThat(SwingNativeDirectorySelector.supports("Linux")).isFalse();
    }
}
