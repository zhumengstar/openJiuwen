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

package com.openjiuwen.edp;

import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayTargetResolver;
import com.openjiuwen.edp.assembly.EdpaAssemblyResult;
import com.openjiuwen.edp.assembly.EdpaMultiInstanceAssembler;
import com.openjiuwen.edp.assembly.InstanceAssemblyResult;
import com.openjiuwen.edp.assembly.MultiInstanceEnabledCondition;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceDeclarationOrderResolver;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.config.SandboxFallbackProperties;
import com.openjiuwen.edp.guardrail.EdpaGuardrailConfig;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.edp.handler.EdpaInstanceManagementController;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailProperties;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * EDPAgent Spring Bean 配置（适配版，Phase 2 合并后）。
 *
 * <p>与原版 {@code EdpaEngineConfiguration} 的核心差异：</p>
 * <ul>
 *     <li>注册 {@link AgentHandler} Bean（适配版SPI），替代原版 AgentRuntimeHandler SPI。</li>
 *     <li>使用 {@link EdpaSpringBootConfig} 统一管理全部配置属性（Phase 2 合并 EdpAgentProperties 到 EdpaSpringBootConfig），
 *         Spring Boot 原生支持 ${ENV_VAR:default} 占位符，不再需要手写 resolveEnvOverrides。</li>
 *     <li>Todo 存储由 agent-core 的 TodoStorage SPI 通过 DeepAgentConfig 配置，
 *         不再注入 RedisTodoStore Bean。</li>
 *     <li><b>FEAT-042 多实例装配</b>：以 {@link EdpaAssemblyResult} 作为单一事实源，
 *         替代跨 @Bean 实例字段缓存 {@code cachedInitResult}。
 *         单一 {@code edpaAssemblyResult()} Bean 内部按 {@code instances} 是否为空分流：
 *         多实例走 {@link EdpaMultiInstanceAssembler#assemble}，
 *         单实例走原 {@code performInit} 路径。</li>
 * </ul>
 *
 * @since 2024-01-01
 *
 */

@Configuration(proxyBeanMethods = false)
@Import(EdpaInstanceManagementController.class)
@EnableConfigurationProperties({EdpaSpringBootConfig.class, DeepAgentProperties.class,
    SandboxFallbackProperties.class})
public class EdpEngineConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpEngineConfiguration.class);

    @Autowired
    private ObjectProvider<A2AProperties> a2aPropertiesProvider;

    @Autowired
    private Environment environment;

    @Autowired
    private ObjectProvider<AgentCoreSandboxClientFactory> sandboxClientFactoryProvider;

    @Autowired
    private ObjectProvider<EdpaA2aGatewayTargetResolver> gatewayTargetResolverProvider;

    @Autowired
    private ObjectProvider<ApplicationArguments> applicationArgumentsProvider;

    // FEAT-053：字段注入确保 EdpaRedisAccess（装配期已静态 install 统一实例）先于
    // edpaAssemblyResult 的 performInit（单实例/多实例）创建；本字段不直接消费。
    // required=false：单元测试常单独装载本配置类（无 EdpaRedisAccessConfiguration 同场），
    // 生产装配三件套始终同场（imports + 包扫描），统一实例缺失由 EdpaRedisAccessConfiguration
    // 启动期 fail-fast 兜底，本字段仅承担装配顺序保证。
    @Autowired(required = false)
    private EdpaRedisAccess edpaRedisAccess;

    /**
     * 沙箱生命周期回调 provider（沙箱特性装配透传，多实例与单实例路径共用）。
     */
    @Autowired
    private ObjectProvider<EdpSandboxLifecycleHook> lifecycleHookProvider;

    /**
     * governed 出站策略属性 provider（per-instance 沙箱客户端构建入参）。
     */
    @Autowired
    private ObjectProvider<AgentCoreExternalProperties> agentCoreExternalPropertiesProvider;

    /**
     * 统一降级策略 provider（沙箱特性装配透传）。
     */
    @Autowired
    private ObjectProvider<SandboxFallbackPolicy> fallbackPolicyProvider;

    /**
     * 沙箱工作区注册表 provider（沙箱特性装配透传）。
     */
    @Autowired
    private ObjectProvider<SandboxWorkspaceRegistry> workspaceRegistryProvider;

    // ========== EdpaAssemblyResult（单一事实源，设计文档 §4.2.2）==========

    /**
     * EDPA 引擎装配结果 Bean（设计文档 §4.2.2 — 单一 {@code edpaAssemblyResult()} 方法）.
     *
     * <p>根据 {@code deep-agent.instances} 配置是否为空，在方法内部分流：</p>
     * <ul>
     *     <li>多实例路径：委托 {@link EdpaMultiInstanceAssembler#assemble} 逐实例装配，
     *         全部成功后返回 {@link EdpaAssemblyResult#multi}；
     *         任一实例失败 → fail-fast 回滚已装配实例。</li>
     *     <li>单实例路径：原 {@code performInit} 路径搬迁，
     *         返回 {@link EdpaAssemblyResult#single}。</li>
     * </ul>
     *
     * <p>该 Bean 无条件注册（不挂 {@code @Conditional}），始终作为装配事实源。
     * 多实例条件装配仅作用于 {@code hostedAgentDefinitions} Bean。</p>
     *
     * @param config              全局 EDPAgent 配置
     * @param deepAgentProperties 全局 DeepAgent 标准配置
     * @param agentName           Agent 名称（单实例路径使用）
     * @return 装配结果（多实例或单实例）
     */
    @Bean
    EdpaAssemblyResult edpaAssemblyResult(EdpaSpringBootConfig config,
            DeepAgentProperties deepAgentProperties,
            @Value("${openjiuwen.service.a2a.agent-name:EDPAgent}") String agentName) {
        LinkedHashMap<String, InstanceConfig> rawInstances = config.getInstances();

        if (rawInstances != null && !rawInstances.isEmpty()) {
            // ── 多实例路径（per-instance 沙箱上下文，设计文档 §4.5）──
            // 按配置声明顺序重排 LinkedHashMap，确保 GET /a2a/agents 返回顺序与 YAML 声明一致
            ApplicationArguments appArgs = applicationArgumentsProvider.getIfAvailable();
            List<String> declarationOrder = InstanceDeclarationOrderResolver.resolve(
                    environment, appArgs != null ? appArgs.getSourceArgs() : null);
            LinkedHashMap<String, InstanceConfig> instances =
                    InstanceDeclarationOrderResolver.order(rawInstances, declarationOrder);

            EdpaMultiInstanceAssembler.SandboxAssemblyContext sandboxContext = buildMultiInstanceSandboxContext(
                    config, sandboxClientFactoryProvider.getIfAvailable(),
                    fallbackPolicyProvider.getIfAvailable(), workspaceRegistryProvider.getIfAvailable(),
                    lifecycleHookProvider.getIfAvailable());
            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    config, deepAgentProperties, instances, null, sandboxContext);
            LOGGER.info("[EDPA-MULTI] multi-instance assembly completed, instanceCount={}", results.size());

            // FEAT-042 §3.8：A2A 卡片技能一致性校验
            A2AProperties a2aProperties = a2aPropertiesProvider.getIfAvailable();
            if (a2aProperties != null) {
                Map<String, Set<String>> instanceDeclaredSkills =
                        extractInstanceDeclaredSkills(a2aProperties, instances.keySet());
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(results, instanceDeclaredSkills);
            }

            return EdpaAssemblyResult.multi(results);
        }

        // ── 单实例路径（原 performInit 路径搬迁）──
        SandboxClient decoratedSandboxClient = resolveDecoratedSandboxClient(sandboxClientFactoryProvider).orElse(null);
        EdpaExtHandler.EdpaInitParams initParams = new EdpaExtHandler.EdpaInitParams(
                config, deepAgentProperties, agentName, decoratedSandboxClient,
                gatewayTargetResolverProvider.getIfAvailable());
        initParams.setFallbackPolicy(fallbackPolicyProvider.getIfAvailable());
        initParams.setWorkspaceRegistry(workspaceRegistryProvider.getIfAvailable());
        initParams.setLifecycleHook(lifecycleHookProvider.getIfAvailable());
        EdpaExtHandler.InitResult initResult = EdpaExtHandler.performInit(initParams, null);
        LOGGER.info(
                "EdpEngineConfiguration: single-instance assembly, agentId={}, "
                        + "deepAgent initialized={}, sandboxPath={}",
                agentName, initResult.getDeepAgent().isInitialized(),
                decoratedSandboxClient != null ? "governed(Path2)" : "direct(Path1)");
        return EdpaAssemblyResult.single(initResult);
    }

    // ========== HostedAgentDefinitions（多实例注册，供 HostedRuntimeAutoConfiguration 消费）==========

    /**
     * 多实例 HostedAgentDefinitions Bean（设计文档 §4.2.2）。
     *
     * <p>仅多实例模式激活。从 {@link EdpaAssemblyResult} 取装配结果列表，
     * 经 {@link EdpaMultiInstanceAssembler#buildDefinitions} 构建不可变定义，
     * 供 runtime 侧 {@code HostedRuntimeAutoConfiguration}
     * （{@code @ConditionalOnBean(HostedAgentDefinitions.class)}）消费。</p>
     *
     * @param edpaAssemblyResult 装配结果
     * @return 不可变 HostedAgentDefinitions
     */
    @Bean
    @Conditional(MultiInstanceEnabledCondition.class)
    HostedAgentDefinitions hostedAgentDefinitions(EdpaAssemblyResult edpaAssemblyResult) {
        return EdpaMultiInstanceAssembler.buildDefinitions(edpaAssemblyResult.getInstances());
    }

    // ========== 启动守卫（设计文档 §4.2.2 edpaMultiInstanceGuard）==========

    /**
     * 多实例启动守卫 Bean（设计文档 §4.2.2）。
     *
     * <p>实现 {@link SmartInitializingSingleton}，在所有单例 Bean 初始化完成后执行兜底校验：</p>
     * <ul>
     *     <li>用户自定义 {@link AgentHandler} + 多实例配置 → 冲突 fail-fast
     *         （错误码 {@code EDPA_HOSTED_CONFIG_CONFLICT}）</li>
     *     <li>{@code deep-agent.instances} 已声明但 {@link HostedAgentDefinitions} 未创建 →
     *         fail-fast（错误码 {@code EDPA_MULTI_INSTANCE_GUARD_VIOLATION}）</li>
     * </ul>
     *
     * <p>该守卫覆盖以下异常路径：</p>
     * <ul>
     *     <li>用户自定义 AgentHandler Bean 与多实例托管模式冲突</li>
     *     <li>{@link MultiInstanceEnabledCondition} 评估异常导致 Bean 未创建</li>
     *     <li>runtime 托管自动装配类不在 classpath（旧版 runtime 部署）</li>
     *     <li>其他条件装配失效导致的静默退化</li>
     * </ul>
     *
     * @param config                      全局 EDPAgent 配置
     * @param hostedAgentDefinitionsProvider HostedAgentDefinitions ObjectProvider
     * @param beanFactory                 ListableBeanFactory（用于按名称遍历 AgentHandler Bean 检测冲突）
     * @return SmartInitializingSingleton 守卫实例
     */
    @Bean
    SmartInitializingSingleton edpaMultiInstanceGuard(
            EdpaSpringBootConfig config,
            ObjectProvider<HostedAgentDefinitions> hostedAgentDefinitionsProvider,
            ListableBeanFactory beanFactory) {
        return () -> {
            LinkedHashMap<String, InstanceConfig> instances = config.getInstances();
            if (instances != null && !instances.isEmpty()) {
                // 按名称遍历所有 AgentHandler Bean，排除框架内部的 hostedDefaultAgentHandler 代理
                String[] handlerNames = beanFactory.getBeanNamesForType(AgentHandler.class);
                for (String name : handlerNames) {
                    AgentHandler handler = beanFactory.getBean(name, AgentHandler.class);
                    if (!(handler instanceof EdpaExtHandler) && !"hostedDefaultAgentHandler".equals(name)) {
                        throw new IllegalStateException(
                                "EDPA_HOSTED_CONFIG_CONFLICT: user-defined AgentHandler Bean already exists ("
                                        + name + "), cannot coexist with deep-agent.instances multi-instance "
                                        + "hosted mode — remove custom AgentHandler or clear instances config");
                    }
                }
                HostedAgentDefinitions definitions = hostedAgentDefinitionsProvider.getIfAvailable();
                if (definitions == null) {
                    throw new IllegalStateException(
                            "EDPA_MULTI_INSTANCE_GUARD_VIOLATION: deep-agent.instances declared "
                                    + instances.size() + " instance(s), but HostedAgentDefinitions not created — "
                                    + "multi-instance assembly may not be properly activated "
                                    + "(condition evaluation exception or runtime hosted class not in classpath)");
                }
                LOGGER.info("[EDPA-MULTI-GUARD] startup guard passed: instances={}, "
                        + "HostedAgentDefinitions created", instances.size());
            }
        };
    }

    // ========== AgentHandler Bean ==========

    /**
     * 创建并暴露 AgentHandler Bean（设计文档 §4.2.2）。
     *
     * <p>从 {@link EdpaAssemblyResult} 取默认实例的 handler：
     * <ul>
     *     <li>多实例：返回默认实例已装配的 handler（与 {@link HostedAgentDefinitions} 注册的是同一实例）</li>
     *     <li>单实例：新建 handler（与原 L81-104 逻辑一致）</li>
     * </ul>
     *
     * @param edpaAssemblyResult 装配结果（单一事实源）
     * @return EdpaExtHandler Bean
     */
    @Bean
    @ConditionalOnMissingBean(AgentHandler.class)
    EdpaExtHandler edpaExtHandler(EdpaAssemblyResult edpaAssemblyResult) {
        if (edpaAssemblyResult.isMultiInstance()) {
            // 多实例：返回默认实例已装配的 handler（与 HostedAgentDefinitions 中注册的是同一实例）
            return edpaAssemblyResult.getInstances().get(0).getHandler();
        }
        // 单实例：新建 handler（与原逻辑一致）
        EdpaExtHandler.InitResult initResult = edpaAssemblyResult.getDefaultInitResult();
        EdpaExtHandler handler = new EdpaExtHandler(initResult.getAgentInstance());
        handler.applyInitResult(initResult);
        return handler;
    }

    // ========== DFX Bean（注入 EdpaAssemblyResult，设计文档 §4.2.2）==========

    /**
     * 暴露 InitResult Bean，供 DFX-002 per-Task Agent 工厂使用。
     *
     * <p>从 {@link EdpaAssemblyResult#getDefaultInitResult()} 获取默认实例的 InitResult。</p>
     *
     * @param edpaAssemblyResult 装配结果
     * @return 默认实例的 InitResult
     */
    @Bean
    @ConditionalOnMissingBean(value = AgentHandler.class, ignored = EdpaExtHandler.class)
    EdpaExtHandler.InitResult edpInitResult(EdpaAssemblyResult edpaAssemblyResult) {
        return edpaAssemblyResult.getDefaultInitResult();
    }

    /**
     * 暴露 AgentCard Bean，供 DFX-002 per-Task Agent 工厂使用。
     *
     * @param edpaAssemblyResult 装配结果
     * @return 默认实例的 AgentCard
     */
    @Bean
    @ConditionalOnMissingBean(value = AgentHandler.class, ignored = EdpaExtHandler.class)
    AgentCard edpAgentCard(EdpaAssemblyResult edpaAssemblyResult) {
        return edpaAssemblyResult.getDefaultInitResult().getDeepAgent().getCard();
    }

    /**
     * 暴露 DeepAgentConfig Bean，供 DFX-002 per-Task Agent 工厂使用。
     *
     * @param edpaAssemblyResult 装配结果
     * @return 默认实例的 DeepAgentConfig
     */
    @Bean
    @ConditionalOnMissingBean(value = AgentHandler.class, ignored = EdpaExtHandler.class)
    DeepAgentConfig edpDeepAgentConfig(EdpaAssemblyResult edpaAssemblyResult) {
        return edpaAssemblyResult.getDefaultInitResult().getDeepAgent().getConfig();
    }

    // ========== 护栏配置（SF-002，合并自 0915）==========

    /**
     * 本 Agent 的护栏配置，替代运行时扩展层的缺省组装：白名单取自合并后 actrule.yaml 的允许调用工具清单。
     *
     * <p>运行时扩展层的同类型 Bean 是缺省实现，存在本 Bean 时自动让位。总开关关闭时不创建。</p>
     *
     * <p>依赖装配结果而不是 {@code edpaExtHandler}：handler 注入护栏安装器，安装器依赖本 Bean，
     * 再反过来依赖 handler 会形成启动期循环依赖。</p>
     *
     * @param properties 分层护栏配置的合并结果
     * @param edpaAssemblyResult 装配结果（确保初始化已完成，并提供治理配置）
     * @return 护栏配置
     */
    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.guardrail",
            name = "enabled", havingValue = "true")
    ToolGuardrailConfig edpaToolGuardrailConfig(
            RuntimeGuardrailProperties properties,
            EdpaAssemblyResult edpaAssemblyResult) {
        EdpaExtHandler.InitResult initResult = edpaAssemblyResult.getDefaultInitResult();
        return EdpaGuardrailConfig.create(properties, initResult.getGovernanceConfig() == null
                ? null : initResult.getGovernanceConfig().getActrule());
    }

    // ========== 沙箱解析（不变）==========

    /**
     * 逐实例提取 YAML 声明的 A2A 卡片技能 ID。
     *
     * @param a2aProperties A2A 配置
     * @param instanceNames 实例名集合
     * @return 每个实例声明的技能 ID 集合
     */
    private Map<String, Set<String>> extractInstanceDeclaredSkills(
            A2AProperties a2aProperties, Set<String> instanceNames) {
        Map<String, Set<String>> instanceDeclaredSkills = new HashMap<>();
        for (String instanceName : instanceNames) {
            Set<String> declaredIds = extractSingleInstanceSkills(a2aProperties, instanceName);
            instanceDeclaredSkills.put(instanceName, declaredIds);
        }
        return instanceDeclaredSkills;
    }

    private Set<String> extractSingleInstanceSkills(A2AProperties a2aProperties, String instanceName) {
        String prefix = "openjiuwen.service.a2a.agents." + instanceName + ".skills";
        Set<String> declaredIds = new TreeSet<>();
        final int maxSkillsPerInstance = 1000;
        for (int i = 0; i < maxSkillsPerInstance; i++) {
            String idKey = prefix + "[" + i + "].id";
            String skillId = environment.getProperty(idKey);
            if (skillId == null) {
                break;
            }
            if (!skillId.isBlank()) {
                declaredIds.add(skillId);
            }
        }
        if (declaredIds.size() >= maxSkillsPerInstance) {
            throw new IllegalStateException(
                    "EDPA_SKILL_CONFIG_OVERFLOW: instance declared A2A card skills "
                            + "exceed limit " + maxSkillsPerInstance);
        }
        if (declaredIds.isEmpty()) {
            fallbackToGlobalSkills(a2aProperties, declaredIds);
        }
        return declaredIds;
    }

    private void fallbackToGlobalSkills(A2AProperties a2aProperties, Set<String> declaredIds) {
        List<A2AProperties.SkillProperties> globalSkills = a2aProperties.getSkills();
        if (globalSkills != null) {
            for (A2AProperties.SkillProperties skill : globalSkills) {
                if (skill.getId() != null && !skill.getId().isBlank()) {
                    declaredIds.add(skill.getId());
                }
            }
        }
    }

    /**
     * 构建多实例装配的沙箱上下文（设计文档 §4.5）.
     *
     * <p>governed 启用时携带 per-instance 沙箱客户端构建函数（隔离键与部署路径实例化），
     * 并透传统一降级策略、工作区注册表与生命周期回调；direct 路径 provider 为 null，
     * 装配器回退共享客户端行为。</p>
     *
     * @param config               全局 EDPAgent 配置
     * @param sandboxClientFactory governed 沙箱客户端工厂，可为 null
     * @param fallbackPolicy       统一降级策略，可为 null
     * @param workspaceRegistry    工作区注册表，可为 null
     * @param lifecycleHook        生命周期回调，可为 null
     * @return 沙箱装配上下文
     */
    private EdpaMultiInstanceAssembler.SandboxAssemblyContext buildMultiInstanceSandboxContext(
            EdpaSpringBootConfig config, AgentCoreSandboxClientFactory sandboxClientFactory,
            SandboxFallbackPolicy fallbackPolicy, SandboxWorkspaceRegistry workspaceRegistry,
            EdpSandboxLifecycleHook lifecycleHook) {
        return new EdpaMultiInstanceAssembler.SandboxAssemblyContext(fallbackPolicy, workspaceRegistry,
                lifecycleHook, buildPerInstanceClientProvider(config, sandboxClientFactory,
                        lifecycleHook).orElse(null));
    }

    /**
     * 构建 per-instance governed 沙箱客户端构建函数.
     *
     * <p>工厂缺失（direct 路径）、出站策略属性缺失或 EDPA 沙箱未启用时返回 empty。
     * 单个实例客户端构建失败时按既有 {@code resolveDecoratedSandboxClient} 语义
     * 降级为 null（该实例回退 direct 模式）并告警。</p>
     *
     * @param config               全局 EDPAgent 配置
     * @param sandboxClientFactory governed 沙箱客户端工厂，可为 null
     * @param lifecycleHook        生命周期回调，可为 null
     * @return per-instance 客户端构建函数；工厂/属性缺失或沙箱未启用时为 empty
     */
    private Optional<Function<String, SandboxClient>> buildPerInstanceClientProvider(EdpaSpringBootConfig config,
            AgentCoreSandboxClientFactory sandboxClientFactory, EdpSandboxLifecycleHook lifecycleHook) {
        if (sandboxClientFactory == null) {
            return Optional.empty();
        }
        AgentCoreExternalProperties externalProps = agentCoreExternalPropertiesProvider.getIfAvailable();
        SandboxConfig sandboxConfig = config.getSandbox();
        if (externalProps == null || sandboxConfig == null || !sandboxConfig.isEnabled()) {
            return Optional.empty();
        }
        return Optional.of(instanceName -> {
            try {
                return EdpaMultiInstanceAssembler.buildGovernedInstanceClient(sandboxClientFactory,
                        externalProps, sandboxConfig, lifecycleHook, instanceName);
            } catch (IllegalStateException | IllegalArgumentException e) {
                LOGGER.warn("[EDP-SANDBOX] Failed to build governed sandbox client for instance '{}', "
                        + "falling back to direct mode: {}", instanceName, e.getMessage());
                return null;
            }
        });
    }

    /**
     * 需求2：通过 AgentCoreSandboxClientFactory 创建 DecoratingSandboxClient。
     *
     * <p>当 openjiuwen.service.external.sandbox.enabled=true 时，Spring 条件装配自动创建
     * DefaultAgentCoreSandboxClientFactory Bean。调用 factory.create() 返回的 DecoratingSandboxClient
     * 包含熔断/重试/审计/结构化错误码治理能力。</p>
     *
     * <p>当 factory 不存在（需求1路径）或创建失败时返回 null，降级为 SysOperation 直接模式。</p>
     *
     * @param provider Spring ObjectProvider，可能不存在
     * @return DecoratingSandboxClient 实例，或 null（降级到需求1直接模式）
     */
    private static Optional<SandboxClient> resolveDecoratedSandboxClient(
            ObjectProvider<AgentCoreSandboxClientFactory> provider) {
        AgentCoreSandboxClientFactory factory = provider.getIfAvailable();
        if (factory == null) {
            LOGGER.info("[EDP-SANDBOX] AgentCoreSandboxClientFactory absent, using Path 1 (direct)");
            return Optional.empty();
        }
        try {
            SandboxClient client = factory.create();
            LOGGER.info("[EDP-SANDBOX] DecoratingSandboxClient created via factory (Path 2: governed)");
            return Optional.of(client);
        } catch (IllegalStateException e) {
            LOGGER.warn("[EDP-SANDBOX] Failed to create DecoratingSandboxClient, falling back to Path 1: {}",
                    e.getMessage());
            return Optional.empty();
        }
    }
}
