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

package com.openjiuwen.edp.assembly;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.rail.ExecutionLimitRail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * FEAT-042 多实例会话隔离 — Phase 2 测试。
 *
 * <p>验证 ExecutionLimitRail 和 SessionStateStore 在多实例 / 单实例模式下
 * 生成的 Redis key 格式正确区分，确保不同实例的会话状态彼此隔离。</p>
 */
@DisplayName("T-11: 实例会话隔离 — Redis key 格式区分")
class InstanceSessionIsolationTest {
    @Test
    @DisplayName("ExecutionLimitRail 多实例 key 包含实例段")
    void executionLimitRail_multiInstance_keyContainsInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig(), "code-assistant");
        String key = invokePrivateMethod(rail, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:toolcount:code-assistant:conv-123", key);
    }

    @Test
    @DisplayName("ExecutionLimitRail 单实例 key 无实例段（逐字节不变）")
    void executionLimitRail_singleInstance_keyHasNoInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig());
        String key = invokePrivateMethod(rail, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:toolcount:conv-123", key);
    }

    @Test
    @DisplayName("ExecutionLimitRail 同 sid 不同实例生成不同 key")
    void executionLimitRail_sameSid_differentInstances_differentKeys()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        ExecutionLimitRail alphaRail = new ExecutionLimitRail(new ActRuleConfig(), "alpha");
        ExecutionLimitRail betaRail = new ExecutionLimitRail(new ActRuleConfig(), "beta");
        String alphaKey = invokePrivateMethod(alphaRail, "redisKey", "same-sid").orElse(null);
        String betaKey = invokePrivateMethod(betaRail, "redisKey", "same-sid").orElse(null);
        assertNotEquals(alphaKey, betaKey);
        assertTrue(alphaKey.contains("alpha:"));
        assertTrue(betaKey.contains("beta:"));
    }

    @Test
    @DisplayName("SessionStateStore 多实例 key 包含实例段")
    void sessionStateStore_multiInstance_keyContainsInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore store = new SessionStateStore("code-assistant");
        String key = invokePrivateMethod(store, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:session:code-assistant:conv-123:state", key);
    }

    @Test
    @DisplayName("SessionStateStore 单实例 key 无实例段")
    void sessionStateStore_singleInstance_keyHasNoInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore store = new SessionStateStore();
        String key = invokePrivateMethod(store, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:session:conv-123:state", key);
    }

    @Test
    @DisplayName("SessionStateStore 多实例 set key 包含实例段")
    void sessionStateStore_multiInstance_setKeyContainsInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore store = new SessionStateStore("data-assistant");
        String key = invokePrivateMethod(store, "redisSetKey", "conv-123", "tools").orElse(null);
        assertEquals("edpa:session:data-assistant:conv-123:set:tools", key);
    }

    @Test
    @DisplayName("SessionStateStore 同 sid 不同实例生成不同 key")
    void sessionStateStore_sameSid_differentInstances_differentKeys()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore alphaStore = new SessionStateStore("alpha");
        SessionStateStore betaStore = new SessionStateStore("beta");
        String alphaKey = invokePrivateMethod(alphaStore, "redisKey", "same-sid").orElse(null);
        String betaKey = invokePrivateMethod(betaStore, "redisKey", "same-sid").orElse(null);
        assertNotEquals(alphaKey, betaKey);
        assertTrue(alphaKey.contains("alpha:"));
        assertTrue(betaKey.contains("beta:"));
    }

    @Test
    @DisplayName("三路径全隔离 — ExecutionLimitRail 与 SessionStateStore key 互不相同且均含实例段")
    void sessionIsolation_threePaths_allKeysIsolated()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig(), "gamma");
        SessionStateStore store = new SessionStateStore("gamma");
        String railKey = invokePrivateMethod(rail, "redisKey", "async-conv").orElse(null);
        String storeKey = invokePrivateMethod(store, "redisKey", "async-conv").orElse(null);

        assertEquals("edpa:toolcount:gamma:async-conv", railKey);
        assertEquals("edpa:session:gamma:async-conv:state", storeKey);

        assertNotEquals(railKey, storeKey);
        assertTrue(railKey.contains("gamma:"));
        assertTrue(storeKey.contains("gamma:"));
    }

    /**
     * 通过反射调用对象上的私有方法（参数均为 String 类型）。
     *
     * @param obj        目标对象
     * @param methodName 方法名
     * @param args       方法参数
     * @return 方法返回值
     * @throws NoSuchMethodException 方法不存在
     * @throws IllegalAccessException 反射访问受限
     * @throws InvocationTargetException 反射调用目标异常
     */
    private Optional<String> invokePrivateMethod(Object obj, String methodName, String... args)
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        Class<?>[] paramTypes = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            paramTypes[i] = String.class;
        }
        Method method = obj.getClass().getDeclaredMethod(methodName, paramTypes);
        method.setAccessible(true);
        Object result = method.invoke(obj, (Object[]) args);
        if (result instanceof String) {
            return Optional.of((String) result);
        }
        return Optional.empty();
    }
}
