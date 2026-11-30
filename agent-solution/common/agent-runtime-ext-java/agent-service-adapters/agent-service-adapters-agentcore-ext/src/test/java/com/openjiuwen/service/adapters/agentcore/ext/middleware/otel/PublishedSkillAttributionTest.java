/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PreparedSkillPlan;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPathSafety;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Trajectory attribution must come from the published snapshot, so a skill name or version recorded
 * on a trajectory can always be traced back to content that was actually on disk.
 *
 * @since 2026-10-23
 */
class PublishedSkillAttributionTest {
    @TempDir
    Path root;

    @Test
    void publishedAddRemovalRebuildIndexWithoutScanning() throws Exception {
        var coordinator = new SkillPublicationCoordinator();
        try (var store = new SkillManifestStore(root, "test", coordinator)) {
            store.initialize();
            SkillDirectoryBridge.register(store.activeRoot());
            var resolver = new SkillAttributionResolver(0);
            assertThat(resolver.loadedSkillNames()).isEmpty();
            Path staged = store.createStaging("fixture").resolve("source");
            Files.createDirectories(staged);
            Files.writeString(staged.resolve("sKiLl.Md"), "---\ndescription: attribution\n---\ncontent\n");
            var safety = new SkillPathSafety();
            var content = safety.inspectSkill(staged);
            String key = safety.directoryKey("test", "id");
            String name = safety.localName("Attribution", key);
            var record = new LocalSkillRecord(
                    "test", "id", key, name, key + "/"
                    + name, "Attribution", content.description(), "v1", "package", content.contentDigest(),
                    content.skillMdMtime(), "2026-10-23T00:00:00Z", "hub");
            commit(store, coordinator, List.of(record), Map.of("id", staged));
            assertThat(resolver.loadedSkillNames()).containsExactly(name);
            assertThat(
                    resolver.resolve(store.activeRoot().resolve(record.relativePath()).resolve("script.sh").toString()))
                    .contains(name);
            Path ignored = store.createStaging("ignored").resolve("not-published");
            Files.createDirectories(ignored);
            Files.writeString(ignored.resolve("SKILL.md"), "---\ndescription: hidden\n---\n");
            assertThat(resolver.loadedSkillNames()).containsExactly(name);
            commit(store, coordinator, List.of(), Map.of());
            assertThat(resolver.loadedSkillNames()).isEmpty();
        } finally {
            SkillDirectoryBridge.clear();
        }
    }

    private static void commit(
            SkillManifestStore store, SkillPublicationCoordinator coordinator, List<LocalSkillRecord> records,
            Map<String, Path> staged) throws Exception {
        try (var permit = coordinator.awaitPublication(Duration.ofSeconds(2)).orElseThrow()) {
            store.commit(
                    new PreparedSkillPlan(
                    store.snapshot().revision(), new LocalSkillManifest(1, "test", 0, "prepared", 0, "", records),
                    staged), permit);
        }
    }
}
