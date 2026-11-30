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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.HostedCardProperties;
import com.openjiuwen.service.app.config.A2AProperties.SkillProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.springframework.mock.env.MockEnvironment;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 阶段二 runtime 测试共享 Mock 数据与配置构建器.
 *
 * <p>集中所有 FEAT-037 runtime 相关测试中的 Mock 数据创建逻辑，消除跨测试类的辅助方法重复。
 * 被以下 8 个阶段二测试共用：
 * <ul>
 *     <li>P2-7 {@code RuntimeAgentRoutingTest} — runtime agent_id 路由</li>
 *     <li>P2-8 {@code RuntimeHardConstraintTest} — runtime 硬约束冲突</li>
 *     <li>P2-9 {@code RuntimeNotReadyTest} — runtime 未就绪</li>
 *     <li>{@code DualInstanceStartupTest} — Spring Boot 双实例启动</li>
 *     <li>{@code A2AEndpointConversationTest} — A2A 端点对话验证</li>
 *     <li>{@code RuntimeRedisKeyTest} — Redis key 三路径隔离</li>
 *     <li>{@code RuntimeCredentialIsolationTest} — 运行期凭据检查</li>
 *     <li>{@code RuntimeAgentCardTest} — A2A 卡片运行期验证</li>
 * </ul>
 *
 * <h2>Mock 数据分类</h2>
 * <ul>
 *     <li><b>Definitions &amp; Catalog Mock</b>：{@link #hostedAgentDefinitions(String...)},
 *         {@link #publishedCatalog(HostedAgentDefinitions)},
 *         {@link #unpublishedCatalog(HostedAgentDefinitions)},
 *         {@link #ingressResolver(HostedRuntimeCatalog)}</li>
 *     <li><b>Runtime Mock</b>：{@link #mockHostedAgentRuntime(String, AgentHandler)},
 *         {@link #publishCatalog(HostedRuntimeCatalog, List)}（反射调用包级私有 publish）</li>
 *     <li><b>InitResult Mock</b>：{@link #mockInitResultWithCard()}（含 AgentCard + DeepAgentConfig）</li>
 *     <li><b>A2A/AgentCard Mock</b>：{@link #a2aProperties()}, {@link #cardOverrides(String, List)},
 *         {@link #skill(String, String, String)}, {@link #agentCardFactory(HostedAgentDefinitions)}</li>
 *     <li><b>Config Mock</b>：{@link #globalDeepPropsWithBackend(String, String, String, String)},
 *         {@link #instanceWithModel(String)}, {@link #instanceWithBackend(String)}</li>
 *     <li><b>Redis Mock</b>：{@link #mockRedisClient()}, {@link #scopedRedisClient(String, String)}</li>
 *     <li><b>AutoConfiguration Mock</b>：{@link #autoConfigWithMockEnv()}（反射注入 MockEnvironment）</li>
 * </ul>
 *
 * @since 2026-09-11
 */
public final class RuntimeTestFixture {
    private RuntimeTestFixture() {
    }

    // ===== Definitions & Catalog Mock =====

    /**
     * 创建 HostedAgentDefinitions，每个 agentId 对应一个 mock AgentHandler，首个为默认实例.
     *
     * <pre>
     * hostedAgentDefinitions("alpha", "beta")
     * → definitions.entries() = [{alpha, mock}, {beta, mock}]
     * → definitions.defaultAgentId() = "alpha"
     * </pre>
     *
     * @param agentIds 实例 ID 列表（至少一个，首个为默认）
     * @return HostedAgentDefinitions
     */
    public static HostedAgentDefinitions hostedAgentDefinitions(String... agentIds) {
        if (agentIds.length == 0) {
            throw new IllegalArgumentException("At least one agentId is required");
        }
        HostedAgentDefinitions.Builder builder = HostedAgentDefinitions.builder();
        for (String agentId : agentIds) {
            builder.add(agentId, mock(AgentHandler.class));
        }
        return builder.defaultAgent(agentIds[0]).build();
    }

    /**
     * 创建未 publish 的 HostedRuntimeCatalog（用于测试 503 AGENT_NOT_READY）.
     *
     * @param definitions 已注册的实例定义
     * @return 未就绪的 HostedRuntimeCatalog
     */
    public static HostedRuntimeCatalog unpublishedCatalog(HostedAgentDefinitions definitions) {
        return new HostedRuntimeCatalog(definitions);
    }

    /**
     * 创建已 publish 的 HostedRuntimeCatalog，自动为每个 entry 创建 mock HostedAgentRuntime.
     *
     * <p>由于 {@link HostedRuntimeCatalog#publish(List)} 为包级私有，此方法通过反射调用。
     * 每个实例的 agentId 和 handler 从 definitions.entries() 中提取并 stub 到 mock runtime。</p>
     *
     * @param definitions 已注册的实例定义
     * @return 已就绪的 HostedRuntimeCatalog
     * @throws NoSuchMethodException 反射调用的方法不存在
     * @throws IllegalAccessException 反射访问不可见
     * @throws InvocationTargetException 反射调用目标方法抛出异常
     */
    public static HostedRuntimeCatalog publishedCatalog(HostedAgentDefinitions definitions)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        List<HostedAgentRuntime> runtimes = new ArrayList<>();
        for (HostedAgentDefinitions.Entry entry : definitions.entries()) {
            runtimes.add(mockHostedAgentRuntime(entry.agentId(), entry.handler()));
        }
        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        publishCatalog(catalog, runtimes);
        return catalog;
    }

    /**
     * 创建已 publish 的 HostedRuntimeCatalog，使用指定的 runtime 列表.
     *
     * @param definitions 已注册的实例定义
     * @param runtimes    与 definitions.entries() 一一对应的 runtime 列表
     * @return 已就绪的 HostedRuntimeCatalog
     * @throws NoSuchMethodException 反射调用的方法不存在
     * @throws IllegalAccessException 反射访问不可见
     * @throws InvocationTargetException 反射调用目标方法抛出异常
     */
    public static HostedRuntimeCatalog publishedCatalog(
            HostedAgentDefinitions definitions, List<HostedAgentRuntime> runtimes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        publishCatalog(catalog, runtimes);
        return catalog;
    }

    /**
     * 创建 HostedIngressResolver 包装指定 catalog.
     *
     * @param catalog 已就绪的 HostedRuntimeCatalog
     * @return HostedIngressResolver
     */
    public static HostedIngressResolver ingressResolver(HostedRuntimeCatalog catalog) {
        return new HostedIngressResolver(catalog);
    }

    /**
     * 反射调用 HostedRuntimeCatalog 的包级私有 publish() 方法.
     *
     * @param catalog  目标 catalog
     * @param runtimes 要发布的 runtime 列表
     * @throws NoSuchMethodException 反射调用的方法不存在
     * @throws IllegalAccessException 反射访问不可见
     * @throws InvocationTargetException 反射调用目标方法抛出异常
     */
    public static void publishCatalog(HostedRuntimeCatalog catalog, List<HostedAgentRuntime> runtimes)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, runtimes);
    }

    // ===== Runtime Mock =====

    /**
     * 创建 mock HostedAgentRuntime（final 类），stub agentId() 和 handler().
     *
     * @param agentId 实例 ID
     * @param handler AgentHandler（通常为 mock）
     * @return mock HostedAgentRuntime
     */
    public static HostedAgentRuntime mockHostedAgentRuntime(String agentId, AgentHandler handler) {
        HostedAgentRuntime runtime = mock(HostedAgentRuntime.class);
        when(runtime.agentId()).thenReturn(agentId);
        when(runtime.handler()).thenReturn(handler);
        return runtime;
    }

    // ===== InitResult Mock =====

    /**
     * 创建 mock InitResult，含 mock DeepAgent（isInitialized=true）、AgentCard、DeepAgentConfig.
     *
     * <p>用于 Spring Boot 切片测试（{@code DualInstanceStartupTest}）中 mock
     * {@link EdpaExtHandler#performInit} 的返回值，隔离底层 Harness 依赖。</p>
     *
     * @return mock InitResult
     */
    public static EdpaExtHandler.InitResult mockInitResultWithCard() {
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

    // ===== A2A Properties Mock =====

    /**
     * 创建默认 A2AProperties（jsonRpcPath=/a2a）.
     *
     * @return 默认 A2AProperties
     */
    public static A2AProperties a2aProperties() {
        return new A2AProperties();
    }

    /**
     * 创建 A2AProperties，指定 jsonRpcPath.
     *
     * @param jsonRpcPath JSON-RPC 路径
     * @return A2AProperties
     */
    public static A2AProperties a2aProperties(String jsonRpcPath) {
        A2AProperties properties = new A2AProperties();
        properties.setJsonRpcPath(jsonRpcPath);
        return properties;
    }

    /**
     * 创建 HostedCardProperties，指定 agentName.
     *
     * @param agentName 卡片显示名称
     * @return HostedCardProperties
     */
    public static HostedCardProperties cardOverrides(String agentName) {
        HostedCardProperties overrides = new HostedCardProperties();
        overrides.setAgentName(agentName);
        return overrides;
    }

    /**
     * 创建 HostedCardProperties，指定 agentName 和 skills.
     *
     * @param agentName 卡片显示名称
     * @param skills    技能列表
     * @return HostedCardProperties
     */
    public static HostedCardProperties cardOverrides(String agentName, List<SkillProperties> skills) {
        HostedCardProperties overrides = cardOverrides(agentName);
        overrides.setSkills(skills);
        return overrides;
    }

    /**
     * 创建 SkillProperties.
     *
     * @param id          技能 ID
     * @param name        技能名称
     * @param description 技能描述
     * @return SkillProperties
     */
    public static SkillProperties skill(String id, String name, String description) {
        SkillProperties skill = new SkillProperties();
        skill.setId(id);
        skill.setName(name);
        skill.setDescription(description);
        return skill;
    }

    /**
     * 创建 HostedAgentCardFactory，使用默认 A2AProperties 和 ServiceProperties.
     *
     * @param definitions 实例定义
     * @return HostedAgentCardFactory
     */
    public static HostedAgentCardFactory agentCardFactory(HostedAgentDefinitions definitions) {
        return new HostedAgentCardFactory(definitions, a2aProperties(), new ServiceProperties());
    }

    /**
     * 创建 HostedAgentCardFactory，使用指定 A2AProperties 和默认 ServiceProperties.
     *
     * @param definitions 实例定义
     * @param properties  A2A 配置
     * @return HostedAgentCardFactory
     */
    public static HostedAgentCardFactory agentCardFactory(
            HostedAgentDefinitions definitions, A2AProperties properties) {
        return new HostedAgentCardFactory(definitions, properties, new ServiceProperties());
    }

    // ===== Config Mock（用于 InstanceConfigMerger 测试）=====

    /**
     * 创建全局 DeepAgentProperties，含 backend（apiKey/apiBase/provider）和 model.
     *
     * @param apiKey   API 密钥
     * @param apiBase  API 基础 URL
     * @param provider 客户端提供者
     * @param model    模型名称
     * @return DeepAgentProperties
     */
    public static DeepAgentProperties globalDeepPropsWithBackend(
            String apiKey, String apiBase, String provider, String model) {
        DeepAgentProperties props = new DeepAgentProperties();
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiKey(apiKey);
        backend.setApiBase(apiBase);
        backend.setClientProvider(provider);
        props.setBackend(backend);
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel(model);
        props.setModel(modelConfig);
        return props;
    }

    /**
     * 创建 InstanceConfig，指定 model.
     *
     * @param model 模型名称
     * @return InstanceConfig
     */
    public static InstanceConfig instanceWithModel(String model) {
        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel(model);
        cfg.setModel(modelConfig);
        return cfg;
    }

    /**
     * 创建 InstanceConfig，指定 backend apiBase.
     *
     * @param apiBase API 基础 URL
     * @return InstanceConfig
     */
    public static InstanceConfig instanceWithBackend(String apiBase) {
        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiBase(apiBase);
        cfg.setBackend(backend);
        return cfg;
    }

    /**
     * 创建 InstanceConfig，指定 model 和 thinking 配置.
     *
     * @param model        模型名称
     * @param thinkingType thinking 类型
     * @return InstanceConfig
     */
    public static InstanceConfig instanceWithThinking(String model, String thinkingType) {
        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel(model);
        EdpaSpringBootConfig.ThinkingConfig thinking = new EdpaSpringBootConfig.ThinkingConfig();
        thinking.setType(thinkingType);
        modelConfig.setThinking(thinking);
        cfg.setModel(modelConfig);
        return cfg;
    }

    // ===== Redis Mock =====

    /**
     * 创建 mock RuntimeRedisClient.
     *
     * @return mock RuntimeRedisClient
     */
    public static RuntimeRedisClient mockRedisClient() {
        return mock(RuntimeRedisClient.class);
    }

    /**
     * 创建 ScopedRuntimeRedisClient，底层 delegate 为 mock.
     *
     * @param appName 应用名
     * @param agentId 实例 ID
     * @return ScopedRuntimeRedisClient（含 mock delegate）
     */
    public static ScopedRuntimeRedisClient scopedRedisClient(String appName, String agentId) {
        String prefix = ScopedRuntimeRedisClient.namespace(appName, agentId);
        return new ScopedRuntimeRedisClient(mockRedisClient(), prefix);
    }

    // ===== AutoConfiguration Mock =====

    /**
     * 创建 HostedRuntimeAutoConfiguration，通过反射注入 MockEnvironment.
     *
     * <p>{@link HostedRuntimeAutoConfiguration} 的 environment 字段为 {@code @Autowired}，
     * 在非 Spring 容器环境下需反射注入 MockEnvironment 以通过后续 Binder.get 调用。</p>
     *
     * @return 配置好的 HostedRuntimeAutoConfiguration
     * @throws NoSuchFieldException environment 字段不存在
     * @throws IllegalAccessException 反射注入不可见
     */
    public static HostedRuntimeAutoConfiguration autoConfigWithMockEnv()
            throws NoSuchFieldException, IllegalAccessException {
        HostedRuntimeAutoConfiguration config = new HostedRuntimeAutoConfiguration();
        java.lang.reflect.Field envField =
                HostedRuntimeAutoConfiguration.class.getDeclaredField("environment");
        envField.setAccessible(true);
        envField.set(config, new MockEnvironment());
        return config;
    }
}
