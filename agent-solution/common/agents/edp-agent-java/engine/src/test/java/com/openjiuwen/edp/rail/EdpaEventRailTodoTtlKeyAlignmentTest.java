/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code EdpaEventRail#setTodoRedisTtl} 续期 key 与写入侧对齐契约测试
 * （draft-todo-ttl-key-mismatch-multi-instance 整改）。
 *
 * <p>Todo 键由 agent-core {@code KvTodoStorage#buildKey} 写入，经
 * {@code TenantKVStoreKeyResolver} 租户解析（多实例下带实例前缀）；续期侧必须以同一规则
 * 构造 key，否则 EXPIRE 恒 miss。无租户绑定时（单实例）解析为原键，key 逐字节不变。
 * 方法为 void，命中语义以替身记录的 expire 实际 key 与返回值断言（1=命中）。</p>
 *
 * @since 2026-09-23
 */
class EdpaEventRailTodoTtlKeyAlignmentTest {
    private static final String SESSION_ID = "s-001";
    private static final String TODO_KEY_SUFFIX = ":todo";

    private EdpaEventRail rail;
    private RecordingFakeClient client;

    @BeforeEach
    void setUp() {
        // FEAT-053：统一接口续期无本地降级，先注入内存测试替身
        client = new RecordingFakeClient();
        EdpaRedisAccess.install(client);
        rail = new EdpaEventRail(null, null, 3, 1.0);
        TenantContextHolder.clearCurrentTenant();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clearCurrentTenant();
        EdpaRedisAccess.uninstall();
    }

    /**
     * 反射调用私有续期方法。
     *
     * @param sessionId 会话 ID
     * @throws Exception 反射异常
     */
    private void invokeSetTodoRedisTtl(String sessionId) throws Exception {
        Method method = EdpaEventRail.class.getDeclaredMethod("setTodoRedisTtl", String.class);
        method.setAccessible(true);
        method.invoke(rail, sessionId);
    }

    @Test
    @DisplayName("多实例：绑定租户后续期命中写入侧带实例前缀的实际键")
    void refreshHitsTenantResolvedKeyUnderTenantContext() throws Exception {
        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("tenant-a").build());
        String writtenKey = "tenant-a:" + SESSION_ID + TODO_KEY_SUFFIX;
        client.set(writtenKey, "[]");

        invokeSetTodoRedisTtl(SESSION_ID);

        assertEquals(List.of(writtenKey), client.expireKeys);
        assertEquals(List.of(1L), client.expireReturns);
    }

    @Test
    @DisplayName("单实例：无租户绑定时续期 key 逐字节保持裸键")
    void refreshKeepsBareKeyWithoutTenantContext() throws Exception {
        String bareKey = SESSION_ID + TODO_KEY_SUFFIX;
        client.set(bareKey, "[]");

        invokeSetTodoRedisTtl(SESSION_ID);

        assertEquals(List.of(bareKey), client.expireKeys);
        assertEquals(List.of(1L), client.expireReturns);
    }

    @Test
    @DisplayName("多实例 miss：续期打向解析后的键，miss 是合法分支不抛异常")
    void refreshMissTargetsResolvedKeyWithoutThrowing() throws Exception {
        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("tenant-a").build());

        invokeSetTodoRedisTtl(SESSION_ID);

        assertEquals(List.of("tenant-a:" + SESSION_ID + TODO_KEY_SUFFIX), client.expireKeys);
        assertEquals(List.of(0L), client.expireReturns);
    }

    /**
     * 记录 expire 实际 key 与返回值的内存测试替身。
     */
    private static class RecordingFakeClient extends EdpaFakeRedisClient {
        private final List<String> expireKeys = new ArrayList<>();
        private final List<Long> expireReturns = new ArrayList<>();

        @Override
        public long expire(String key, long seconds) {
            long result = super.expire(key, seconds);
            expireKeys.add(key);
            expireReturns.add(result);
            return result;
        }
    }
}
