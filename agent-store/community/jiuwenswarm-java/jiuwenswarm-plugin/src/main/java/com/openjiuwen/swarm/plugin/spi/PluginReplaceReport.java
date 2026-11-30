/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.spi;

import java.util.List;

/**
 * Result of a runtime plugin lifecycle change
 * ({@code PluginHost.replacePlugin(Path)} or
 * {@code PluginHost.installPlugin(Path)}).
 *
 * <p>{@link Status#REPLACED} is returned when an already-loaded plugin
 * is swapped for a new version of the same id: in-flight requests
 * continue on the old plugin, and after a successful replace new
 * consumers resolve the new plugin's slots. {@link Status#INSTALLED} is
 * returned when a JAR with a previously-unknown id is loaded into the
 * host; in that case {@link #oldVersion()} is {@code null} because no
 * prior version existed.
 *
 * @since 0.2.5
 */
public record PluginReplaceReport(
        String pluginId,
        String oldVersion,
        String newVersion,
        List<String> provides,
        Status status,
        String diagnostic) {

    /** Outcome of a plugin lifecycle change. */
    public enum Status {
        /** New plugin loaded, activated, and its slots provided (old plugin disposed if any). */
        REPLACED,
        /** First-time install: no prior plugin with this id was loaded. */
        INSTALLED,
        /** Rejected before any state change (unknown id, invalid JAR, concurrent change, host stopped). */
        REJECTED,
        /** New plugin failed to activate; the previous plugin was restored and keeps serving. */
        ROLLED_BACK,
        /**
         * Rollback itself failed: the plugin is unavailable until restart
         * or manual intervention. The diagnostic explains the state.
         */
        FAILED_UNRECOVERABLE
    }

    public static PluginReplaceReport rejected(String pluginId, String diagnostic) {
        return new PluginReplaceReport(pluginId, null, null, List.of(),
                Status.REJECTED, diagnostic);
    }

    public static PluginReplaceReport installed(String pluginId, String newVersion, List<String> provides) {
        return new PluginReplaceReport(pluginId, null, newVersion,
                provides == null ? List.of() : List.copyOf(provides),
                Status.INSTALLED, "");
    }
}
