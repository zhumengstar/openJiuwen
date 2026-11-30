/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.ExternalListFileLoader;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PreparedSkillPlan;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPathSafety;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncProperties;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

/**
 * Runtime access in published mode reads only the compliant cache: it never starts a provider,
 * never rewrites the manifest and keeps a source lease until the last business read finished.
 *
 * @since 2026-10-23
 */
class PublishedSkillHubRuntimeAccessTest {
    @TempDir
    Path temporary;

    @Test
    void exactPublishedPinReadWithoutProviderOrManifestChange() throws Exception {
        try (var harness = new Harness()) {
            harness.pin("older-opaque-version");
            var before = harness.store.snapshot();
            try (var source = harness.access.source("asset-1", null)) {
                assertThat(source.path()).isEqualTo(harness.publishedPath());
                assertThat(Files.readString(source.path().resolve("script.txt"))).isEqualTo("published bytes");
            }
            assertThat(harness.access.search("asset")).singleElement()
                    .satisfies(result -> assertThat(result.latestVersion()).isEqualTo("older-opaque-version"));
            assertThat(harness.store.snapshot()).isEqualTo(before);
        }
    }

    @Test
    void unsatisfiedPinRequestsLeavePublishedBytesUntouched() throws Exception {
        try (var harness = new Harness()) {
            var before = harness.store.snapshot();
            assertThatThrownBy(() -> harness.access.download("missing")).isInstanceOf(SkillHubException.class)
                    .hasMessageContaining("NOT_FOUND");
            harness.hub.setVisibleSkills(List.of("another-id"));
            assertThatThrownBy(() -> harness.access.download("asset-1")).isInstanceOf(SkillHubException.class)
                    .hasMessageContaining("ACCESS_DENIED");
            assertThat(harness.access.search("")).isEmpty();
            harness.hub.setVisibleSkills(List.of());
            harness.pin("new-pin-not-published");
            assertThatThrownBy(() -> harness.access.download("asset-1")).isInstanceOf(SkillHubException.class)
                    .hasMessageContaining("ACCESS_DENIED");
            assertThat(harness.store.snapshot()).isEqualTo(before);
            assertThat(Files.readString(harness.publishedPath().resolve("script.txt"))).isEqualTo("published bytes");
        }
    }

    @Test
    void invalidExternalRulesDenyAccessInsteadOfFallingBackToInline() throws Exception {
        try (var harness = new Harness()) {
            Path visible = temporary.resolve("visible.yaml");
            Files.writeString(visible, "[]");
            harness.hub.setVisibleSkillsFile(visible.toString());
            assertThatThrownBy(() -> harness.access.download("asset-1")).isInstanceOf(SkillHubException.class)
                    .hasMessageContaining("ACCESS_DENIED");
        }
    }

    @Test
    void sourceLeaseBlocksPublicationUntilLastRead() throws Exception {
        try (var harness = new Harness()) {
            var source = harness.access.source("asset-1", null);
            assertThat(harness.coordinator.awaitPublication(Duration.ofMillis(25))).isEmpty();
            assertThat(Files.readString(source.path().resolve("script.txt"))).isEqualTo("published bytes");
            var worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
            try {
                worker.submit(source::close).get(5, TimeUnit.SECONDS);
            } finally {
                worker.shutdownNow();
            }
            source.close();
            try (var permit = harness.coordinator.awaitPublication(Duration.ofSeconds(1)).orElseThrow()) {
                assertThat(permit).isNotNull();
            }
        }
    }

    @Test
    void activeInvocationCanRetainItsSourceAfterPublisherStartsWaiting() throws Exception {
        try (var harness = new Harness()) {
            var guard = new SkillInvocationGuard(timeout -> {
                try {
                    return harness.coordinator.acquireUsage(timeout);
                } catch (InterruptedException | TimeoutException failure) {
                    throw new IllegalStateException(failure);
                }
            }, Duration.ofSeconds(1));
            var invocation = guard.begin(new Object());
            var writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
            try {
                var published = writer.submit(() -> {
                    try (var permit = harness.coordinator.awaitPublication(Duration.ofSeconds(5)).orElseThrow()) {
                        return true;
                    }
                });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                boolean publisherWaiting = false;
                while (System.nanoTime() < deadline) {
                    try (var ignored = harness.coordinator.acquireUsage(Duration.ZERO)) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    } catch (TimeoutException expected) {
                        publisherWaiting = true;
                        break;
                    }
                }
                assertThat(publisherWaiting).isTrue();
                var source = harness.access.source("asset-1", invocation);
                invocation.close();
                assertThat(published.isDone()).isFalse();
                assertThat(Files.readString(source.path().resolve("script.txt"))).isEqualTo("published bytes");
                source.close();
                assertThat(published.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                invocation.close();
                writer.shutdownNow();
            }
        }
    }

    @Test
    void corruptPublishedSourceIsRejectedBeforePathIsReturned() throws Exception {
        try (var harness = new Harness()) {
            Files.writeString(harness.publishedPath().resolve("script.txt"), "tampered");
            assertThatThrownBy(() -> harness.access.download("asset-1")).isInstanceOf(SkillHubException.class)
                    .hasMessageContaining("CHECKSUM_MISMATCH");
            assertThat(harness.access.verify(harness.publishedPath())).isFalse();
        }
    }

    private final class Harness implements AutoCloseable {
        final SkillHubMiddlewareProperties hub = new SkillHubMiddlewareProperties();
        final SkillSyncProperties sync = new SkillSyncProperties();
        final SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        final SkillManifestStore store = new SkillManifestStore(temporary, "openjiuwen", coordinator);
        final SkillHubRuntimeAccess access;

        Harness() throws Exception {
            store.initialize();
            hub.setEnabled(true);
            hub.setLocalDir(temporary.toString());
            var safety = new SkillPathSafety();
            Path source = Files.createDirectories(store.createStaging("runtime-access-test").resolve("asset"));
            Files.writeString(
                    source.resolve("SKILL.md"), "---\ndescription:" + " Published"
                    + " description\n---\nInstructions\n");
            Files.writeString(source.resolve("script.txt"), "published bytes");
            var inspected = safety.inspectSkill(source);
            String key = safety.directoryKey("openjiuwen", "asset-1");
            String name = safety.localName("Published skill", key);
            var record = new LocalSkillRecord(
                    "openjiuwen", "asset-1", key, name, key + "/"
                    + name, "Published skill", inspected.description(), "older-opaque-version", "a".repeat(64),
                    inspected.contentDigest(), inspected.skillMdMtime(), "2026-10-23T00:00:00Z", "hub");
            var manifest = new LocalSkillManifest(1, "openjiuwen", 0, "candidate", 0, "", List.of(record));
            try (var permit = coordinator.awaitPublication(Duration.ofSeconds(1)).orElseThrow()) {
                store.commit(
                        new PreparedSkillPlan(store.snapshot().revision(), manifest, Map.of("asset-1", source)),
                        permit);
            }
            access = new SkillHubRuntimeAccess(hub, sync, store, coordinator, new ExternalListFileLoader());
            access.start();
        }

        Path publishedPath() {
            return store.snapshot().activeRoot().resolve(store.snapshot().records().get(0).relativePath());
        }

        void pin(String version) {
            var rule = new SkillSyncProperties.VersionRule();
            rule.setSkillId("asset-1");
            rule.setMode(SkillSyncProperties.Mode.PIN);
            rule.setVersion(version);
            sync.setVersionRules(List.of(rule));
        }

        @Override
        public void close() throws Exception {
            access.close();
            store.close();
        }
    }
}
