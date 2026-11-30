/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Pre-FEAT-072 directories are inventoried without being moved, and only explicitly owned roots are
 * imported into staging.
 *
 * @since 2026-10-23
 */
class LegacyLayoutMigratorTest {
    @TempDir
    Path temporary;

    @Test
    void acceptsExplicitOwnershipAndKeepsUnclaimedFiles() throws Exception {
        Path legacy = SkillManifestStoreTest.skill(temporary.resolve("old-root"), "legacy");
        Path business = Files.createDirectories(temporary.resolve("business-skills"));
        Files.writeString(business.resolve("keep.txt"), "business-owned");
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            LegacyLayoutMigrator migrator = new LegacyLayoutMigrator(store);
            var initial = migrator.inventory();
            assertTrue(initial.entries().stream().noneMatch(LegacyLayoutMigrator.LegacyEntry::trusted));
            assertThrows(
                    IOException.class,
                    () -> migrator
                            .copyOwnedToStaging("a", store.createStaging("before-declaration").resolve("imported")));
            var updated = migrator.inventory(Map.of("a", legacy));
            assertEquals(initial.createdAt(), updated.createdAt());
            assertEquals(
                    1, updated.entries().stream().filter(entry -> "old-root".equals(entry.relativePath())).count());
            assertTrue(
                    updated.entries().stream()
                    .anyMatch(
                    entry -> "old-root".equals(entry.relativePath()) && entry.trusted()
                    && "a".equals(entry.skillId())));
            assertTrue(
                    updated.entries().stream()
                    .anyMatch(entry -> "business-skills".equals(entry.relativePath()) && !entry.trusted()));
            // A new migrator must observe the persisted declaration, not an in-memory merge.
            LegacyLayoutMigrator reloaded = new LegacyLayoutMigrator(store);
            Path imported = reloaded
                    .copyOwnedToStaging("a", store.createStaging("after-declaration").resolve("imported"));
            assertEquals(new SkillPathSafety().contentDigest(legacy), new SkillPathSafety().contentDigest(imported));
            assertEquals(updated, reloaded.inventory(Map.of("a", legacy)));
            assertEquals("business-owned", Files.readString(business.resolve("keep.txt")));
            assertTrue(Files.exists(legacy.resolve("SKILL.md")));
        }
    }

    @Test
    void conflictingLateOwnershipCannotOverwritePersistedDeclarations() throws Exception {
        Path first = SkillManifestStoreTest.skill(temporary.resolve("first"), "first");
        Path second = SkillManifestStoreTest.skill(temporary.resolve("second"), "second");
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            LegacyLayoutMigrator migrator = new LegacyLayoutMigrator(store);
            migrator.inventory();
            var declared = migrator.inventory(Map.of("a", first));
            assertThrows(IOException.class, () -> migrator.inventory(Map.of("b", first)));
            assertThrows(IOException.class, () -> migrator.inventory(Map.of("a", second)));
            assertEquals(declared, new LegacyLayoutMigrator(store).inventory());
            assertTrue(Files.exists(first.resolve("SKILL.md")));
            assertTrue(Files.exists(second.resolve("SKILL.md")));
        }
    }

    @Test
    void inventoriesUnknownResourcesAndImportsOwnedRoots() throws Exception {
        Path legacy = SkillManifestStoreTest.skill(temporary.resolve("0123456789abcdef/old-archive"), "legacy");
        Path business = Files.createDirectories(temporary.resolve("business-skills"));
        Files.writeString(business.resolve("keep.txt"), "business-owned");
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            LegacyLayoutMigrator migrator = new LegacyLayoutMigrator(store);
            var inventory = migrator.inventory(Map.of("a", legacy));
            assertTrue(
                    inventory.entries().stream()
                    .anyMatch(entry -> "business-skills".equals(entry.relativePath()) && !entry.trusted()));
            assertEquals("business-owned", Files.readString(business.resolve("keep.txt")));
            assertTrue(Files.exists(legacy.resolve("SKILL.md")));
            Path staging = store.createStaging("migration");
            Path imported = migrator.copyOwnedToStaging("a", staging.resolve("imported"));
            assertEquals(new SkillPathSafety().contentDigest(legacy), new SkillPathSafety().contentDigest(imported));
            assertThrows(IOException.class, () -> migrator.copyOwnedToStaging("unknown", staging.resolve("unknown")));
            assertThrows(IOException.class, () -> migrator.confirmTakeover("a", false));
            SkillManifestStoreTest.commit(
                    store, coordinator, List.of(SkillManifestStoreTest.record("a", imported)), Map.of("a", imported));
            migrator.confirmTakeover("a", true);
            assertTrue(Files.exists(legacy.resolve("SKILL.md")));
            assertEquals("business-owned", Files.readString(business.resolve("keep.txt")));
            assertEquals(
                    "TAKEN_OVER_ORIGINAL_KEPT",
                    migrator.inventory().entries().stream().filter(entry -> "a".equals(entry.skillId())).findFirst()
                    .orElseThrow().status());
        }
    }
}
