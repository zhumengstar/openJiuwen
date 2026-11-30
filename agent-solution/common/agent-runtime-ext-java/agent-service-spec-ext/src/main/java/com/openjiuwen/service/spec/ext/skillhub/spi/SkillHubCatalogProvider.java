/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.spi;

import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubCatalogEntry;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Catalog reconciliation SPI. Connection and credential settings belong to each adapter.
 *
 * @since 2026-10-23
 */
public interface SkillHubCatalogProvider {
    /**
     * Prepares the adapter for catalog requests.
     *
     * @param context local directory and callbacks shared with the sync lifecycle
     */
    void start(SkillHubAdapterContext context);

    /**
     * Verifies that the adapter still uses the credential perspective required by the catalog.
     *
     * <p>Implementations with optional authentication should fail before a public fallback
     * catalog can be mistaken for the authenticated catalog.
     */
    default void verifyAccess() {
    }

    /**
     * Fetches the whole visible catalog.
     *
     * @return validated listing; never partial
     */
    CatalogSnapshot fetchCatalog();

    /**
     * Recheck a missing ID before deletion; an error must never be converted to false.
     *
     * @param skillId identifier to recheck
     * @return true while the hub still lists the identifier
     */
    default boolean containsSkill(String skillId) {
        return fetchCatalog().entries().stream().anyMatch(entry -> entry.skillId().equals(skillId));
    }

    /**
     * Rechecks every missing identifier with one catalog listing before deletion.
     *
     * @param skillIds identifiers to recheck; an empty collection must not contact the hub
     * @return identifiers that the hub still lists
     */
    default Set<String> containsSkills(Collection<String> skillIds) {
        if (skillIds.isEmpty()) {
            return Set.of();
        }
        Set<String> listed = fetchCatalog().entries().stream()
                .map(SkillHubCatalogEntry::skillId)
                .collect(Collectors.toUnmodifiableSet());
        return skillIds.stream().filter(listed::contains).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Only {@code null} denotes latest. A non-null version is an exact, opaque pin.
     *
     * @param skillId identifier to resolve
     * @param requestedVersion exact pin, or null for the latest publication
     * @return resolved candidate, or null when the hub no longer lists it
     */
    SkillPackageCandidate fetchPackageMetadata(String skillId, String requestedVersion);

    /**
     * Download the same resolved candidate exclusively into the caller's staging directory.
     *
     * @param candidate candidate returned by metadata resolution
     * @param stagingDir exclusive staging directory
     * @return download outcome carrying the local path and digest
     */
    SkillDownloadResult download(SkillPackageCandidate candidate, Path stagingDir);

    /**
     * Idempotent; callers release every candidate in finally, including skipped downloads.
     *
     * @param candidate candidate to release, including skipped downloads
     */
    void releaseCandidate(SkillPackageCandidate candidate);

    /**
     * Verifies a downloaded package against its declared digest and layout.
     *
     * @param result download outcome to verify
     */
    void verify(SkillDownloadResult result);

    /**
     * Reports the optional hub features this adapter supports.
     *
     * @return capability flags
     */
    HubCapabilities capabilities();

    /**
     * Optionally registers a push source so the scheduler can react to hub changes instead of
     * polling.
     *
     * @param signal callback invoked when the hub reports a change
     * @return subscription handle, empty when the adapter only supports polling
     */
    default Optional<AutoCloseable> subscribe(Runnable signal) {
        return Optional.empty();
    }

    /**
     * Releases adapter resources; implementations must be idempotent.
     */
    void stop();
}
