/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * EdpaExtHandler.buildKvStoreConfig() 单元测试（FEAT-053：统一接口实例注入）。
 *
 * <p>验证 agent-core KV 存储配置的正确构建：
 * <ul>
 *   <li>conf 携带统一装配的 {@link RuntimeRedisClient} 实例（redis_client 键）</li>
 *   <li>conf 不再包含任何 Jedis 直连键（host/port/password/cluster 等已随自建直连删除）</li>
 *   <li>统一装配未生效时 fail-fast（EDPA-REDIS-CLIENT-UNAVAILABLE），不再回落 file 存储</li>
 * </ul>
 *
 * @since 2026-09-18
 */
class EdpaExtHandlerBuildKvStoreConfigTest {
    private RuntimeRedisClient fakeClient;

    @BeforeEach
    void setUp() {
        fakeClient = mock(RuntimeRedisClient.class);
        EdpaRedisAccess.install(fakeClient);
    }

    @AfterEach
    void tearDown() {
        EdpaRedisAccess.uninstall();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeBuildKvStoreConfig() throws Exception {
        Method m = EdpaExtHandler.class.getDeclaredMethod("buildKvStoreConfig");
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(null);
    }

    @Test
    void unifiedClientInjected_confCarriesOnlyRedisClient() throws Exception {
        Map<String, Object> result = invokeBuildKvStoreConfig();
        assertNotNull(result);
        assertEquals("redis", result.get("type"));

        @SuppressWarnings("unchecked")
        Map<String, Object> conf = (Map<String, Object>) result.get("conf");
        assertNotNull(conf);
        assertEquals(1, conf.size());
        assertSame(fakeClient, conf.get("redis_client"));
        assertFalse(conf.containsKey("host"));
        assertFalse(conf.containsKey("port"));
        assertFalse(conf.containsKey("password"));
        assertFalse(conf.containsKey("cluster"));
    }

    // 统一装配在位时配置确定性非空（todoStorageType 恒为 kv，不再依赖连接键回落 file）
    @Test
    void clientInstalled_configNeverEmpty() throws Exception {
        Map<String, Object> result = invokeBuildKvStoreConfig();
        assertNotNull(result);
        assertFalse(result.isEmpty());
        assertEquals("redis", result.get("type"));
    }

    // 统一装配缺失 fail-fast（FEAT-053 §3.4；反射调用包装为 InvocationTargetException）
    @Test
    void missingClient_failsFast() throws Exception {
        EdpaRedisAccess.uninstall();
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                this::invokeBuildKvStoreConfig);
        assertTrue(thrown.getCause() instanceof IllegalStateException,
                "cause should be IllegalStateException but was " + thrown.getCause());
        assertTrue(thrown.getCause().getMessage().contains("EDPA-REDIS-CLIENT-UNAVAILABLE"));
    }
}
