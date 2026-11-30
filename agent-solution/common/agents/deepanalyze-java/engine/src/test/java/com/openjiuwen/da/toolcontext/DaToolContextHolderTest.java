/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.SessionContextHolder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * DaToolContextHolder 单元测试：线程窗口优先，工具线程上按 core 会话回查注册表。
 *
 * @since 0.1.3
 */
class DaToolContextHolderTest {
    private static final String SESSION_ID = "holder-session-1";
    private static final DaToolContext CONTEXT = new DaToolContext(SESSION_ID, "tenant-a", List.of("kb-1"));

    @AfterEach
    void tearDown() {
        DaToolContextHolder.clear();
        DaToolContextRegistry.unregister(SESSION_ID);
        SessionContextHolder.clearCurrentSession();
    }

    @Test
    void get_threadWindowSet_returnsWindowContext() {
        DaToolContextHolder.set(CONTEXT);

        assertThat(DaToolContextHolder.get()).contains(CONTEXT);
    }

    @Test
    void get_otherThreadWithCoreSessionBound_resolvesFromRegistry() {
        DaToolContextRegistry.register(CONTEXT);
        DaToolContextHolder.set(CONTEXT);

        Optional<DaToolContext> resolved = CompletableFuture.supplyAsync(() -> {
            SessionContextHolder.setCurrentSession(new AgentSession(SESSION_ID, Map.of(), null));
            try {
                return DaToolContextHolder.get();
            } finally {
                SessionContextHolder.clearCurrentSession();
            }
        }).join();

        assertThat(resolved).contains(CONTEXT);
    }

    @Test
    void get_otherThreadWithoutCoreSession_empty() {
        DaToolContextRegistry.register(CONTEXT);
        DaToolContextHolder.set(CONTEXT);

        Optional<DaToolContext> resolved = CompletableFuture.supplyAsync(DaToolContextHolder::get).join();

        assertThat(resolved).isEmpty();
    }

    @Test
    void get_coreSessionNotRegistered_empty() {
        SessionContextHolder.setCurrentSession(new AgentSession("unregistered-session", Map.of(), null));

        assertThat(DaToolContextHolder.get()).isEmpty();
    }
}
