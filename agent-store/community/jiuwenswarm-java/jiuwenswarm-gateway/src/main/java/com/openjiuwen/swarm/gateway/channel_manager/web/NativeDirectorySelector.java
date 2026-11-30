/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.gateway.channel_manager.web.WorkspaceDirectoryService.DirectoryAccessException;

import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

@FunctionalInterface
interface NativeDirectorySelector {
    CompletableFuture<Optional<Path>> select(Path initialDirectory);

    static NativeDirectorySelector unsupported() {
        return initialDirectory -> CompletableFuture.failedFuture(
                new DirectoryAccessException("UNSUPPORTED", "native directory picker is unavailable"));
    }
}

final class SwingNativeDirectorySelector implements NativeDirectorySelector {
    private static final String DIALOG_TITLE = "Select project directory";

    private final String operatingSystem;
    private final AtomicBoolean active = new AtomicBoolean();

    SwingNativeDirectorySelector() {
        this(System.getProperty("os.name", ""));
    }

    SwingNativeDirectorySelector(String operatingSystem) {
        this.operatingSystem = operatingSystem == null ? "" : operatingSystem;
    }

    @Override
    public CompletableFuture<Optional<Path>> select(Path initialDirectory) {
        if (!supports(operatingSystem) || GraphicsEnvironment.isHeadless()) {
            return CompletableFuture.failedFuture(
                    new DirectoryAccessException("UNSUPPORTED", "native directory picker is unavailable"));
        }
        if (!active.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(
                    new DirectoryAccessException("DIRECTORY_PICKER_BUSY", "a directory picker is already open"));
        }

        CompletableFuture<Optional<Path>> selection = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> showPicker(initialDirectory, selection));
        return selection;
    }

    static boolean supports(String operatingSystem) {
        String normalized = operatingSystem == null ? "" : operatingSystem.toLowerCase(Locale.ROOT);
        return normalized.startsWith("windows") || normalized.contains("mac") || normalized.contains("darwin");
    }

    private void showPicker(Path initialDirectory, CompletableFuture<Optional<Path>> selection) {
        try {
            JFileChooser chooser = new JFileChooser(initialDirectory.toFile());
            chooser.setDialogTitle(DIALOG_TITLE);
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            chooser.setAcceptAllFileFilterUsed(false);
            int result = chooser.showOpenDialog(null);
            if (result == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
                selection.complete(Optional.of(chooser.getSelectedFile().toPath()));
            } else {
                selection.complete(Optional.empty());
            }
        } catch (HeadlessException | SecurityException error) {
            selection.completeExceptionally(new DirectoryAccessException(
                    "UNSUPPORTED", "native directory picker is unavailable", error));
        } finally {
            active.set(false);
        }
    }
}
