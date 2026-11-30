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

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.handler.EdpAgentFactory;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.sandbox.SandboxInstanceSupport;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import com.openjiuwen.service.adapters.agentcore.external.DecoratingSandboxClient;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * 多实例装配器（设计文档 §4.1.3）.
 *
 * <p>按声明顺序逐实例装配，全部成功后返回装配结果列表供调用方构建 {@link HostedAgentDefinitions}。
 * 任一实例失败触发全量回滚（fail-fast，设计文档 §6）。</p>
 *
 * @since 2026-01-01
 */
public final class EdpaMultiInstanceAssembler {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaMultiInstanceAssembler.class);

    private EdpaMultiInstanceAssembler() {
    }

    /**
     * 多实例装配的沙箱上下文（设计文档 §4.5）.
     *
     * <p>封装统一降级策略、工作区注册表、生命周期回调与 per-instance 沙箱客户端构建函数，
     * 由装配器透传到每实例的 {@code EdpaInitParams}，消除多实例 + governed 共享 delegate
     * 导致的同沙箱复用（FR-09）。</p>
     *
     * @param fallbackPolicy 统一沙箱降级策略，可为 null
     * @param workspaceRegistry 沙箱工作区注册表，可为 null
     * @param lifecycleHook 沙箱生命周期回调，可为 null
     * @param perInstanceClientProvider per-instance 沙箱客户端构建函数（入参为实例名），
     *     null 表示沿用共享客户端
     */
    public record SandboxAssemblyContext(SandboxFallbackPolicy fallbackPolicy,
            SandboxWorkspaceRegistry workspaceRegistry, EdpSandboxLifecycleHook lifecycleHook,
            Function<String, SandboxClient> perInstanceClientProvider) {
    }

    /**
     * 装配多实例（仅装配，不注册——注册由调用方经 Builder 一次性构建）.
     *
     * @param globalConfig        全局配置
     * @param globalDeepProps     全局 DeepAgentProperties
     * @param instances           实例声明 Map（LinkedHashMap 保证顺序）
     * @param sandboxClient       沙箱客户端（可为 null）
     * @return 装配结果列表（按声明顺序）
     * @throws IllegalStateException 任一实例装配失败（已装配实例回滚）
     */
    public static List<InstanceAssemblyResult> assemble(
            EdpaSpringBootConfig globalConfig,
            DeepAgentProperties globalDeepProps,
            LinkedHashMap<String, InstanceConfig> instances,
            SandboxClient sandboxClient) {
        return assemble(globalConfig, globalDeepProps, instances, sandboxClient, null);
    }

    /**
     * 装配多实例（携带沙箱上下文，设计文档 §4.5）.
     *
     * <p>沙箱上下文非空时：per-instance 沙箱客户端优先取
     * {@link SandboxAssemblyContext#perInstanceClientProvider()}（governed 路径），
     * 并将降级策略/工作区注册表/生命周期回调透传到每实例的
     * {@code EdpaInitParams}；上下文为 null 时保持既有共享客户端行为。</p>
     *
     * @param globalConfig        全局配置
     * @param globalDeepProps     全局 DeepAgentProperties
     * @param instances           实例声明 Map（LinkedHashMap 保证顺序）
     * @param sandboxClient       共享沙箱客户端（可为 null，per-instance provider 存在时不使用）
     * @param sandboxContext      沙箱装配上下文（可为 null）
     * @return 装配结果列表（按声明顺序）
     * @throws IllegalStateException 任一实例装配失败（已装配实例回滚）
     */
    public static List<InstanceAssemblyResult> assemble(
            EdpaSpringBootConfig globalConfig,
            DeepAgentProperties globalDeepProps,
            LinkedHashMap<String, InstanceConfig> instances,
            SandboxClient sandboxClient,
            SandboxAssemblyContext sandboxContext) {
        // 1. 实例名合法性校验（委托 EdpaInstanceNameValidator）
        EdpaInstanceNameValidator.validate(instances.keySet());

        // 2. 逐实例装配
        List<InstanceAssemblyResult> results = new ArrayList<>();
        try {
            for (Map.Entry<String, InstanceConfig> entry : instances.entrySet()) {
                String name = entry.getKey();
                InstanceConfig cfg = entry.getValue();

                // 合并配置
                InstanceConfigMerger.MergedConfig merged =
                        InstanceConfigMerger.merge(globalConfig, globalDeepProps, name, cfg);

                // 调用 performInit（6 参，传入 merged 传递 workspacePath/maxIterationsOverride）
                SandboxClient instanceClient = resolveInstanceClient(name, sandboxClient, sandboxContext);
                EdpaExtHandler.EdpaInitParams initParams = new EdpaExtHandler.EdpaInitParams(
                        merged.getConfig(), merged.getDeepProps(),
                        name, instanceClient, null);
                applySandboxContext(initParams, sandboxContext);
                EdpaExtHandler.InitResult initResult =
                        EdpaExtHandler.performInit(initParams, merged);

                // 构造 Handler 并标记多实例模式
                EdpaExtHandler handler = new EdpaExtHandler(initResult.getAgentInstance());
                handler.applyInitResult(initResult);
                handler.markMultiInstance();

                // 为每实例创建独立的 AgentInstanceManager，启用 per-task agent 模式（DFX-002）
                EdpAgentFactory factory = new EdpAgentFactory(initResult);
                AgentInstanceManager manager = new AgentInstanceManager(factory);
                handler.setAgentManager(manager);

                // 日志
                logInstanceReady(name, merged, initResult);

                results.add(new InstanceAssemblyResult(name, handler, initResult, merged));
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 回滚：停止已装配实例 + DeepAgent.destroy()
            rollback(results);
            throw new IllegalStateException(
                    "EDPA_INSTANCE_ASSEMBLY_FAILED: multi-instance assembly failed, "
                            + "rolled back assembled instances", e);
        }
        return results;
    }

    /**
     * 解析实例级沙箱客户端：上下文携带 per-instance provider 时按实例名构建，
     * 否则回退共享客户端（设计文档 §4.5）.
     *
     * @param instanceName   实例名
     * @param sharedClient   共享沙箱客户端（可为 null）
     * @param sandboxContext 沙箱装配上下文（可为 null）
     * @return 实例级沙箱客户端，或 null（direct 路径）
     */
    private static SandboxClient resolveInstanceClient(String instanceName, SandboxClient sharedClient,
            SandboxAssemblyContext sandboxContext) {
        if (sandboxContext != null && sandboxContext.perInstanceClientProvider() != null) {
            return sandboxContext.perInstanceClientProvider().apply(instanceName);
        }
        return sharedClient;
    }

    /**
     * 将沙箱上下文的降级策略/工作区注册表/生命周期回调透传到实例初始化参数.
     *
     * @param initParams     实例初始化参数
     * @param sandboxContext 沙箱装配上下文（可为 null，null 时不做任何设置）
     */
    private static void applySandboxContext(EdpaExtHandler.EdpaInitParams initParams,
            SandboxAssemblyContext sandboxContext) {
        if (sandboxContext == null) {
            return;
        }
        initParams.setFallbackPolicy(sandboxContext.fallbackPolicy());
        initParams.setWorkspaceRegistry(sandboxContext.workspaceRegistry());
        initParams.setLifecycleHook(sandboxContext.lifecycleHook());
    }

    /**
     * 构建 per-instance governed 沙箱客户端（设计文档 §4.5，镜像
     * {@code DefaultAgentCoreSandboxClientFactory#create()} 两步构建）.
     *
     * <p>两步构建：delegate {@link SandboxClient}（携带实例化 isolation customId 与
     * 派生部署路径的 extraParams）+ {@link DecoratingSandboxClient}（出站策略装饰，
     * 策略取自 {@link AgentCoreExternalProperties}）。extraParams 中部署路径强制含
     * 实例名，使 core 共享缓存 key（base_url + createOptions）天然按实例分离（FR-09）。</p>
     *
     * @param factory       governed 沙箱客户端工厂（非 null）
     * @param externalProps 出站策略属性（非 null）
     * @param sandboxConfig EDPA 沙箱配置（取 skillDeployPath，非 null）
     * @param lifecycleHook 生命周期回调（可为 null，null 时 extraParams 不注入）
     * @param instanceName  实例名（default 实例保持原值不派生）
     * @return per-instance 装饰沙箱客户端
     * @throws IllegalArgumentException 默认沙箱服务未配置（configFor 前置校验失败）
     */
    public static SandboxClient buildGovernedInstanceClient(AgentCoreSandboxClientFactory factory,
            AgentCoreExternalProperties externalProps, SandboxConfig sandboxConfig,
            EdpSandboxLifecycleHook lifecycleHook, String instanceName) {
        // 第一步：delegate（configFor 每次调用返回全新配置对象，可安全派生改写）
        SandboxGatewayConfig gatewayConfig = factory.configFor(null);
        applyInstanceIsolation(gatewayConfig, instanceName);
        applyInstancePolicyParams(gatewayConfig, sandboxConfig, lifecycleHook, instanceName);
        SandboxClient delegate = new SandboxClient(gatewayConfig);

        // 第二步：出站策略装饰（与 DefaultAgentCoreSandboxClientFactory.create 一致）
        Optional<AgentCoreExternalProperties.SandboxServer> server = defaultServer(externalProps);
        String serverId = server.map(AgentCoreExternalProperties.SandboxServer::getServerId).orElse("default");
        return new DecoratingSandboxClient(serverId, delegate, externalProps.policyFor(server));
    }

    /**
     * 实例化 isolation customId：{@code {base}-{instanceName}}（FR-09）.
     *
     * @param gatewayConfig 沙箱网关配置（isolation 为 null 时不做任何改写）
     * @param instanceName  实例名
     */
    private static void applyInstanceIsolation(SandboxGatewayConfig gatewayConfig, String instanceName) {
        if (gatewayConfig.getIsolation() == null) {
            return;
        }
        String baseCustomId = gatewayConfig.getIsolation().getCustomId();
        gatewayConfig.getIsolation()
                .setCustomId(SandboxInstanceSupport.deriveCustomId(baseCustomId, instanceName));
    }

    /**
     * 以派生部署路径整体替换 delegate 的 extraParams（filesystem policy + 生命周期回调 +
     * fallback_on_failure），与 SandboxInitHook governed 路径注入行为一致.
     *
     * @param gatewayConfig 沙箱网关配置（launcherConfig 为 null 时不做任何改写）
     * @param sandboxConfig EDPA 沙箱配置（取 skillDeployPath）
     * @param lifecycleHook 生命周期回调（可为 null）
     * @param instanceName  实例名
     */
    private static void applyInstancePolicyParams(SandboxGatewayConfig gatewayConfig, SandboxConfig sandboxConfig,
            EdpSandboxLifecycleHook lifecycleHook, String instanceName) {
        if (gatewayConfig.getLauncherConfig() == null || sandboxConfig == null) {
            return;
        }
        String skillDeployPath = SandboxInstanceSupport.deriveSkillDeployPath(sandboxConfig.getSkillDeployPath(),
                instanceName);
        gatewayConfig.getLauncherConfig()
                .setExtraParams(EdpaExtHandler.buildSandboxPolicyExtraParams(skillDeployPath, lifecycleHook));
    }

    /**
     * 解析默认沙箱服务声明（与 {@code findServer(null)} 语义一致：取首个声明）.
     *
     * @param externalProps 出站策略属性
     * @return 默认沙箱服务，未声明任何服务时为 Optional.empty
     */
    private static Optional<AgentCoreExternalProperties.SandboxServer> defaultServer(
            AgentCoreExternalProperties externalProps) {
        List<AgentCoreExternalProperties.SandboxServer> servers = externalProps.getSandbox().getServers();
        if (servers == null || servers.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(servers.get(0));
    }

    /**
     * 从装配结果列表构建 HostedAgentDefinitions（不可变 Builder，一次性 build）.
     *
     * <p>首个声明实例 = 默认实例（不显式调用 defaultAgent()，pr-188 隐式默认取首个登记者）。</p>
     *
     * @param results 装配结果列表
     * @return 不可变 HostedAgentDefinitions
     */
    public static HostedAgentDefinitions buildDefinitions(List<InstanceAssemblyResult> results) {
        HostedAgentDefinitions.Builder builder = HostedAgentDefinitions.builder();
        for (InstanceAssemblyResult result : results) {
            builder.add(result.getInstanceName(), result.getHandler());
        }
        return builder.build();
    }

    /**
     * Rollback assembled instances (called on fail-fast).
     *
     * <p>Design doc §3.10: calls handler.stop() (if started) + DeepAgent.destroy()
     * for each assembled instance. In hosted mode, stop() is short-circuited by
     * isHostedRuntime gate, but the call is kept for design consistency.</p>
     *
     * @param results list of assembled instance results to roll back
     */
    private static void rollback(List<InstanceAssemblyResult> results) {
        for (InstanceAssemblyResult result : results) {
            try {
                // Call handler.stop() first (design doc §3.10)
                EdpaExtHandler handler = result.getHandler();
                if (handler != null) {
                    handler.stop();
                }
                // Then call DeepAgent.destroy() to release agent-core global registry traces
                EdpaExtHandler.InitResult init = result.getInitResult();
                if (init != null && init.getDeepAgent() != null) {
                    DeepAgent deepAgent = init.getDeepAgent();
                    if (deepAgent.isInitialized()) {
                        deepAgent.destroy();
                    }
                }
                LOGGER.warn("[EDPA-ROLLBACK] instance '{}' rolled back (handler.stop + DeepAgent.destroy)",
                        result.getInstanceName());
            } catch (IllegalStateException | NullPointerException e) {
                LOGGER.error("[EDPA-ROLLBACK] instance '{}' rollback exception",
                        result.getInstanceName(), e);
            }
        }
    }

    private static void logInstanceReady(String name, InstanceConfigMerger.MergedConfig merged,
            EdpaExtHandler.InitResult initResult) {
        EdpaSpringBootConfig config = merged.getConfig();
        DeepAgentProperties properties = merged.getDeepProps();
        String model = properties != null && properties.getModel() != null
                ? properties.getModel().getModel() : null;
        String apiBase = properties != null && properties.getBackend() != null
                ? properties.getBackend().getApiBase() : null;

        LOGGER.info("[EDPA-MULTI] instance '{}' assembly completed: "
                        + "scenario={}, workspace={}, maxIterations={}, model={}, "
                        + "backend.apiBase={}, initialized={}",
                name,
                config.getScenarioHome(),
                merged.getWorkspacePath(),
                config.getMaxIterations(),
                model,
                apiBase,
                initResult.getDeepAgent().isInitialized());
    }

    /**
     * A2A 卡片技能一致性校验（设计文档 §3.8）.
     *
     * <p>在 registerSkills 完成后，逐实例从 SkillManager.getNames() 提取该实例实际注册的技能名集合，
     * 与 YAML 声明的 a2a.agents.&lt;实例名&gt;.skills[].id 比对，不一致则 fail-fast。</p>
     *
     * @param results               装配结果列表
     * @param instanceDeclaredSkills  每个实例声明的 A2A 卡片技能 ID 集合（key=实例名，value=技能 ID 集合）
     * @throws IllegalStateException 任一实例声明与实际注册不一致
     */
    public static void validateCardSkillConsistency(
            List<InstanceAssemblyResult> results, Map<String, Set<String>> instanceDeclaredSkills) {
        if (instanceDeclaredSkills == null || instanceDeclaredSkills.isEmpty()) {
            LOGGER.info("[EDPA-MULTI] no A2A card skills declared, skip consistency check");
            return;
        }

        for (InstanceAssemblyResult result : results) {
            String instanceName = result.getInstanceName();
            Set<String> declaredSkills = instanceDeclaredSkills.get(instanceName);

            // 该实例未声明 skills → 跳过（允许某些实例不声明卡片技能）
            if (declaredSkills == null || declaredSkills.isEmpty()) {
                LOGGER.info("[EDPA-MULTI] instance '{}' no A2A card skills declared, skip check", instanceName);
                continue;
            }

            Set<String> actualSkillNames = new TreeSet<>();
            try {
                DeepAgent deepAgent = result.getInitResult().getDeepAgent();
                if (deepAgent != null && deepAgent.getAgent() != null
                        && deepAgent.getAgent().getSkillUtil() != null
                        && deepAgent.getAgent().getSkillUtil().hasSkill()) {
                    List<String> names = deepAgent.getAgent().getSkillUtil().getSkillManager().getNames();
                    actualSkillNames.addAll(names);
                }
            } catch (NullPointerException | IllegalStateException e) {
                LOGGER.warn("[EDPA-MULTI] instance '{}' failed to extract skill names from SkillManager",
                        instanceName, e);
            }

            if (!actualSkillNames.equals(declaredSkills)) {
                Set<String> missing = new TreeSet<>(declaredSkills);
                missing.removeAll(actualSkillNames);
                Set<String> extra = new TreeSet<>(actualSkillNames);
                extra.removeAll(declaredSkills);
                throw new IllegalStateException(
                        "EDPA_INSTANCE_CARD_SKILLS_MISMATCH: instance '" + instanceName
                                + "' A2A card skills declaration mismatch with SkillManager: "
                                + "declared=" + declaredSkills
                                + ", actual=" + actualSkillNames
                                + ", missing=" + missing
                                + ", extra=" + extra);
            }
            LOGGER.info("[EDPA-MULTI] instance '{}' A2A card skill consistency check passed: skills={}",
                    instanceName, actualSkillNames);
        }
    }
}
