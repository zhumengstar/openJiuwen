/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter.fixtures;

/**
 * Minimal {@code ToolCard}-shaped stub used by the
 * {@code InterfaceCodeHelpers} tests. Exposes {@code getId} and
 * {@code getName} so the reflection-based helpers resolve cleanly.
 */
public class StubToolCard {

    private final String id;
    private final String name;

    public StubToolCard(String id, String name) {
        this.id = id;
        this.name = name;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }
}
