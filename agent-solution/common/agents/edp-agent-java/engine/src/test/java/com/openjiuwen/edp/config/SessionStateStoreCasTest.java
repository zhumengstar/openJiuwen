/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static com.openjiuwen.edp.config.SessionStateStore.BackendBinding.LOCAL;
import static com.openjiuwen.edp.config.SessionStateStore.BackendBinding.REDIS;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.APPLIED;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.CONFLICT;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.DUPLICATE;
import static com.openjiuwen.edp.config.SessionStateStore.CasOutcome.OUTCOME_UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

/**
 * Covers SessionStateStore compare-and-set outcomes on the unified Redis client (FEAT-053).
 *
 * <p>本地后端已移除：LOCAL 绑定参数仅保持调用链兼容（恒走统一 Redis 路径）。
 * fake client 经 {@link EdpaRedisAccess#install} 注入，eval 返回值驱动三态映射。</p>
 *
 * @since 2026-09-08
 */
class SessionStateStoreCasTest {
    @AfterEach
    void uninstallFakeClient() {
        EdpaRedisAccess.uninstall();
    }

    @Test
    void bindBackendIsDeterministicallyRedisAndLocalParamIsIgnored() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        assertEquals(REDIS, store.bindBackend());
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn(1L);
        String sid = UUID.randomUUID().toString();
        // LOCAL 绑定参数被忽略，恒走统一 Redis 路径
        assertEquals(APPLIED, store.compareAndSetPinned(sid, "call", LOCAL, null, "next"));
    }

    @Test
    void evalOutcomeMappingAppliesDuplicateConflictAndUnknown() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn(1L, 2L, 0L, null);
        String sid = UUID.randomUUID().toString();
        assertEquals(APPLIED, store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
        assertEquals(DUPLICATE, store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
        assertEquals(CONFLICT, store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
        assertEquals(OUTCOME_UNKNOWN, store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
    }

    @Test
    void evalInvalidOutcomeFailsFast() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        String sid = UUID.randomUUID().toString();
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn("garbage");
        assertThrows(IllegalStateException.class,
                () -> store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn(3L);
        assertThrows(IllegalStateException.class,
                () -> store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
    }

    @Test
    void casScriptKeepsAtomicTtlUpdateAndExpectedArgLayout() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn(1L);
        String sid = UUID.randomUUID().toString();
        store.compareAndSetPinned(sid, "call", REDIS, "expected-v1", "next-v2");
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(client).eval(script.capture(), keys.capture(), eq("call"), eq("present"), eq("expected-v1"),
                eq("next-v2"), eq("3600"));
        assertTrue(script.getValue().contains("HGET"));
        assertTrue(script.getValue().contains("HSET"));
        assertTrue(script.getValue().contains("EXPIRE"));
        assertEquals(List.of("edpa:session:" + sid + ":state"), keys.getValue());
    }

    @Test
    void pinnedDeleteUsesConditionalHdelScript() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        when(client.eval(anyString(), anyList(), any(String[].class))).thenReturn(1L, 0L, 2L);
        String sid = UUID.randomUUID().toString();
        assertEquals(APPLIED, store.removePinnedIfEquals(sid, "call", REDIS, "closed-v1"));
        assertEquals(CONFLICT, store.removePinnedIfEquals(sid, "call", REDIS, "closed-v0"));
        assertEquals(DUPLICATE, store.removePinnedIfEquals(sid, "call", REDIS, "closed-v2"));
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        verify(client).eval(script.capture(), anyList(), eq("call"), eq("closed-v1"));
        assertTrue(script.getValue().contains("HDEL"));
        assertThrows(IllegalArgumentException.class,
                () -> store.removePinnedIfEquals(sid, "call", REDIS, null));
    }

    @Test
    void storageFailurePropagatesInsteadOfFallingBack() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        when(client.eval(anyString(), anyList(), any(String[].class)))
                .thenThrow(new IllegalStateException("response lost after commit"));
        String sid = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,
                () -> store.compareAndSetPinned(sid, "call", REDIS, null, "next"));
        when(client.hget(anyString(), anyString())).thenThrow(new IllegalStateException("connection lost"));
        assertThrows(IllegalStateException.class, () -> store.readPinned(sid, "call", REDIS));
    }

    @Test
    void readPinnedDistinguishesAbsenceWithoutLosingAvailability() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        String sid = UUID.randomUUID().toString();
        when(client.hget("edpa:session:" + sid + ":state", "call")).thenReturn("value-v1").thenReturn(null);
        assertEquals("value-v1", store.readPinned(sid, "call", REDIS).value());
        assertTrue(store.readPinned(sid, "call", REDIS).available());
        assertNull(store.readPinned(sid, "call", REDIS).value());
        assertTrue(store.readPinned(sid, "call", REDIS).available());
    }

    @Test
    void stringAndSetOperationsUseUnifiedCommandsAndRefreshTtlOnRead() {
        RuntimeRedisClient client = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(client);
        SessionStateStore store = new SessionStateStore();
        String sid = UUID.randomUUID().toString();
        String hashKey = "edpa:session:" + sid + ":state";
        store.putString(sid, "f", "v");
        verify(client).hset(hashKey, "f", "v");
        verify(client).expire(hashKey, 3600L);

        when(client.hget(hashKey, "f")).thenReturn("v");
        assertEquals("v", store.getString(sid, "f", "default"));
        verify(client, org.mockito.Mockito.times(2)).expire(hashKey, 3600L);
        when(client.hget(hashKey, "missing")).thenReturn(null);
        assertEquals("default", store.getString(sid, "missing", "default"));

        String setKey = "edpa:session:" + sid + ":set:skippedToolCallIds";
        store.addToSet(sid, "skippedToolCallIds", "t1");
        verify(client).sadd(setKey, "t1");
        verify(client).expire(setKey, 3600L);
        when(client.sismember(setKey, "t1")).thenReturn(true);
        assertTrue(store.setContains(sid, "skippedToolCallIds", "t1"));
        verify(client, org.mockito.Mockito.times(2)).expire(setKey, 3600L);
        when(client.srem(setKey, "t2")).thenReturn(1L);
        assertTrue(store.removeFromSet(sid, "skippedToolCallIds", "t2"));

        store.clearSession(sid);
        verify(client).del(hashKey);
        verify(client).del(setKey);
        verify(client, never()).srem(setKey, "t1");
    }
}
