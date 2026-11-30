/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSnapshot;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.DynamicQueryResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;

/**
 * Composite catalog source: the static entries merged with the dynamic query
 * result through entry-level arbitration (FEAT-062 L2 §4.8). Degradation is
 * expressed inside the snapshot content only — the dynamic source never throws
 * on unavailability, so {@link #load()} surfaces no expected failure.
 *
 * <p>The snapshot version is monotonic and content-stable: unchanged merged
 * content returns the same version, changed content increases it, and the
 * first load always assigns version 1.</p>
 *
 * @since 0.1.4
 */
public class CompositeRemoteCatalogSource implements RemoteCatalogSource {
    private static final Logger log = LoggerFactory.getLogger(CompositeRemoteCatalogSource.class);

    private final StaticCatalogSource staticSource;

    private final UnifiedRegistryDynamicSource dynamicSource;

    private final CatalogArbiter arbiter;

    private List<RemoteCatalogEntry> lastEntries = null;

    private long version;

    /**
     * Constructs the composite source; a null dynamic source means the pure
     * static catalog (discovery switch off).
     *
     * @param staticSource the static catalog source
     * @param dynamicSource the unified-registry dynamic source, or null when discovery is disabled
     * @param arbiter the entry-level arbiter
     */
    public CompositeRemoteCatalogSource(StaticCatalogSource staticSource,
            UnifiedRegistryDynamicSource dynamicSource, CatalogArbiter arbiter) {
        this.staticSource = staticSource;
        this.dynamicSource = dynamicSource;
        this.arbiter = arbiter;
    }

    @Override
    public RemoteCatalogSnapshot load() {
        List<RemoteCatalogEntry> merged = arbiter.merge(staticSource.entries(), queryDynamic().orElse(null));
        return new RemoteCatalogSnapshot(nextVersion(merged), merged);
    }

    /**
     * Closes the static source and, when present, the dynamic source.
     */
    @Override
    public void close() {
        close(staticSource);
        close(dynamicSource);
    }

    private Optional<DynamicQueryResult> queryDynamic() {
        if (dynamicSource == null) {
            return Optional.empty();
        }
        return Optional.of(dynamicSource.query());
    }

    private synchronized long nextVersion(List<RemoteCatalogEntry> merged) {
        if (lastEntries != null && merged.equals(lastEntries)) {
            return version;
        }
        version++;
        lastEntries = merged;
        log.debug("Remote catalog content changed, assigned snapshot version {}", version);
        return version;
    }

    private void close(StaticCatalogSource source) {
        if (source != null) {
            source.close();
        }
    }

    private void close(UnifiedRegistryDynamicSource source) {
        if (source != null) {
            source.close();
        }
    }
}
