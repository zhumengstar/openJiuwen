/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.filter;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubCatalogEntry;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Round preparation and publication: partial commits, checksum and rate-limit failures,
 * metadata-only commits, concurrent triggers and the reported phase timings.
 *
 * @since 2026-10-23
 */
class SkillSyncServiceTest {
    @TempDir
    Path dir;

    @Test
    void installsAndUsesExactPinEvenWhenCatalogClaimsOneVersion() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "new");
            harness.pin("one", "older");
            var report = harness.run();
            assertThat(report.result()).isEqualTo("SUCCESS");
            assertThat(harness.store.snapshot().records().get(0).resolvedVersion()).isEqualTo("older");
            assertThat(harness.adapter.requests).containsExactly("one:older");
            assertThat(harness.adapter.released).isEqualTo(1);
            assertThat(report.generation()).isEqualTo(1);
            assertThat(report.items()).singleElement().satisfies(item -> {
                assertThat(item.targetVersion()).isEqualTo("older");
                assertThat(item.appliedVersion()).isEqualTo("older");
                assertThat(item.changeReason()).isEqualTo("ADDED");
                assertThat(item.validationMode()).isEqualTo("PACKAGE_SHA256");
            });
            assertThat(report.configurationFingerprint()).hasSize(64);
            assertThat(report.phaseDurationMillis()).containsKeys("CONFIG", "CATALOG", "PACKAGE", "DRAIN", "COMMIT");
        }
    }

    @Test
    void sameChecksumUpdatesOnlyMetadataAndReleasesSkippedCandidate() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            var initial = harness.run();
            harness.adapter.skills.put("one", "v2");
            var next = harness.run();
            assertThat(next.result()).isEqualTo("SUCCESS");
            assertThat(next.metadataOnly()).containsExactly("one");
            assertThat(next.generation()).isEqualTo(initial.generation());
            assertThat(next.manifestRevision()).isGreaterThan(initial.manifestRevision());
            assertThat(harness.adapter.downloads).isEqualTo(1);
            assertThat(harness.adapter.released).isEqualTo(2);
        }
    }

    @Test
    void sameVersionChangedChecksumRepublishesAndBumpsMtime() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.adapter.packageMtime = FileTime.fromMillis(1_000);
            var initial = harness.run();
            LocalSkillRecord before = harness.record("one");
            Path published = harness.store.activeRoot().resolve(before.relativePath()).resolve("SKILL.md");
            assertThat(Files.readString(published)).contains("Instructions");
            harness.adapter.checksums.put("one", "b".repeat(64));
            harness.adapter.instructions.put("one", "Changed instructions at the same version");

            var report = harness.run();

            LocalSkillRecord after = harness.record("one");
            assertThat(report.result()).isEqualTo("SUCCESS");
            assertThat(report.replaced()).containsExactly("one");
            assertThat(report.metadataOnly()).isEmpty();
            assertThat(report.generation()).isEqualTo(initial.generation() + 1);
            assertThat(report.manifestRevision()).isGreaterThan(initial.manifestRevision());
            assertThat(after.resolvedVersion()).isEqualTo(before.resolvedVersion());
            assertThat(after.packageChecksum()).isEqualTo("b".repeat(64));
            assertThat(after.contentDigest()).isNotEqualTo(before.contentDigest());
            assertThat(after.skillMdMtime()).isGreaterThan(before.skillMdMtime());
            assertThat(Files.getLastModifiedTime(published).toMillis()).isEqualTo(after.skillMdMtime());
            assertThat(Files.readString(published)).contains("Changed instructions at the same version");
            assertThat(harness.store.loadAndValidate()).isEqualTo(harness.store.snapshot());
            assertThat(harness.adapter.downloads).isEqualTo(2);
            assertThat(harness.adapter.released).isEqualTo(2);
            assertThat(report.items()).singleElement().satisfies(item -> {
                assertThat(item.targetVersion()).isEqualTo("v1");
                assertThat(item.appliedVersion()).isEqualTo("v1");
                assertThat(item.changeReason()).isEqualTo("CONTENT_CHANGED");
            });
        }
    }

    @ParameterizedTest
    @EnumSource(LastDownloadFailure.class)
    void systemicFailureAtLastDownloadDiscardsPreparedPlan(
            LastDownloadFailure fault) throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.adapter.skills.put("removed", "v1");
            harness.run();
            PublishedSkillSnapshot before = harness.store.snapshot();
            String oldManifest = Files.readString(harness.store.managedRoot().resolve("manifest.json"));
            Map<String, String> oldBytes = activeBytes(harness.store);
            harness.adapter.checksums.put("one", "b".repeat(64));
            harness.adapter.instructions.put("one", "Prepared replacement must not publish");
            harness.adapter.skills.remove("removed");
            harness.adapter.skills.put("two", "v1");
            harness.adapter.skills.put("last", "v1");
            harness.adapter.downloadFailures.put("last", fault.exception());

            var report = harness.run();

            assertThat(report.result()).isEqualTo("FAILED");
            assertThat(report.committed()).isFalse();
            assertThat(report.failureStage()).isEqualTo("PACKAGE");
            assertThat(report.failureReason()).isEqualTo(fault.exception().category().name());
            assertThat(report.added()).isEmpty();
            assertThat(report.replaced()).isEmpty();
            assertThat(report.removed()).isEmpty();
            assertThat(harness.store.snapshot()).isEqualTo(before);
            assertThat(harness.store.loadAndValidate()).isEqualTo(before);
            assertThat(Files.readString(harness.store.managedRoot().resolve("manifest.json"))).isEqualTo(oldManifest);
            assertThat(activeBytes(harness.store)).containsExactlyEntriesOf(oldBytes);
            assertThat(harness.adapter.downloadOrder).containsExactly("one", "removed", "one", "two", "last");
            assertThat(harness.adapter.released).isEqualTo(5);
            try (var staging = Files.list(harness.store.managedRoot().resolve("staging"))) {
                assertThat(staging.toList()).isEmpty();
            }
        }
    }

    @Test
    void checksumFailureRetainsOldPackageAndCommitsPartial() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            PublishedSkillSnapshot before = harness.store.snapshot();
            LocalSkillRecord old = harness.record("one");
            Path oldFile = harness.store.activeRoot().resolve(old.relativePath()).resolve("SKILL.md");
            String oldBytes = Files.readString(oldFile);
            harness.adapter.skills.put("one", "v2");
            harness.adapter.checksums.put("one", "b".repeat(64));
            harness.adapter.downloadChecksums.put("one", "c".repeat(64));
            harness.adapter.instructions.put("one", "Rejected package instructions");
            harness.adapter.skills.put("two", "v1");

            var report = harness.run();

            assertThat(report.result()).isEqualTo("PARTIAL");
            assertThat(report.committed()).isTrue();
            assertThat(report.added()).containsExactly("two");
            assertThat(report.replaced()).isEmpty();
            assertThat(report.failedItems()).singleElement().satisfies(item -> {
                assertThat(item.skillId()).isEqualTo("one");
                assertThat(item.category()).isEqualTo(SkillHubErrorCategory.CHECKSUM_MISMATCH);
                assertThat(item.appliedVersion()).isEqualTo("v1");
            });
            assertThat(harness.record("one")).isEqualTo(old);
            assertThat(Files.readString(oldFile)).isEqualTo(oldBytes);
            assertThat(harness.store.snapshot().records()).extracting(LocalSkillRecord::skillId)
                    .containsExactly("one", "two");
            assertThat(report.generation()).isEqualTo(before.generation() + 1);
            assertThat(harness.store.loadAndValidate()).isEqualTo(harness.store.snapshot());
            assertThat(harness.adapter.released).isEqualTo(3);
        }
    }

    @Test
    void recheckPresentMemberIsRetainedWhileAdditionCommits() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            LocalSkillRecord old = harness.record("one");
            Path oldFile = harness.store.activeRoot().resolve(old.relativePath()).resolve("SKILL.md");
            String oldBytes = Files.readString(oldFile);
            harness.adapter.skills.remove("one");
            harness.adapter.recheckResults.put("one", true);
            harness.adapter.skills.put("two", "v1");

            var report = harness.run();

            assertThat(report.result()).isEqualTo("PARTIAL");
            assertThat(report.committed()).isTrue();
            assertThat(report.removed()).isEmpty();
            assertThat(report.added()).containsExactly("two");
            assertThat(report.failedItems()).singleElement().satisfies(item -> {
                assertThat(item.skillId()).isEqualTo("one");
                assertThat(item.reason()).isEqualTo("CATALOG_CHANGED");
            });
            assertThat(harness.adapter.rechecks).containsExactly("one");
            assertThat(harness.record("one")).isEqualTo(old);
            assertThat(Files.readString(oldFile)).isEqualTo(oldBytes);
            assertThat(harness.store.snapshot().records()).extracting(LocalSkillRecord::skillId)
                    .containsExactly("one", "two");
            assertThat(harness.store.loadAndValidate()).isEqualTo(harness.store.snapshot());
            assertThat(harness.adapter.released).isEqualTo(2);
        }
    }

    @Test
    void lastPackageRateLimitLeavesPublishedSetUntouched() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            var old = harness.store.snapshot();
            harness.adapter.skills.put("two", "v1");
            harness.adapter.skills.put("three", "v1");
            harness.adapter.failures.put(
                    "three",
                    new SkillHubException(
                    SkillHubErrorCategory.DOWNLOAD_FAILED, "RATE_LIMIT", null, 429, Duration.ofSeconds(60)));
            var report = harness.run();
            assertThat(report.result()).isEqualTo("FAILED");
            assertThat(report.committed()).isFalse();
            assertThat(harness.store.snapshot()).isEqualTo(old);
            for (var source : SkillSyncService.TriggerSource.values()) {
                assertThat(harness.service.requestSync(source).status()).isEqualTo(429);
            }
            assertThat(harness.adapter.released).isEqualTo(3);
        }
    }

    @Test
    void failedPinRetainsOldWithoutLatestFallbackAndOtherSkillCanCommit() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            harness.pin("one", "absent");
            harness.adapter.failures.put("one", new SkillHubException(SkillHubErrorCategory.NOT_FOUND, "PIN_MISSING"));
            harness.adapter.skills.put("two", "v2");
            var report = harness.run();
            assertThat(report.result()).isEqualTo("PARTIAL");
            assertThat(harness.store.snapshot().records()).extracting(LocalSkillRecord::resolvedVersion)
                    .containsExactly("v1", "v2");
            assertThat(harness.adapter.requests).containsExactlyInAnyOrder("one:null", "one:absent", "two:null");
        }
    }

    @Test
    void removalGuardBlocksAllDeletionsButAllowsAddition() throws Exception {
        try (var harness = new Harness()) {
            harness.settings.setMaxRemovalsPerSync(1);
            harness.adapter.skills.put("one", "v1");
            harness.adapter.skills.put("two", "v1");
            harness.run();
            harness.adapter.skills.clear();
            harness.adapter.skills.put("three", "v1");
            var report = harness.run();
            assertThat(report.result()).isEqualTo("PARTIAL");
            assertThat(report.removalBlocked()).containsExactlyInAnyOrder("one", "two");
            assertThat(harness.store.snapshot().records()).hasSize(3);
        }
    }

    @Test
    void excludedPinnedMemberIsDeletedAndRemoteMissingIdsAreRechecked() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.adapter.skills.put("two", "v1");
            harness.run();
            harness.pin("one", "v1");
            harness.hub.setVisibleSkills(List.of("two"));
            var report = harness.run();
            assertThat(report.removed()).containsExactly("one");
            assertThat(harness.store.snapshot().records()).extracting(LocalSkillRecord::skillId).containsExactly("two");
            harness.hub.setVisibleSkills(List.of());
            harness.adapter.skills.clear();
            report = harness.run();
            assertThat(report.removed()).containsExactly("two");
            assertThat(harness.adapter.rechecks).containsExactly("two");
        }
    }

    @Test
    void remoteMissingIdsUseOneBatchRecheck() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.adapter.skills.put("two", "v1");
            harness.run();
            int listingsBefore = harness.adapter.listings;
            harness.adapter.skills.clear();

            var report = harness.run();

            assertThat(report.removed()).containsExactlyInAnyOrder("one", "two");
            assertThat(harness.adapter.rechecks).containsExactlyInAnyOrder("one", "two");
            assertThat(harness.adapter.listings).isEqualTo(listingsBefore + 1);
            assertThat(harness.adapter.rechecks).hasSize(2);
            assertThat(harness.adapter.batchRechecks).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void invalidVersionRulesKeepSourceAndReadableReasonInReport() throws Exception {
        try (var harness = new Harness()) {
            Path invalid = dir.resolve("wrapped-rules.yml");
            harness.settings.setVersionRulesFile(invalid.toString());
            Files.writeString(invalid, "rules:\n  - skill-id: x\n    mode: LATEST\n");

            var report = harness.run();

            assertThat(report.result()).isEqualTo("FAILED");
            assertThat(report.failureStage()).isEqualTo("CONFIG");
            assertThat(report.failureReason()).isEqualTo("CONFIG_INVALID_VERSION_RULES");
            assertThat(report.failureDetail()).contains(invalid.toString())
                    .contains("rule source must be a list");
            assertThat(report.versionRules().kind()).isEqualTo("FILE");
            assertThat(report.versionRules().path()).isEqualTo(invalid.toString());
        }
    }

    @Test
    void singleFlightOccupiesBeforeDispatchAndReportDoesNotFetch() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.block = new CountDownLatch(1);
            var accepted = harness.service.requestSync(SkillSyncService.TriggerSource.MANUAL);
            assertThat(accepted.status()).isEqualTo(202);
            assertThat(harness.service.requestSync(SkillSyncService.TriggerSource.STARTUP).status()).isEqualTo(409);
            int count = harness.adapter.listings;
            assertThat(harness.service.report().running().syncId()).isEqualTo(accepted.syncId());
            harness.service.report();
            assertThat(harness.adapter.listings).isLessThanOrEqualTo(count + 1);
            harness.adapter.block.countDown();
            harness.await();
        }
    }

    @Test
    void publisherDrainTimeoutKeepsOldDirectories() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            var snapshot = harness.store.snapshot();
            harness.adapter.skills.put("two", "v1");
            harness.settings.setPublicationDrainTimeout(Duration.ofMillis(30));
            try (var usage = harness.coordinator.acquireUsage()) {
                var report = harness.run();
                assertThat(report.result()).isEqualTo("FAILED");
                assertThat(report.failureStage()).isEqualTo("DRAIN");
                assertThat(report.failureReason()).isEqualTo("DRAIN_TIMEOUT");
                assertThat(harness.store.snapshot()).isEqualTo(snapshot);
            }
        }
    }

    @Test
    void allMetadataCandidatesArePrecheckedAboveFifty() throws Exception {
        try (var harness = new Harness()) {
            for (int i = 0; i < 55; i++) {
                harness.adapter.skills.put("skill" + i, "v1");
            }
            harness.run();
            harness.adapter.requests.clear();
            harness.run();
            assertThat(harness.adapter.requests).hasSize(55);
            assertThat(harness.adapter.downloads).isEqualTo(55);
            assertThat(harness.adapter.released).isEqualTo(110);
        }
    }

    @Test
    void metadataConcurrencyIsBoundedAndSystemicFailureStopsNewWindows() throws Exception {
        try (var harness = new Harness()) {
            for (int i = 0; i < 6; i++) {
                harness.adapter.skills.put("skill" + i, "v1");
            }
            harness.adapter.metadataEntered = new CountDownLatch(2);
            harness.adapter.metadataGate = new CountDownLatch(1);
            harness.adapter.failures.put("skill1", new SkillHubException(SkillHubErrorCategory.AUTH_FAILED, "AUTH"));
            assertThat(harness.service.requestSync(SkillSyncService.TriggerSource.MANUAL).status()).isEqualTo(202);
            assertThat(harness.adapter.metadataEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(harness.adapter.metadataInFlight.get()).isEqualTo(2);
            harness.adapter.metadataGate.countDown();
            var report = harness.await();
            assertThat(report.result()).isEqualTo("FAILED");
            assertThat(harness.adapter.requests).hasSize(2);
            assertThat(harness.adapter.downloads).isZero();
            assertThat(harness.adapter.released).isEqualTo(1);
        }
    }

    @Test
    void revokedCredentialKeepsPublishedSkillsBeforeCatalog() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            var snapshot = harness.store.snapshot();
            int listings = harness.adapter.listings;
            harness.adapter.skills.clear();
            harness.adapter.accessFailure = new SkillHubException(SkillHubErrorCategory.AUTH_FAILED, "revoked");
            var report = harness.run();
            assertThat(report.result()).isEqualTo("FAILED");
            assertThat(report.failureStage()).isEqualTo("CATALOG");
            assertThat(report.failureReason()).isEqualTo("AUTH_FAILED");
            assertThat(harness.store.snapshot()).isEqualTo(snapshot);
            assertThat(harness.adapter.listings).isEqualTo(listings);
            assertThat(harness.adapter.rechecks).isEmpty();
        }
    }

    @Test
    void externalRulesFailureDoesNotAccessHubOrDiscardPublishedSnapshot() throws Exception {
        try (var harness = new Harness()) {
            harness.adapter.skills.put("one", "v1");
            harness.run();
            var snapshot = harness.store.snapshot();
            int listings = harness.adapter.listings;
            Path rules = dir.resolve("visible.yaml");
            Files.writeString(rules, "[]");
            harness.hub.setVisibleSkillsFile(rules.toString());
            var report = harness.run();
            assertThat(report.failureStage()).isEqualTo("CONFIG");
            assertThat(report.failureReason()).isEqualTo("CONFIG_INVALID_VISIBLE_RULES");
            assertThat(report.failureDetail()).contains(rules.toString())
                    .contains("visible skills file must not be empty");
            assertThat(report.visibleSkills().kind()).isEqualTo("FILE");
            assertThat(report.visibleSkills().path()).isEqualTo(rules.toString());
            assertThat(harness.store.snapshot()).isEqualTo(snapshot);
            assertThat(harness.adapter.listings).isEqualTo(listings);
        }
    }

    private static Map<String, String> activeBytes(SkillManifestStore store) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        try (var paths = Files.walk(store.activeRoot())) {
            for (Path path : paths.sorted().toList()) {
                result.put(
                        store.activeRoot().relativize(path).toString(), Files.isDirectory(path) ? "DIRECTORY"
                        : Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
            }
        }
        return result;
    }

    private final class Harness implements AutoCloseable {
        final SkillHubMiddlewareProperties hub = new SkillHubMiddlewareProperties();
        final SkillSyncProperties settings = new SkillSyncProperties();
        final FakeAdapter adapter = new FakeAdapter();
        final SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        final SkillManifestStore store;
        final SkillSyncService service;

        Harness() throws Exception {
            hub.setType("test");
            hub.setLocalDir(dir.toString());
            store = new SkillManifestStore(dir, "test", coordinator);
            store.initialize();
            service = new SkillSyncService(
                    "instance-test", hub, settings, adapter, store, coordinator, new HubRequestBackoff(),
                    new ExternalListFileLoader());
            service.startAccepting();
        }

        void pin(String id, String version) {
            var rule = new SkillSyncProperties.VersionRule();
            rule.setSkillId(id);
            rule.setMode(SkillSyncProperties.Mode.PIN);
            rule.setVersion(version);
            settings.setVersionRules(List.of(rule));
        }

        LocalSkillRecord record(String id) {
            return store.snapshot().records().stream().filter(record -> record.skillId().equals(id)).findFirst()
                    .orElseThrow();
        }

        SkillSyncReport run() throws Exception {
            assertThat(service.requestSync(SkillSyncService.TriggerSource.MANUAL).status()).isEqualTo(202);
            return await();
        }

        SkillSyncReport await() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (service.report().running() != null && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(service.report().running()).isNull();
            return service.report().lastCompleted();
        }

        @Override
        public void close() throws Exception {
            if (adapter.block != null) {
                adapter.block.countDown();
            }
            if (adapter.metadataGate != null) {
                adapter.metadataGate.countDown();
            }
            service.close();
            store.close();
        }
    }

    private enum LastDownloadFailure {
        AUTHENTICATION, ACCESS_DENIED, RATE_LIMIT, SERVER_500, SERVER_503, TIMEOUT;

        SkillHubException exception() {
            return switch (this) {
                case AUTHENTICATION -> new SkillHubException(
                        SkillHubErrorCategory.AUTH_FAILED, "AUTH", null, 401, null);
                case ACCESS_DENIED -> new SkillHubException(
                        SkillHubErrorCategory.ACCESS_DENIED, "DENIED", null, 403, null);
                case RATE_LIMIT -> new SkillHubException(
                        SkillHubErrorCategory.DOWNLOAD_FAILED, "RATE_LIMIT", null, 429, Duration.ofSeconds(60));
                case SERVER_500 -> new SkillHubException(
                        SkillHubErrorCategory.DOWNLOAD_FAILED, "SERVER", null, 500, null);
                case SERVER_503 -> new SkillHubException(
                        SkillHubErrorCategory.DOWNLOAD_FAILED, "UNAVAILABLE", null, 503, null);
                case TIMEOUT -> new SkillHubException(
                        SkillHubErrorCategory.CONNECT_FAILED, "REQUEST_TIMEOUT",
                        new HttpTimeoutException("Test deadline"));
            };
        }
    }

    private static final class FakeAdapter implements SkillHubCatalogProvider {
        final Map<String, String> skills = new LinkedHashMap<>();
        final Map<String, SkillHubException> failures = new HashMap<>();
        final Map<String, SkillHubException> downloadFailures = new HashMap<>();
        final Map<String, String> checksums = new HashMap<>();
        final Map<String, String> downloadChecksums = new HashMap<>();
        final Map<String, String> instructions = new HashMap<>();
        final Map<String, Boolean> recheckResults = new HashMap<>();
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        final List<String> rechecks = new ArrayList<>();
        final List<String> downloadOrder = new ArrayList<>();
        FileTime packageMtime;
        int released;
        int downloads;
        volatile int listings;
        volatile int batchRechecks;
        volatile CountDownLatch block;
        volatile CountDownLatch metadataEntered;
        volatile CountDownLatch metadataGate;
        volatile SkillHubException accessFailure;
        final AtomicInteger metadataInFlight = new AtomicInteger();

        @Override
        public void start(SkillHubAdapterContext context) {
        }

        @Override
        public void verifyAccess() {
            if (accessFailure != null) {
                throw accessFailure;
            }
        }

        @Override
        public CatalogSnapshot fetchCatalog() {
            listings++;
            try {
                if (block != null) {
                    block.await();
                }
            } catch (InterruptedException ex) {
                // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
                throw new IllegalStateException(ex);
            }
            var entries = skills.entrySet().stream()
                    .map(
                    e -> new SkillHubCatalogEntry(e.getKey(), e.getKey(), "desc", e.getValue(), List.of(e.getValue())))
                    .toList();
            return new CatalogSnapshot(
                    entries, CatalogSnapshot.Consistency.OBSERVED, null,
                    new CatalogSnapshot.Validation(1, entries.size(), entries.size(), true));
        }

        @Override
        public Set<String> containsSkills(Collection<String> ids) {
            batchRechecks++;
            rechecks.addAll(ids);
            return ids.stream().filter(id -> recheckResults.getOrDefault(id, skills.containsKey(id)))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        @Override
        public SkillPackageCandidate fetchPackageMetadata(String id, String version) {
            requests.add(id + ":" + version);
            metadataInFlight.incrementAndGet();
            try {
                if (metadataEntered != null) {
                    metadataEntered.countDown();
                }
                if (metadataGate != null) {
                    metadataGate.await();
                }
                if (failures.containsKey(id)) {
                    throw failures.get(id);
                }
                return new SkillPackageCandidate(
                        id, version, version == null ? skills.get(id)
                        : version, checksums.getOrDefault(id, "a".repeat(64)), null, UUID.randomUUID().toString());
            } catch (InterruptedException failure) {
                // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
                throw new IllegalStateException(failure);
            } finally {
                metadataInFlight.decrementAndGet();
            }
        }

        @Override
        public SkillDownloadResult download(SkillPackageCandidate candidate, Path staging) {
            downloads++;
            downloadOrder.add(candidate.skillId());
            if (downloadFailures.containsKey(candidate.skillId())) {
                throw downloadFailures.get(candidate.skillId());
            }
            try {
                Path root = Files.createDirectories(staging.resolve("package"));
                Path skillMd = root.resolve("SKILL.md");
                Files.writeString(
                        skillMd, "---\nname: arbitrary\ndescription: test" + " description\n---\n"
                        + instructions.getOrDefault(candidate.skillId(), "Instructions") + "\n");
                if (packageMtime != null) {
                    Files.setLastModifiedTime(skillMd, packageMtime);
                }
                return new SkillDownloadResult(
                        root, candidate.resolvedVersion(),
                        downloadChecksums.getOrDefault(candidate.skillId(), candidate.checksumSha256()), 100);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public void releaseCandidate(SkillPackageCandidate candidate) {
            released++;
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
