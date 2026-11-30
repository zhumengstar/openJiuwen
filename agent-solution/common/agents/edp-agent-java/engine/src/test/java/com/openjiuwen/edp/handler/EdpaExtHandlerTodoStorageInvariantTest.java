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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.TodoStorageFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;

/**
 * 启动不变量测试.
 *
 * <p>背景：EDPA 的 todo 数据端到端走统一 Redis KV，原
 * {@code todoStorageType} 的 "file" 分支不可达，workspace 下 .todo 文件机制
 * 已作为死代码整体删除。唯一已知的回退文件路径是 core SPI 未加载 "kv"
 * provider —— 此时 core TaskPlanningRail 会静默回退 FileTodoStorage，形成
 * core 写文件、edp 读 KV 的半残状态。buildDeepAgentConfig 以
 * {@code TodoStorageFactory.hasProvider("kv")} 启动断言 fail-fast 封死该路径。</p>
 *
 * <p>本测试守护该不变量：</p>
 * <ol>
 *   <li>正向：buildDeepAgentConfig 产物恒为 todoStorageType="kv"；</li>
 *   <li>机制语义：SPI 探测 hasProvider 对 "kv" 返回 true（core jar 的
 *       META-INF/services 注册在 classpath）、对未知类型返回 false。
 *       provider 缺失的负向场景不以静态 mock 构造。</li>
 * </ol>
 */
@DisplayName("todo=KV 启动不变量")
class EdpaExtHandlerTodoStorageInvariantTest {
    // buildDeepAgentConfig 构造 kvStore 配置时经统一 Redis 取实例，须装配内存替身
    @BeforeEach
    void installFakeRedisClient() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallFakeRedisClient() {
        EdpaRedisAccess.uninstall();
    }

    @Test
    @DisplayName("buildDeepAgentConfig 产物 todoStorageType 恒为 kv（file 分支已删除）")
    void todoStorageType_alwaysKv()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig();
        assertEquals("kv", config.getTodoStorageType());
    }

    @Test
    @DisplayName("SPI 机制语义：hasProvider('kv')=true（core jar SPI 注册在 classpath）")
    void hasProvider_kv_true() {
        assertTrue(TodoStorageFactory.hasProvider("kv"));
    }

    @Test
    @DisplayName("SPI 机制语义：hasProvider(未知类型)=false（启动断言的触发依据）")
    void hasProvider_unknownType_false() {
        assertFalse(TodoStorageFactory.hasProvider("nonexistent-storage-type"));
    }

    /**
     * 通过反射调用 private static buildDeepAgentConfig（沿用 InstanceMaxIterationsTest 既有模式）.
     *
     * @return 构建的 DeepAgentConfig
     * @throws NoSuchMethodException 反射调用的方法不存在
     * @throws IllegalAccessException 反射访问不可见
     * @throws InvocationTargetException 反射调用目标方法抛出异常
     */
    private static DeepAgentConfig invokeBuildDeepAgentConfig()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        Class<?> buildParamsClass;
        try {
            buildParamsClass = Class.forName(
                    "com.openjiuwen.edp.handler.EdpaExtHandler$DeepAgentConfigBuildParams");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Failed to load class: "
                    + "com.openjiuwen.edp.handler.EdpaExtHandler$DeepAgentConfigBuildParams", e);
        }
        java.lang.reflect.Constructor<?> buildParamsCtor;
        try {
            buildParamsCtor = buildParamsClass.getDeclaredConstructor(
                    String.class, Path.class, String.class, Integer.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("DeepAgentConfigBuildParams 构造器签名已变化", e);
        }
        buildParamsCtor.setAccessible(true);
        Object buildParams;
        try {
            buildParams = buildParamsCtor.newInstance(
                    null,   // systemPrompt
                    null,   // skillsDir
                    null,   // workspacePath
                    null);  // maxIterationsOverride
        } catch (InstantiationException e) {
            throw new IllegalStateException("Failed to instantiate DeepAgentConfigBuildParams", e);
        }
        Method method = EdpaExtHandler.class.getDeclaredMethod(
                "buildDeepAgentConfig",
                DeepAgentProperties.class, EdpConfig.class, ActRuleConfig.class,
                buildParamsClass);
        method.setAccessible(true);
        Object result = method.invoke(null,
                new DeepAgentProperties(),  // deepAgentProperties（backend/model 为 null）
                null,                       // edpConfig
                null,                       // actrule
                buildParams);               // buildParams
        if (result instanceof DeepAgentConfig config) {
            return config;
        }
        throw new IllegalStateException(
                "buildDeepAgentConfig 未返回 DeepAgentConfig 实例，实际: " + result);
    }
}
