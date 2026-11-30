/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubCatalogEntry;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/** Two independent local service/store instances; this is not a deployed multi-replica test. */
class SkillIndependentStoresConvergenceTest {
    @TempDir
    Path root;

    @Test
    void delayedInstanceConvergesAfterAddReplaceDelete() throws Exception {
        var remote = new AtomicReference<Map<String,
                PackageBytes>>(
                catalog(
                "alpha", new PackageBytes("v1", "alpha before"), "retired", new PackageBytes("v1", "retired before")));
        try (
                var first = new Instance("instance-first", root.resolve("first"), remote); var delayed = new Instance(
                "instance-delayed", root.resolve("delayed"), remote)) {
            SkillSyncReport initialFirst = first.sync();
            SkillSyncReport initialDelayed = delayed.sync();
            assertIndependentInitialState(first, delayed, initialFirst, initialDelayed);

            remote.set(
                    catalog(
                    "alpha", new PackageBytes("v2", "alpha after"), "added", new PackageBytes("v1", "added after")));
            var acceptedDelayed = blockDelayedSync(delayed);
            SkillSyncReport advancedFirst = advanceFirstInstance(first);
            assertDelayedInstanceIsBehind(delayed, initialDelayed, advancedFirst);

            delayed.adapter.releaseCatalog.countDown();
            SkillSyncReport converged = delayed.await();
            assertInstancesConverged(first, delayed, advancedFirst, acceptedDelayed, converged);
        }
    }

    private static void assertIndependentInitialState(
            Instance first, Instance delayed, SkillSyncReport initialFirst, SkillSyncReport initialDelayed) {
        assertThat(initialFirst.installedFingerprint()).hasSize(64)
                .isEqualTo(initialDelayed.installedFingerprint());
        assertThat(first.store.activeRoot()).isNotEqualTo(delayed.store.activeRoot());
        assertThat(initialFirst.commitId()).isNotEqualTo(initialDelayed.commitId());
    }

    private static SkillSyncService.RequestResult blockDelayedSync(Instance delayed) throws InterruptedException {
        delayed.adapter.catalogEntered = new CountDownLatch(1);
        delayed.adapter.releaseCatalog = new CountDownLatch(1);
        var accepted = delayed.service.requestSync(SkillSyncService.TriggerSource.MANUAL);
        assertThat(accepted.status()).isEqualTo(202);
        assertThat(delayed.adapter.catalogEntered.await(5, TimeUnit.SECONDS)).isTrue();
        return accepted;
    }

    private static SkillSyncReport advanceFirstInstance(Instance first) throws Exception {
        SkillSyncReport advanced = first.sync();
        assertThat(advanced.result()).isEqualTo("SUCCESS");
        assertThat(advanced.added()).containsExactly("added");
        assertThat(advanced.replaced()).containsExactly("alpha");
        assertThat(advanced.removed()).containsExactly("retired");
        assertThat(advanced.instanceId()).isEqualTo("instance-first");
        assertThat(advanced.applicationScope()).isEqualTo("LOCAL_DIRECTORY_PUBLICATION");
        return advanced;
    }

    private static void assertDelayedInstanceIsBehind(
            Instance delayed, SkillSyncReport initialDelayed, SkillSyncReport advancedFirst) throws Exception {
        assertThat(delayed.service.report().running().instanceId()).isEqualTo("instance-delayed");
        assertThat(delayed.store.snapshot().installedFingerprint()).isEqualTo(initialDelayed.installedFingerprint())
                .isNotEqualTo(advancedFirst.installedFingerprint());
        assertThat(readScript(delayed.store.snapshot(), "alpha")).isEqualTo("alpha before\n");
        assertThat(delayed.store.snapshot().records()).extracting(LocalSkillRecord::skillId)
                .containsExactly("alpha", "retired");
    }

    private static void assertInstancesConverged(
            Instance first, Instance delayed, SkillSyncReport advancedFirst,
            SkillSyncService.RequestResult acceptedDelayed, SkillSyncReport converged) throws Exception {
        assertThat(converged.result()).isEqualTo("SUCCESS");
        assertThat(converged.instanceId()).isEqualTo("instance-delayed");
        assertThat(converged.syncId()).isEqualTo(acceptedDelayed.syncId()).isNotEqualTo(advancedFirst.syncId());
        assertThat(converged.installedFingerprint()).isEqualTo(advancedFirst.installedFingerprint());
        assertThat(converged.configurationFingerprint()).isEqualTo(advancedFirst.configurationFingerprint());
        assertThat(converged.commitId()).isNotEqualTo(advancedFirst.commitId());
        assertThat(contentDigests(first.store.snapshot())).isEqualTo(contentDigests(delayed.store.snapshot()));
        assertThat(readScript(first.store.snapshot(), "alpha")).isEqualTo("alpha after\n")
                .isEqualTo(readScript(delayed.store.snapshot(), "alpha"));
        assertThat(readScript(first.store.snapshot(), "added")).isEqualTo("added after\n")
                .isEqualTo(readScript(delayed.store.snapshot(), "added"));
        assertThat(first.store.snapshot().records()).extracting(LocalSkillRecord::skillId)
                .containsExactly("added", "alpha");
        assertThat(delayed.store.snapshot().records()).extracting(LocalSkillRecord::skillId)
                .containsExactly("added", "alpha");
        assertThat(first.adapter.candidates).isEmpty();
        assertThat(delayed.adapter.candidates).isEmpty();
    }

