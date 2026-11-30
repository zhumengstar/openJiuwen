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

package com.openjiuwen.edp.lifecycle;

import com.openjiuwen.edp.config.EdpConfigValidator;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.sandbox.SandboxInstanceSupport;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceDeployer;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.edp.service.SkillPackService;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.ContainerManager;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistryBootstrap;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxNotFoundException;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxOperationException;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxRecreateExhaustedException;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.spec.lifecycle.AgentInitHook;
import com.openjiuwen.service.spec.lifecycle.AgentLifecycleContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 沙箱初始化生命周期钩子 -- 替代 EdpaExtHandler.performInit() 手动初始化。
 *
 * <p>享受 AgentLifecycleBootstrap 的 initFailFast 保障（失败快速终止整个应用）。
 * 创建 SysOperation 双模式门面并注册到 AgentLifecycleContext。</p>
 *
 * @since 2024-01-01
 *
 */

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@ConditionalOnProperty(prefix = "deep-agent.sandbox", name = "enabled", havingValue = "true")
public class SandboxInitHook implements AgentInitHook {
    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxInitHook.class);

    @Autowired
    private EdpaSpringBootConfig springBootConfig;

    @Autowired
    private SandboxFallbackPolicy fallbackPolicy;

    @Autowired
    private SandboxWorkspaceRegistry workspaceRegistry;

    @Autowired
    private EdpSandboxLifecycleHook sandboxLifecycleHook;

    @Autowired(required = false)
    @SuppressWarnings("rawtypes")
    private AgentCoreSandboxClientFactory sandboxClientFactory;

    @Autowired(required = false)
    private CredentialDecryptor credentialDecryptor;

    @Override
    /**
     * On init.
     *
     * @param context the context value
     */
    public void onInit(AgentLifecycleContext context) throws Exception {
        SandboxConfig config = springBootConfig.getSandbox();
        // fail-fast 校验：sandbox enabled 但 service-url 为空时立即报错
        EdpConfigValidator.validateSandboxConfig(config);
        if (config == null || !config.isEnabled()) {
            LOGGER.info("[EDP-SANDBOX] Sandbox disabled, skipping init");
            return;
        }

        LOGGER.info("[EDP-SANDBOX] SandboxInitHook starting, mode={}, serviceUrl={}",
                config.isEnabled() ? "SANDBOX" : "LOCAL", config.getServiceUrl());

        // 1. 凭据解密
        String serviceUrl = decryptIfNeeded(config.getServiceUrl());

        // 2. 构建 LocalWorkConfig（LOCAL 路径，含白名单/危险命令拦截）
        LocalWorkConfig localWorkConfig = LocalWorkConfig.builder().workDir(System.getProperty("user.dir")).build();

        // 3. 多实例形态按实例循环（per-instance gatewayConfig / 资产注册 / acquire / 归属 ThreadLocal）；
        //    单实例走默认实例（隔离键与部署路径保持原值）
        LinkedHashMap<String, InstanceConfig> instances = springBootConfig.getInstances();
        if (instances != null && !instances.isEmpty()) {
            for (String name : instances.keySet()) {
                initForInstance(context, name, config, serviceUrl, localWorkConfig);
            }
        } else {
            initForInstance(context, SandboxWorkspaceRegistry.DEFAULT_INSTANCE_NAME, config, serviceUrl,
                    localWorkConfig);
        }

        LOGGER.info("[EDP-SANDBOX] SandboxInitHook completed: mode={}, path={}",
                config.isEnabled() ? OperationMode.SANDBOX : OperationMode.LOCAL,
                sandboxClientFactory != null ? "governed" : "direct");
    }

    private void initForInstance(AgentLifecycleContext context, String instanceName, SandboxConfig config,
            String serviceUrl, LocalWorkConfig localWorkConfig) {
        // 构建 SandboxGatewayConfig（SANDBOX 路径，多实例派生隔离键与部署路径）
        SandboxGatewayConfig gatewayConfig = buildGatewayConfig(config, serviceUrl, instanceName);

        // 构建 SysOperationCard
        SysOperationCard sysOpCard = SysOperationCard.builder().id("edp_sysop")
                .mode(config.isEnabled() ? OperationMode.SANDBOX : OperationMode.LOCAL).workConfig(localWorkConfig)
                .gatewayConfig(gatewayConfig).build();

        // 创建 SysOperation 和治理装饰 SandboxClient（仅单实例形态：多实例的 per-instance
        // delegate 由 EdpaMultiInstanceAssembler 装配链路构建，此处不重复创建）
        SandboxClient decoratedClient = SandboxInstanceSupport.isDefaultInstance(instanceName)
                ? createDecoratedSandboxClientIfNeeded(config).orElse(null)
                : null;
        SysOperation sysOp = new SysOperation(sysOpCard);
        SandboxRegistryBootstrap.ensureInitialized();
        if (SandboxInstanceSupport.isDefaultInstance(instanceName)) {
            context.setAttribute("sysOperation", sysOp);
            context.setAttribute("sandboxConfig", config);
            context.setAttribute("decoratedSandboxClient", decoratedClient);
        }

        // 注册工作区资产（启动期部署与重建重部署共用同一份清单；多实例派生部署路径）
        registerWorkspaceAssets(instanceName, config, serviceUrl);

        // 自动创建沙箱容器（ContainerManager.acquire，触发 after_create 定向部署）
        acquireSandboxContainerIfNeeded(context, gatewayConfig, config, instanceName);
        LOGGER.info("[EDP-SANDBOX] instance init completed: instance={}, isolationKey={}", instanceName,
                gatewayConfig.getIsolation() != null ? gatewayConfig.getIsolation().getCustomId() : null);
    }

    private Optional<SandboxClient> createDecoratedSandboxClientIfNeeded(SandboxConfig config) {
        if (sandboxClientFactory == null) {
            LOGGER.info("[EDP-SANDBOX] Path 1: SysOperation with direct SandboxClient");
            return Optional.empty();
        }
        LOGGER.info("[EDP-SANDBOX] Path 2: Using AgentCoreSandboxClientFactory (governed)");
        try {
            SandboxClient decoratedClient = sandboxClientFactory.create();

            // 修复：Spring Boot YAML 绑定 Map<String, Object> 时会将嵌套列表转为带数字键的 LinkedHashMap，
            // 导致 jiuwenswarm Pydantic 校验失败（期望 JSON 数组，实际收到 JSON 对象）。
            // 此处将 SandboxInitHook 构建的 filesystem_policy（含正确 Java List）注入到 delegate 的 extraParams 中，
            // 确保 DecoratingSandboxClient 创建沙箱时传递正确的 filesystem_policy。
            injectFilesystemPolicyIntoDelegate(decoratedClient, config.getSkillDeployPath());
            LOGGER.info("[EDP-SANDBOX] DecoratingSandboxClient created and filesystem_policy injected");
            return Optional.of(decoratedClient);
        } catch (IllegalStateException e) {
            LOGGER.warn("[EDP-SANDBOX] Failed to create DecoratingSandboxClient, using direct mode: {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 按需自动创建沙箱容器（{@code ContainerManager.acquire}，触发 after_create 定向部署）。
     *
     * <p>获取失败按统一降级策略处置（{@link #handleAcquireFailure}）；
     * 执行期间设置工作区归属 ThreadLocal，使生命周期回调能路由到正确实例。
     * 多实例循环共用同一共享 {@link ContainerManager}（见
     * {@link #sharedContainerManager}），关闭时统一释放全部实例的容器。</p>
     *
     * @param context       生命周期上下文（成功时挂载 containerManager 属性）
     * @param gatewayConfig 沙箱网关配置
     * @param config        沙箱配置
     * @param instanceName  实例名（多实例派生隔离键的组成部分）
     */
    private void acquireSandboxContainerIfNeeded(AgentLifecycleContext context, SandboxGatewayConfig gatewayConfig,
            SandboxConfig config, String instanceName) {
        if (!config.isAutoCreateOnStartup()) {
            return;
        }
        workspaceRegistry.setAttribution(instanceName);
        try {
            ContainerManager containerMgr = sharedContainerManager(context);
            String isolationKey = resolveIsolationKey(gatewayConfig);
            containerMgr.acquire(isolationKey, gatewayConfig);
            LOGGER.info("[EDP-SANDBOX] Sandbox container acquired: key={}", isolationKey);
        } catch (SandboxOperationException | SandboxNotFoundException | SandboxRecreateExhaustedException
                | IllegalStateException e) {
            handleAcquireFailure(e, config, instanceName);
        } finally {
            workspaceRegistry.clearAttribution();
        }
    }

    /**
     * 获取共享容器管理器（context 中不存在时创建并登记）。
     *
     * <p>多实例循环必须共用同一 {@code ContainerManager}：逐实例新建并覆盖
     * context 属性会丢弃前序实例的容器句柄，导致关闭时仅能释放最后一个实例
     * 的容器，其余实例泄漏。共享实例的 {@code keys()} 聚合全部实例的句柄，
     * {@code SandboxShutdownHook} 据此逐一释放。</p>
     *
     * @param context 生命周期上下文
     * @return 共享容器管理器
     */
    ContainerManager sharedContainerManager(AgentLifecycleContext context) {
        ContainerManager existing = context.getAttribute("containerManager");
        if (existing != null) {
            return existing;
        }
        ContainerManager created = new ContainerManager();
        context.setAttribute("containerManager", created);
        return created;
    }

    /**
     * 启动期沙箱容器获取失败的策略处置（统一降级策略唯一消费点之一）。
     *
     * @param cause        获取失败原因
     * @param config       沙箱配置（错误信息中携带 service-url）
     * @param instanceName 获取失败的实例名（降级日志实例身份）
     * @throws IllegalStateException 策略为 FAIL 时抛出，终止应用启动（fail-fast）
     */
    private void handleAcquireFailure(RuntimeException cause, SandboxConfig config, String instanceName) {
        LOGGER.warn("[EDP-SANDBOX] Sandbox container acquire failed: {}", cause.getMessage());
        if (fallbackPolicy == SandboxFallbackPolicy.LOCAL_EXECUTE) {
            LOGGER.warn("[EDP-SANDBOX-FALLBACK] instance={}, executedOn=none, reason={}", instanceName,
                    cause.getMessage());
            return;
        }
        throw new IllegalStateException("Sandbox acquire failed, instance=" + instanceName + ", service-url="
                + config.getServiceUrl() + ", reason=" + cause.getMessage(), cause);
    }

    /**
     * 注册实例工作区资产（启动期部署与重建重部署共用同一份资产清单）。
     *
     * <p>按实例名派生部署路径并构建 per-instance 部署器登记到注册表；
     * 生命周期回调与 rail 前置检查经注册表按实例路由。</p>
     *
     * @param instanceName 实例名
     * @param config       沙箱配置
     * @param serviceUrl   沙箱服务地址
     */
    private void registerWorkspaceAssets(String instanceName, SandboxConfig config, String serviceUrl) {
        Path skillsDir = resolveSkillsDir().orElse(null);
        String deployPath = SandboxInstanceSupport.deriveSkillDeployPath(config.getSkillDeployPath(), instanceName);
        SandboxWorkspaceDeployer deployer = new SandboxWorkspaceDeployer(instanceName, skillsDir,
                deployPath, serviceUrl, config.getExecTimeoutSeconds(), new SkillPackService());
        workspaceRegistry.register(instanceName, deployer);
        LOGGER.info("[EDP-SANDBOX] Workspace assets registered: instance={}, skillsDir={}, deployPath={}",
                instanceName, skillsDir, deployPath);
    }

    // === 辅助方法 ===

    private String decryptIfNeeded(String value) {
        if (credentialDecryptor != null && value != null && !value.isBlank()) {
            return credentialDecryptor.decrypt(value);
        }
        return value;
    }

    /**
     * 构建 direct 路径的沙箱网关配置（含实例派生的隔离键与部署路径）。
     *
     * <p>customId 派生为 {@code {prefix}-{instanceName}}，skillDeployPath 派生为
     * {@code {配置值}/{instanceName}}（默认实例保持原值），launcher 携带文件系统策略与
     * 生命周期回调注入点。</p>
     *
     * @param config       沙箱配置
     * @param serviceUrl   沙箱服务地址
     * @param instanceName 实例名
     * @return 沙箱网关配置
     */
    private SandboxGatewayConfig buildGatewayConfig(SandboxConfig config, String serviceUrl, String instanceName) {
        ContainerScope scope = parseContainerScope(config.getContainerScope());

        String customId = SandboxInstanceSupport.deriveCustomId(config.getSandboxIdPrefix(), instanceName);
        String skillDeployPath = SandboxInstanceSupport.deriveSkillDeployPath(config.getSkillDeployPath(),
                instanceName);

        SandboxIsolationConfig isolation = SandboxIsolationConfig.builder().containerScope(scope)
                .customId(customId).build();

        Map<String, Object> params = new HashMap<>();
        params.put("root_path", skillDeployPath);
        if (config.getExcludedCommands() != null && !config.getExcludedCommands().isBlank()) {
            params.put("excluded_commands", config.getExcludedCommands());
        }

        return SandboxGatewayConfig.builder().gatewayUrl(serviceUrl).timeoutSeconds(config.getExecTimeoutSeconds())
                .isolation(isolation)
                .launcherConfig(SandboxLauncherConfig.builder().launcherType("pre_deploy").sandboxType("jiuwenbox")
                        .baseUrl(serviceUrl).onStop(config.getOnStop())
                        .extraParams(buildSandboxPolicyExtraParams(skillDeployPath)).build())
                .params(params).build();
    }

    /**
     * 构建 jiuwenbox 沙箱文件系统策略 extraParams。
     *
     * <p>jiuwenswarm 默认使用 code-agent-policy.yaml，该策略将整个根目录以只读方式挂载，
     * read_write 为空。此处通过 policy_mode=append 追加可写路径，
     * 使技能部署路径在沙箱内可写，否则 uploadFile 会因 Read-only file system 失败。</p>
     *
     * <p>注入点必须在本方法内部：governed 路径 {@code injectFilesystemPolicyIntoDelegate}
     * 会用本方法返回值整体替换 delegate 的 extraParams，加在别处会被替换冲掉。
     * 本方法同时注入生命周期回调（工作区重部署触发落点）与
     * {@code fallback_on_failure=false}（core provider 恒不降级，降级决策统一在 rail 层）。</p>
     *
     * @param skillDeployPath 技能部署路径（如 /app/skills）
     * @return extraParams Map，包含 policy、policy_mode、lifecycle_hook、fallback_on_failure
     */
    private Map<String, Object> buildSandboxPolicyExtraParams(String skillDeployPath) {
        Map<String, Object> filesystemPolicy = new HashMap<>();
        filesystemPolicy.put("read_write", List.of(skillDeployPath));
        filesystemPolicy.put("directories", List.of(Map.of("path", skillDeployPath, "permissions", "0755")));

        Map<String, Object> policy = new HashMap<>();
        policy.put("filesystem_policy", filesystemPolicy);

        Map<String, Object> extraParams = new HashMap<>();
        extraParams.put("policy", policy);
        extraParams.put("policy_mode", "append");
        extraParams.put("lifecycle_hook", sandboxLifecycleHook);
        extraParams.put("fallback_on_failure", false);
        return extraParams;
    }

    private ContainerScope parseContainerScope(String value) {
        if (value == null || value.isBlank()) {
            return ContainerScope.SESSION;
        }
        try {
            return ContainerScope.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ContainerScope.SESSION;
        }
    }

    /**
     * 将 filesystem_policy 注入到 DecoratingSandboxClient 的 delegate.config 中。
     *
     * <p>Spring Boot YAML 绑定 {@code Map<String, Object>} 时，嵌套 YAML 列表会被转换为
     * 带数字键的 LinkedHashMap（如 {@code {"0": "/app/skills"}}），而非正确的 Java List
     * （如 {@code ["/app/skills"]}）。序列化为 JSON 后变成 {@code {"0":"/app/skills"}}
     * 而非 {@code ["/app/skills"]}，导致 jiuwenswarm Pydantic 校验失败。</p>
     *
     * <p>此方法使用 {@link #buildSandboxPolicyExtraParams(String)} 构建的含正确 Java List 的
     * filesystem_policy，覆盖 YAML 绑定的畸形数据，确保 DecoratingSandboxClient 创建沙箱时
     * 传递正确的 filesystem_policy（JSON 数组格式）。</p>
     *
     * @param decoratedClient DecoratingSandboxClient 实例
     * @param skillDeployPath 技能部署路径（如 /app/skills）
     */
    private void injectFilesystemPolicyIntoDelegate(SandboxClient decoratedClient, String skillDeployPath) {
        try {
            SandboxGatewayConfig delegateConfig = decoratedClient.getConfig();
            if (delegateConfig != null && delegateConfig.getLauncherConfig() != null) {
                Map<String, Object> correctExtraParams = buildSandboxPolicyExtraParams(skillDeployPath);
                delegateConfig.getLauncherConfig().setExtraParams(correctExtraParams);
                LOGGER.info("[EDP-SANDBOX] filesystem_policy injected into DecoratingSandboxClient delegate config");
            }
        } catch (IllegalStateException e) {
            LOGGER.warn("[EDP-SANDBOX] Failed to inject filesystem_policy into delegate config: {}", e.getMessage());
        }
    }

    /**
     * 包装 SandboxOperationSupport.resolveIsolationKey 以简化异常处理
     *
     * @param config the config value
     * @return the result
     */
    private String resolveIsolationKey(SandboxGatewayConfig config) {
        try {
            return com.openjiuwen.core.sysop.sandbox.SandboxOperationSupport.resolveIsolationKey(config);
        } catch (NullPointerException | IllegalArgumentException e) {
            return config.getIsolation() != null && config.getIsolation().getCustomId() != null
                    ? config.getIsolation().getCustomId()
                    : "edp_default";
        }
    }

    /**
     * 从 springBootConfig.scenarioHome 解析技能目录路径
     *
     * @return the result
     */
    private Optional<Path> resolveSkillsDir() {
        String scenarioHome = springBootConfig.getScenarioHome();
        if (scenarioHome == null || scenarioHome.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(Path.of(scenarioHome).toAbsolutePath().normalize().resolve("skills"));
    }
}
