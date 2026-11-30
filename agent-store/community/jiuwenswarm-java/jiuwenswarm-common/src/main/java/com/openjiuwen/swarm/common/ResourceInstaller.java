/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/** Safely extracts packaged resources to a filesystem workspace. */
public final class ResourceInstaller {
    private final ResourceCatalog catalog;

    public ResourceInstaller() {
        this(new ResourceCatalog());
    }

    public ResourceInstaller(ResourceCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    /** Install a single packaged resource. */
    public InstallOutcome install(String resourcePath, Path destination, boolean overwrite) throws IOException {
        Objects.requireNonNull(destination, "destination");
        ResourceCatalog.Entry entry = catalog.entry(resourcePath);
        Path target = destination.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("Destination has no parent: " + destination);
        }
        rejectAnySymlinkAncestor(parent);
        Files.createDirectories(parent);
        rejectAnySymlinkAncestor(parent);
        rejectSymlink(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !overwrite) {
            return new InstallOutcome(target, false);
        }

        Path temporary = Files.createTempFile(parent, ".jiuwenswarm-resource-", ".tmp");
        boolean moved = false;
        try (InputStream input = catalog.open(entry.path())) {
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return new InstallOutcome(target, true);
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /** Install every packaged resource under a prefix. */
    public InstallReport installTree(String prefix, Path destinationRoot, boolean overwrite) throws IOException {
        return installTree(prefix, destinationRoot, overwrite, ignored -> true);
    }

    /** Install selected packaged resources under a prefix. */
    public InstallReport installTree(String prefix, Path destinationRoot, boolean overwrite,
            Predicate<String> includeRelativePath) throws IOException {
        Objects.requireNonNull(destinationRoot, "destinationRoot");
        Objects.requireNonNull(includeRelativePath, "includeRelativePath");
        String normalizedPrefix = ResourceCatalog.normalize(prefix);
        String directoryPrefix = normalizedPrefix + "/";
        Path root = destinationRoot.toAbsolutePath().normalize();
        rejectAnySymlinkAncestor(root.getParent());
        Files.createDirectories(root);
        rejectSymlink(root);

        List<Path> installed = new ArrayList<>();
        List<Path> skipped = new ArrayList<>();
        for (ResourceCatalog.Entry entry : catalog.entriesUnder(normalizedPrefix)) {
            String relative;
            if (entry.path().equals(normalizedPrefix)) {
                relative = Path.of(entry.path()).getFileName().toString();
            } else {
                relative = entry.path().substring(directoryPrefix.length());
            }
            if (!includeRelativePath.test(relative)) {
                continue;
            }
            Path target = root.resolve(relative).normalize();
            if (!target.startsWith(root)) {
                throw new IOException("Resource escapes destination root: " + entry.path());
            }
            rejectSymlinkSegments(root, target.getParent());
            InstallOutcome outcome = install(entry.path(), target, overwrite);
            (outcome.installed() ? installed : skipped).add(outcome.path());
        }
        return new InstallReport(List.copyOf(installed), List.copyOf(skipped));
    }

    private static void rejectSymlink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("Refusing to write through symbolic link: " + path);
        }
    }

    private static void rejectAnySymlinkAncestor(Path path) throws IOException {
        Path current = path;
        while (current != null) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("Refusing to write through symbolic link: " + current);
            }
            current = current.getParent();
        }
    }

    private static void rejectSymlinkSegments(Path root, Path parent) throws IOException {
        if (parent == null) {
            return;
        }
        Path current = root;
        Path relative = root.relativize(parent.normalize());
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("Refusing to write through symbolic link: " + current);
            }
        }
    }

    public record InstallOutcome(Path path, boolean installed) {
    }

    public record InstallReport(List<Path> installed, List<Path> skipped) {
    }
}