    private static Map<String, String> contentDigests(PublishedSkillSnapshot snapshot) {
        return snapshot.records().stream()
                .collect(Collectors.toMap(LocalSkillRecord::skillId, LocalSkillRecord::contentDigest));
    }

    private static String readScript(PublishedSkillSnapshot snapshot, String id) throws Exception {
        LocalSkillRecord record = snapshot.records().stream().filter(item -> item.skillId().equals(id)).findFirst()
                .orElseThrow();
        return Files.readString(snapshot.activeRoot().resolve(record.relativePath()).resolve("run.sh"));
    }

    private static Map<String,
            PackageBytes> catalog(String firstId, PackageBytes first, String secondId, PackageBytes second) {
        var map = new LinkedHashMap<String, PackageBytes>();
        map.put(firstId, first);
        map.put(secondId, second);
        return Collections.unmodifiableMap(map);
    }

    private static final class Instance implements AutoCloseable {
        private final CatalogAdapter adapter;
        private final SkillManifestStore store;
        private final SkillSyncService service;

        private Instance(
                String instanceId, Path directory, AtomicReference<Map<String, PackageBytes>> remote) throws Exception {
            var hub = new SkillHubMiddlewareProperties();
            hub.setType("convergence-fixture");
            hub.setLocalDir(directory.toString());
            var coordinator = new SkillPublicationCoordinator();
            adapter = new CatalogAdapter(remote);
            store = new SkillManifestStore(directory, hub.getType(), coordinator);
            store.initialize();
            service = new SkillSyncService(
                    instanceId, hub, new SkillSyncProperties(), adapter, store, coordinator, new HubRequestBackoff(),
                    new ExternalListFileLoader());
            service.startAccepting();
        }

        private SkillSyncReport sync() throws Exception {
            assertThat(service.requestSync(SkillSyncService.TriggerSource.MANUAL).status()).isEqualTo(202);
            return await();
        }

        private SkillSyncReport await() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (service.report().running() != null && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
            assertThat(service.report().running()).isNull();
            return service.report().lastCompleted();
        }

        @Override
        public void close() throws Exception {
            if (adapter.releaseCatalog != null) {
                adapter.releaseCatalog.countDown();
            }
            try {
                service.close();
            } finally {
                store.close();
            }
        }
    }

    private record PackageBytes(String version, String script) {
        private String markdown() {
            return "---\nname: ignored\ndescription: " + script + "\n---\nInstructions\n";
        }

        private String checksum() {
            try {
                return HexFormat.of()
                        .formatHex(
                        MessageDigest.getInstance("SHA-256")
                        .digest((markdown() + script).getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private static final class CatalogAdapter implements SkillHubCatalogProvider {
        private final AtomicReference<Map<String, PackageBytes>> remote;
        private final Map<String, PackageBytes> candidates = new ConcurrentHashMap<>();
        private volatile CountDownLatch catalogEntered;
        private volatile CountDownLatch releaseCatalog;

        private CatalogAdapter(AtomicReference<Map<String, PackageBytes>> remote) {
            this.remote = remote;
        }

        @Override
        public void start(SkillHubAdapterContext context) {
        }

        @Override
        public CatalogSnapshot fetchCatalog() {
            if (catalogEntered != null) {
                catalogEntered.countDown();
            }
            try {
                if (releaseCatalog != null && !releaseCatalog.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test catalog delay exceeded its bound");
                }
            } catch (InterruptedException interrupted) {
                // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
                throw new IllegalStateException(interrupted);
            }
            List<SkillHubCatalogEntry> entries = remote.get().entrySet().stream()
                    .map(
                    item -> new SkillHubCatalogEntry(
                    item.getKey(), item.getKey(), "fixture", item.getValue().version(),
                    List.of(item.getValue().version()))).toList();
            return new CatalogSnapshot(
                    entries, CatalogSnapshot.Consistency.OBSERVED, null,
                    new CatalogSnapshot.Validation(1, entries.size(), entries.size(), true));
        }

        @Override
        public boolean containsSkill(String id) {
            return remote.get().containsKey(id);
        }

        @Override
        public SkillPackageCandidate fetchPackageMetadata(String id, String version) {
            PackageBytes bytes = remote.get().get(id);
            String token = UUID.randomUUID().toString();
            candidates.put(token, bytes);
            return new SkillPackageCandidate(id, version, bytes.version(), bytes.checksum(), null, token);
        }

        @Override
        public SkillDownloadResult download(SkillPackageCandidate candidate, Path staging) {
            PackageBytes bytes = candidates.get(candidate.candidateToken());
            try {
                Path directory = Files.createDirectories(staging.resolve("package"));
                Files.writeString(directory.resolve("SKILL.md"), bytes.markdown());
                Files.writeString(directory.resolve("run.sh"), bytes.script() + "\n");
                return new SkillDownloadResult(directory, bytes.version(), bytes.checksum(), 100);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public void releaseCandidate(SkillPackageCandidate candidate) {
            candidates.remove(candidate.candidateToken());
        }

        @Override
        public void verify(SkillDownloadResult result) {
        }

        @Override
        public HubCapabilities capabilities() {
            return new HubCapabilities(true, true, true, true, false);
        }

        @Override
        public void stop() {
        }
    }
}
