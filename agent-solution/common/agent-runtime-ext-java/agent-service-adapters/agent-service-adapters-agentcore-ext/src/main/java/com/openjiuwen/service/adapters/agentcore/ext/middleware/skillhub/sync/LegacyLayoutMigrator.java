/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Non-destructive inventory and explicit ownership import. Unknown files and all
 * original roots are retained; directory names never establish ownership.
 *
 * @since 2026-10-23
 */
public final class LegacyLayoutMigrator {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SkillManifestStore store;
    private final Path localRoot;
    private final Path inventoryFile;
    private final SkillPathSafety safety = new SkillPathSafety();

    public LegacyLayoutMigrator(SkillManifestStore store) {
        this.store = Objects.requireNonNull(store, "store");
        localRoot = store.managedRoot().getParent();
        inventoryFile = store.managedRoot().resolve("legacy-inventory.json");
    }

    /**
     * Trusted roots must be supplied by an owner; an ID-looking directory is never inferred.
     *
     * @param trustedSkillRoots roots an operator explicitly attributed to a skill identifier
     * @return inventory of discovered legacy resources
     * @throws IOException when the file system cannot be read or written
     */
    public synchronized LegacyInventory inventory(Map<String, Path> trustedSkillRoots) throws IOException {
        store.requireOwner();
        // Lifecycle ownership and recovery precede migration.
        store.snapshot();
        if (Files.exists(inventoryFile, LinkOption.NOFOLLOW_LINKS)) {
            return registerOwnership(readInventory(), trustedSkillRoots);
        }
        List<LegacyEntry> entries = new ArrayList<>();
        Set<Path> trustedPaths = new HashSet<>();
        for (Map.Entry<String, Path> item : trustedSkillRoots.entrySet()) {
            if (item.getKey() == null || item.getKey().isBlank()) {
                throw new IOException("Explicit legacy ownership requires a stable skill ID");
            }
            Path root = validateLegacyRoot(item.getValue());
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !trustedPaths.add(root)) {
                throw new IOException("Duplicate or missing explicitly owned legacy skill root");
            }
            entries.add(new LegacyEntry(relative(root), item.getKey(), true, "PRESERVED", null));
        }
        try (var children = Files.list(localRoot)) {
            for (Path child : children.sorted().toList()) {
                if (child.equals(store.managedRoot()) || trustedPaths.contains(child)) {
                    continue;
                }
                // Record the original name without following unknown symlinks.
                entries.add(new LegacyEntry(relative(child), null, false, "UNKNOWN_PRESERVED", null));
            }
        }
        entries.sort(Comparator.comparing(LegacyEntry::relativePath));
        LegacyInventory inventory = new LegacyInventory(1, Instant.now().toString(), entries);
        writeInventory(inventory);
        return inventory;
    }

    /**
     * Allows an operator to supply explicit ownership after the default non-destructive inventory.
     *
     * @param current inventory built so far
     * @param trustedRoots explicitly attributed roots
     * @return inventory extended with the recorded ownership
     * @throws IOException when the file system cannot be read or written
     */
    private LegacyInventory registerOwnership(
            LegacyInventory current, Map<String, Path> trustedRoots) throws IOException {
        if (trustedRoots.isEmpty()) {
            return current;
        }
        List<LegacyEntry> entries = new ArrayList<>(current.entries());
        Set<Path> suppliedPaths = new HashSet<>();
        for (var item : trustedRoots.entrySet()) {
            if (item.getKey() == null || item.getKey().isBlank()) {
                throw new IOException("Explicit legacy ownership requires a stable skill ID");
            }
            Path root = validateLegacyRoot(item.getValue());
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !suppliedPaths.add(root)) {
                throw new IOException("Duplicate or missing explicitly owned legacy skill root");
            }
            String relative = relative(root);
            for (LegacyEntry entry : entries) {
                if (
                        entry.trusted()
                        && (entry.relativePath().equals(relative) || item.getKey().equals(entry.skillId()))
                                && !(entry.relativePath().equals(relative) && item.getKey().equals(entry.skillId()))) {
                    throw new IOException("Legacy ownership conflicts with an existing declaration");
                }
            }
            boolean alreadyTrusted = entries.stream()
                    .anyMatch(entry -> entry.trusted() && entry.relativePath().equals(relative));
            if (!alreadyTrusted) {
                entries.removeIf(entry -> !entry.trusted() && entry.relativePath().equals(relative));
                entries.add(new LegacyEntry(relative, item.getKey(), true, "PRESERVED", null));
            }
        }
        entries.sort(Comparator.comparing(LegacyEntry::relativePath));
        LegacyInventory updated = new LegacyInventory(current.schemaVersion(), current.createdAt(), entries);
        writeInventory(updated);
        return updated;
    }

    /**
     * Inventories pre-FEAT-072 skill directories without moving anything.
     *
     * @return inventory of discovered legacy resources
     * @throws IOException when a trusted root cannot be read
     */
    public synchronized LegacyInventory inventory() throws IOException {
        return inventory(Map.of());
    }

    /**
     * Copy only a verified, explicitly owned root into staging; never move the original.
     *
     * @param skillId identifier owning the legacy root
     * @param stagingRoot round staging directory to copy into
     * @return staging directory holding the copied skill
     * @throws IOException when the file system cannot be read or written
     */
    public synchronized Path copyOwnedToStaging(String skillId, Path stagingRoot) throws IOException {
        store.requireOwner();
        store.snapshot();
        LegacyEntry selected = readInventory().entries().stream()
                .filter(entry -> entry.trusted() && Objects.equals(entry.skillId(), skillId)).findFirst()
                .orElseThrow(() -> new IOException("Legacy skill has no explicit ownership proof"));
        Path original = validateLegacyRoot(safety.resolveRelative(localRoot, selected.relativePath()));
        SkillPathSafety.SkillContent before = safety.inspectSkill(original);
        Path target = safety.requireUnder(store.managedRoot().resolve("staging"), stagingRoot);
        if (target.equals(store.managedRoot().resolve("staging")) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Legacy import requires a new staging subdirectory");
        }
        Files.createDirectories(target);
        try (var walk = Files.walk(original)) {
            for (Path source : walk.sorted().toList()) {
                safety.requireUnder(original, source);
                Path destination = safety.requireUnder(target, target.resolve(original.relativize(source)));
                if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(destination);
                } else if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(source, destination, StandardCopyOption.COPY_ATTRIBUTES);
                } else {
                    throw new IOException("Legacy import cannot follow links or special files");
                }
            }
        }
        if (
                !before.contentDigest().equals(safety.inspectSkill(target).contentDigest())
                || !before.contentDigest().equals(safety.inspectSkill(original).contentDigest())) {
            throw new IOException("Legacy skill changed while preparing verified import");
        }
        return target;
    }

    /**
     * Record takeover only after the new snapshot and Agent refresh have both succeeded.
     *
     * @param skillId identifier whose legacy root was taken over
     * @param agentRefreshVerified whether the refreshed agent registry was verified
     * @throws IOException when the file system cannot be read or written
     */
    public synchronized void confirmTakeover(String skillId, boolean agentRefreshVerified) throws IOException {
        store.requireOwner();
        if (
                !agentRefreshVerified
                || store.snapshot().records().stream().noneMatch(record -> Objects.equals(record.skillId(), skillId))) {
            throw new IOException("Legacy takeover requires a published skill and verified Agent refresh");
        }
        LegacyInventory current = readInventory();
        List<LegacyEntry> updated = new ArrayList<>();
        boolean found = false;
        for (LegacyEntry entry : current.entries()) {
            if (entry.trusted() && Objects.equals(entry.skillId(), skillId)) {
                updated.add(
                        new LegacyEntry(
                        entry.relativePath(), entry.skillId(), true, "TAKEN_OVER_ORIGINAL_KEPT",
                        store.snapshot().installedFingerprint()));
                found = true;
            } else {
                updated.add(entry);
            }
        }
        if (!found) {
            throw new IOException("Legacy skill has no explicit ownership proof");
        }
        writeInventory(new LegacyInventory(current.schemaVersion(), current.createdAt(), updated));
    }

    private LegacyInventory readInventory() throws IOException {
        safety.requireUnder(store.managedRoot(), inventoryFile);
        LegacyInventory inventory = JSON.readValue(inventoryFile.toFile(), LegacyInventory.class);
        if (inventory.schemaVersion() != 1) {
            throw new IOException("Unsupported legacy inventory schema");
        }
        for (LegacyEntry entry : inventory.entries()) {
            // Unknown entries may be symlinks, but they are recorded and never dereferenced.
            if (entry.trusted()) {
                validateLegacyRoot(safety.resolveRelative(localRoot, entry.relativePath()));
                continue;
            }
            if (entry.relativePath() == null || entry.relativePath().contains("/")
                    || entry.relativePath().contains("\\") || "..".equals(entry.relativePath())) {
                throw new IOException("Invalid unknown legacy inventory path");
            }
        }
        return inventory;
    }

    private Path validateLegacyRoot(Path path) throws IOException {
        Path root = safety.requireUnder(localRoot, path);
        if (root.equals(localRoot) || root.startsWith(store.managedRoot())) {
            throw new IOException("Legacy ownership cannot cover local-dir or the new managed tree");
        }
        return root;
    }

    private String relative(Path path) {
        return SkillPathSafety.portable(localRoot.relativize(path));
    }

    private void writeInventory(LegacyInventory inventory) throws IOException {
        Path temporary = safety.requireUnder(store.managedRoot(), inventoryFile.resolveSibling("legacy-inventory.tmp"));
        byte[] bytes = JSON.writeValueAsBytes(inventory);
        try (
                FileChannel file = FileChannel
                .open(
                temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                file.write(buffer);
            }
            file.force(true);
        }
        Files.move(temporary, inventoryFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public record LegacyEntry(
            String relativePath, String skillId, boolean trusted, String status, String adoptedFingerprint) {
    }

    public record LegacyInventory(int schemaVersion, String createdAt, List<LegacyEntry> entries) {
        public LegacyInventory {
            entries = List.copyOf(entries);
        }
    }
}
