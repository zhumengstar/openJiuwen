/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubCloseables;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * Sole owner of disk, adapter and scheduling lifecycles in hosted and regular execution.
 *
 * @since 2026-10-23
 */
public final class SkillHubLifecycleCoordinator {
    private final SkillManifestStore store;
    private final SkillHubCatalogProvider catalog;
    private final SkillSyncService sync;
    private final SkillSyncScheduler scheduler;
    private final String type;
    private final Path localDir;
    private AutoCloseable subscription;
    private boolean started;
    private boolean stopped;

    public SkillHubLifecycleCoordinator(
            SkillManifestStore store, SkillHubCatalogProvider catalog, SkillSyncService sync,
            SkillSyncScheduler scheduler, String type, Path localDir) {
        this.store = store;
        this.catalog = catalog;
        this.sync = sync;
        this.scheduler = scheduler;
        this.type = type;
        this.localDir = localDir;
    }

    /**
     * Starts store, catalog adapter and sync service in dependency order and runs the startup
     * round.
     */
    public synchronized void start() {
        if (started) {
            return;
        }
        if (stopped) {
            throw new IllegalStateException("SkillHub lifecycle has stopped");
        }
        boolean adapterStarted = false;
        try {
            store.initialize();
            new LegacyLayoutMigrator(store).inventory();
            SkillDirectoryBridge.register(store.activeRoot());
            catalog.start(new SkillHubAdapterContext(type, localDir));
            adapterStarted = true;
            if (!catalog.capabilities().catalogListing()) {
                throw new IllegalArgumentException("SkillHub adapter cannot list a catalog");
            }
            sync.onCompletion(scheduler::completed);
            subscription = catalog.subscribe(() -> sync.requestSync(SkillSyncService.TriggerSource.SIGNAL))
                    .orElse(null);
            sync.startAccepting();
            started = true;
            if (sync.requestSync(SkillSyncService.TriggerSource.STARTUP).status() != 202) {
                throw new IllegalStateException("SkillHub startup synchronization was not accepted");
            }
        } catch (IOException | RuntimeException ex) {
            stopped = true;
            scheduler.close();
            sync.close();
            if (adapterStarted) {
                catalog.stop();
            }
            try {
                store.close();
            } catch (IOException closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw new IllegalStateException("SkillHub lifecycle initialization failed", ex);
        }
    }

    /**
     * Stops the same resources in reverse order; safe to call more than once.
     */
    public synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        scheduler.close();
        if (subscription != null) {
            // No transport or credential details may reach the log, so the failure is dropped here.
            SkillHubCloseables.closeQuietly(subscription);
        }
        sync.close();
        if (started) {
            catalog.stop();
        }
        try {
            store.close();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
