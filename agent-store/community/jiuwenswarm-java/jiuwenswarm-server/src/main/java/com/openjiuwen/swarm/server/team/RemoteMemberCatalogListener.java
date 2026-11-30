/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.service.app.a2a.catalog.RemoteAgentCatalogChangedEvent;
import org.springframework.context.event.EventListener;

import java.util.Objects;

/** Keeps Team remote lifecycle state synchronized with agent-runtime discovery. */
final class RemoteMemberCatalogListener {
    private final RemoteMemberLifecycleManager lifecycle;

    RemoteMemberCatalogListener(RemoteMemberLifecycleManager lifecycle) {
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    }

    @EventListener
    public void onApplicationEvent(RemoteAgentCatalogChangedEvent event) {
        if (event == null || event.snapshot() == null) {
            return;
        }
        event.snapshot().entries().forEach(entry -> lifecycle.observe(entry.name()));
    }
}
