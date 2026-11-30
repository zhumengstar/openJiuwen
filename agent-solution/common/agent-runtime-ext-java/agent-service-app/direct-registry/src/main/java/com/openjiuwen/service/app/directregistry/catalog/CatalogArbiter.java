/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.DynamicQueryResult;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry-level arbiter merging the static catalog with the dynamic query
 * result: a valid dynamic value shadows the static entry, the upgrade window
 * never falls back to static, 404/no-dynamic-value falls back to static, and
 * an unavailable service degrades to its cache (or to static) without any
 * exception surfacing (FEAT-062 L2 §4.1 matrix, executed row by row).
 *
 * @since 0.1.4
 */
public class CatalogArbiter {
    /**
     * Merges the static entries with one dynamic query result, agentId by
     * agentId. Both inputs stay untouched; the merged list is a fresh view.
     *
     * @param staticEntries the permanently cached static entries
     * @param dynamic the dynamic query result, or null when discovery is disabled
     * @return the merged entries, sorted by agentId
     */
    public List<RemoteCatalogEntry> merge(List<RemoteCatalogEntry> staticEntries, DynamicQueryResult dynamic) {
        Map<String, RemoteCatalogEntry> merged = new LinkedHashMap<>();
        for (RemoteCatalogEntry entry : staticEntries) {
            merged.putIfAbsent(entry.agentId(), entry);
        }
        if (dynamic == null) {
            return List.copyOf(merged.values());
        }
        for (UnifiedRegistryDynamicSource.AgentDynamicState state : dynamic.states()) {
            applyState(merged, state);
        }
        return merged.values().stream()
                .sorted(Comparator.comparing(RemoteCatalogEntry::agentId))
                .toList();
    }

    private static void applyState(Map<String, RemoteCatalogEntry> merged,
            UnifiedRegistryDynamicSource.AgentDynamicState state) {
        if (state.state() == UnifiedRegistryDynamicSource.State.NOT_FOUND) {
            // Matrix row 6: no dynamic value keeps the static entry as the fallback.
            return;
        }
        if (state.entry() != null) {
            // Matrix rows 3/4/5/7: dynamic present and upgrade-window entries shadow static.
            merged.put(state.agentId(), state.entry());
        }
    }
}
