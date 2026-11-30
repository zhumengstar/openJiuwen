/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.spi;

import java.util.List;
import java.util.Objects;

/**
 * Aggregated report from {@link com.openjiuwen.swarm.plugin.loader.JarPluginLoader#loadAll()}.
 *
 * <p>One {@link Entry} per plugin JAR found in the data directory, classified
 * by {@link Status}. A single failure does not affect other entries — by
 * design, mirroring {@code ExtensionManager.getLoadReport()}.
 *
 * @since 0.2.5
 */
public final class PluginLoadReport {

    public enum Status {LOADED, DEGRADED, FAILED}

    public record Entry(String pluginId, Status status, Origin origin, String diagnostic) {
        public Entry {
            Objects.requireNonNull(pluginId, "pluginId");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(origin, "origin");
            diagnostic = diagnostic == null ? "" : diagnostic;
        }
    }

    public enum Origin {BUNDLED, USER}

    private final List<Entry> entries;

    public PluginLoadReport(List<Entry> entries) {
        this.entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
    }

    public List<Entry> entries() {
        return entries;
    }

    public List<Entry> byStatus(Status status) {
        return entries.stream().filter(e -> e.status() == status).toList();
    }

    public boolean hasFailures() {
        return entries.stream().anyMatch(e -> e.status() == Status.FAILED);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** An immutable empty report. */
    public static PluginLoadReport emptyReport() {
        return new PluginLoadReport(List.of());
    }
}