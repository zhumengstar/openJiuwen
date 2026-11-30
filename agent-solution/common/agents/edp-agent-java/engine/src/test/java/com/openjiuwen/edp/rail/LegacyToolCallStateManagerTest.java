/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import static com.openjiuwen.edp.config.SessionStateStore.BackendBinding.LOCAL;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.APPLIED;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.CONFLICT;
import static com.openjiuwen.edp.rail.LegacyToolCallStateManager.Effect.END;
import static com.openjiuwen.edp.rail.LegacyToolCallStateManager.Effect.NONE;
import static com.openjiuwen.edp.rail.LegacyToolCallStateManager.Effect.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.SessionStateStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Concurrent claim and retry coverage for {@link LegacyToolCallStateManager}.
 *
 * <p>FEAT-053：CAS 经统一接口 {@code eval} 执行，测试以
 * {@link EdpaFakeRedisClient}（等价 Java 语义、单一监视器原子）驱动三态与并发竞争。</p>
 *
 * @since 2026-09-08
 */
class LegacyToolCallStateManagerTest {
    @BeforeEach
    void installFakeClient() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallFakeClient() {
        EdpaRedisAccess.uninstall();
    }

    private LegacyToolCallStateManager.CallKey key() {
        return new LegacyToolCallStateManager.CallKey(UUID.randomUUID().toString(), "request", "call");
    }

    @Test
    void concurrentClaimsHaveOneWinnerAndRetryCannotBeClosedByOldAttempt() throws Exception {
        SessionStateStore store = new SessionStateStore();
        var manager = new LegacyToolCallStateManager(store);
        var key = key();
        var pool = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            List<Callable<LegacyToolCallStateManager.Transition>> actions = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                actions.add(() -> manager.tryOpenLegacyCall(new LegacyToolCallStateManager.OpenCall().key(key)
                        .binding(LOCAL).expected(null).retry(0).tool("call_mcp").intent("i").description("d")
                        .waiting(false)));
            }
            int starts = 0;
            for (var result : pool.invokeAll(actions)) {
                if (result.get().effect() == START) {
                    starts++;
                }
            }
            assertEquals(1, starts);
        } finally {
            pool.shutdownNow();
        }
        var first = manager.read(key, LOCAL).orElseThrow();
        assertEquals(END, manager.tryCloseLegacyCall(key, LOCAL, first, null).effect());
        assertEquals(NONE, manager.tryCloseLegacyCall(key, LOCAL, first, null).effect());
        var closed = manager.read(key, LOCAL).orElseThrow();
        assertEquals(CONFLICT,
        manager.tryOpenLegacyCall(open(key, closed, 0, "call_mcp")).outcome());
        var retry = manager.tryOpenLegacyCall(open(key, closed, 1, "call_mcp"));
        assertEquals(START, retry.effect());
        assertNotEquals(first.attemptId(), retry.state().attemptId());
        assertEquals(NONE, manager.tryCloseLegacyCall(key, LOCAL, first, null).effect());
        var retryClosed = manager.tryCloseLegacyCall(key, LOCAL, retry.state(), null);
        assertEquals(END, retryClosed.effect());
        assertEquals(APPLIED, manager.removeClosed(key, LOCAL, retryClosed.state()));
        assertEquals(java.util.Optional.empty(), manager.read(key, LOCAL));
    }

    @Test
    void waitingCannotCloseAndResumeIsExclusiveAcrossStoreInstances() {
        SessionStateStore store = new SessionStateStore();
        SessionStateStore other = new SessionStateStore();
        var manager = new LegacyToolCallStateManager(store);
        var second = new LegacyToolCallStateManager(other);
        var key = key();
        var open = manager.tryOpenLegacyCall(new LegacyToolCallStateManager.OpenCall().key(key).binding(LOCAL)
                .expected(null).retry(0).tool("call_subagent").intent("i").description("d").waiting(false));
        var waiting = manager.markWaitingDelegate(key, LOCAL, open.state());
        assertEquals(APPLIED, waiting.outcome());
        assertEquals(NONE, waiting.effect());
        assertEquals(NONE, manager.tryCloseLegacyCall(key, LOCAL, waiting.state(), null).effect());
        assertEquals(CONFLICT,
        manager.tryResumeDelegate(key, LOCAL, waiting.state(), "client_tool", "owner").outcome());
        var resume = second.tryResumeDelegate(key, LOCAL, second.read(key, LOCAL).orElseThrow(), "a2a_delegate",
                "owner");
        assertEquals(APPLIED, resume.outcome());
        assertEquals(CONFLICT,
        manager.tryResumeDelegate(key, LOCAL, waiting.state(), "a2a_delegate", "other").outcome());
        assertEquals(CONFLICT, manager.tryCloseLegacyCall(key, LOCAL, resume.state(), "other").outcome());
        assertEquals(END, manager.tryCloseLegacyCall(key, LOCAL, resume.state(), "owner").effect());
        assertEquals(open.state().attemptId(), resume.state().attemptId());
    }

    @Test
    void structuralIdentityAndNewRequestsAreIndependent() {
        var a = new LegacyToolCallStateManager.CallKey("sid", "a:b", "c");
        var b = new LegacyToolCallStateManager.CallKey("sid", "a", "b:c");
        assertNotEquals(a.field(), b.field());
        SessionStateStore store = new SessionStateStore();
        var manager = new LegacyToolCallStateManager(store);
        assertEquals(START, manager.tryOpenLegacyCall(open(a, null, 0, "same")).effect());
        assertEquals(START, manager.tryOpenLegacyCall(open(b, null, 0, "same")).effect());
    }

    private static LegacyToolCallStateManager.OpenCall open(LegacyToolCallStateManager.CallKey key,
            LegacyToolCallState expected, int retry, String tool) {
        return new LegacyToolCallStateManager.OpenCall().key(key).binding(LOCAL).expected(expected).retry(retry)
                .tool(tool).intent("").description("").waiting(false);
    }
}
