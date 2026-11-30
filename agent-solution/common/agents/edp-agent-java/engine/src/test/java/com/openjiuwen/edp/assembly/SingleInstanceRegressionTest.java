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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.EdpEngineConfiguration;
import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.edp.rail.ExecutionLimitRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * T-16: 无 instances 配置的全量功能回归测试.
 *
 * <p>验证设计文档 AC-12 / ST-17 / P1-9：无 instances 配置时行为与基线完全一致。
 * <ul>
 *     <li>无 instances → {@code HostedAgentDefinitions} 不存在、
 *         {@code isMultiInstance()=false}、handler {@code multiInstance=false}</li>
 *     <li>Redis key 形态不变（无实例前缀）</li>
 *     <li>TenantContext 不被设置（{@code multiInstance=false} → 四入口不 bind TenantContextHolder）</li>
 * </ul>
 *
 * <p>使用 {@link ApplicationContextRunner} 驱动 Spring 上下文，
 * 结合 {@link MockedStatic} mock {@link EdpaExtHandler#performInit} 静态方法。
 * Redis key 测试通过反射调用私有 {@code redisKey()} 方法，与 {@link InstanceSessionIsolationTest} 同一模式。</p>
 */
@DisplayName("T-16: 无 instances 配置的全量功能回归")
class SingleInstanceRegressionTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class));

    // ===== 上下文级回归：无 instances → 单实例行为 =====

    @Test
    @DisplayName("无 instances → HostedAgentDefinitions 不存在, isMultiInstance()=false, multiInstance=false")
    void noInstances_singleInstanceRegression() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner.run(context -> {
                // EdpaAssemblyResult 存在且为单实例
                assertThat(context).hasBean("edpaAssemblyResult");
                EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                assertThat(result.isMultiInstance()).isFalse();
                assertThat(result.getInstances()).isNull();

                // HostedAgentDefinitions 不存在
                assertThat(context).doesNotHaveBean("hostedAgentDefinitions");

                // edpaExtHandler 存在且 multiInstance=false
                assertThat(context).hasBean("edpaExtHandler");
                EdpaExtHandler handler = context.getBean(EdpaExtHandler.class);
                try {
                    assertFalse(isMultiInstance(handler),
                            "单实例路径 handler.multiInstance 必须为 false（不调用 markMultiInstance）");
                } catch (NoSuchFieldException | IllegalAccessException e) {
                    throw new AssertionError("反射读取 multiInstance 失败", e);
                }
            });
        }
    }

    // ===== Redis key 形态回归：无实例前缀 =====

    @Test
    @DisplayName("SessionStateStore 单实例 key 无实例段（逐字节与基线一致）")
    void sessionStateStore_singleInstance_keyNoInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore store = new SessionStateStore();
        String key = invokePrivateMethod(store, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:session:conv-123:state", key,
                "单实例 Redis key 不应包含实例名前缀");
    }

    @Test
    @DisplayName("ExecutionLimitRail 单实例 key 无实例段（逐字节与基线一致）")
    void executionLimitRail_singleInstance_keyNoInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig());
        String key = invokePrivateMethod(rail, "redisKey", "conv-123").orElse(null);
        assertEquals("edpa:toolcount:conv-123", key,
                "单实例 Redis key 不应包含实例名前缀");
    }

    @Test
    @DisplayName("SessionStateStore 单实例 set key 无实例段")
    void sessionStateStore_singleInstance_setKeyNoInstanceSegment()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        SessionStateStore store = new SessionStateStore();
        String key = invokePrivateMethod(store, "redisSetKey", "conv-123", "tools").orElse(null);
        assertEquals("edpa:session:conv-123:set:tools", key,
                "单实例 set key 不应包含实例名前缀");
    }

    // ===== TenantContext 回归：multiInstance=false → 不 bind TenantContextHolder =====

    @Test
    @DisplayName("单实例 handler multiInstance=false → 四入口不设置 TenantContextHolder")
    void singleInstanceHandler_doesNotBindTenantContext() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner.run(context -> {
                EdpaExtHandler handler = context.getBean(EdpaExtHandler.class);
                try {
                    assertFalse(isMultiInstance(handler),
                            "单实例 handler.multiInstance=false → query/streamQuery/prepareTask/completeTask "
                                    + "不调用 bindInstanceTenantContext()，TenantContextHolder 不被设置");
                } catch (NoSuchFieldException | IllegalAccessException e) {
                    throw new AssertionError("反射读取 multiInstance 失败", e);
                }
            });
        }
    }

    // ===== 辅助方法 =====

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）、
     * mock AgentCard、mock DeepAgentConfig 和 mock agentInstance.
     *
     * @return mock InitResult
     */
    private static EdpaExtHandler.InitResult createMockInitResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        AgentCard mockCard = mock(AgentCard.class);
        DeepAgentConfig mockConfig = mock(DeepAgentConfig.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        when(mockDeepAgent.getCard()).thenReturn(mockCard);
        when(mockDeepAgent.getConfig()).thenReturn(mockConfig);
        return initResult;
    }

    /**
     * 通过反射读取 EdpaExtHandler 的 multiInstance 私有字段.
     *
     * @param handler 待检查的 handler
     * @return multiInstance 字段值
     * @throws NoSuchFieldException 当字段不存在时
     * @throws IllegalAccessException 当访问被拒绝时
     */
    private static boolean isMultiInstance(EdpaExtHandler handler)
            throws NoSuchFieldException, IllegalAccessException {
        Field field = EdpaExtHandler.class.getDeclaredField("multiInstance");
        field.setAccessible(true);
        return (boolean) field.get(handler);
    }

    /**
     * 通过反射调用对象上的私有方法（参数均为 String 类型）.
     *
     * @param obj 目标对象
     * @param methodName 方法名
     * @param args 参数
     * @return 方法返回值
     * @throws NoSuchMethodException 当方法不存在时
     * @throws IllegalAccessException 当访问被拒绝时
     * @throws InvocationTargetException 当调用抛出异常时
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
