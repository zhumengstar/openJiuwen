/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.da.config.DaEngineConfiguration;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * DA 兼容适配层就绪检查端点（feature doc §4：/health 探活、/ready 组件检查）。
 *
 * <p>/health 探活由 runtime 既有 probe HealthController 承载（agent-service-app），
 * 本类不重复暴露；/ready 检查 PG 连接（启用时）、模型客户端配置、工具注册表配置
 * 三项组件，任一启用组件不就绪即 503。端点不在 /agent/** 之下，不经服务间
 * 认证过滤器（探活通道惯例）。</p>
 *
 * <p>另带两项部署接线明细（见 {@link DaDeploymentCheck}）：toolServices（各服务化工具服务
 * 是否配了地址、能否探通）、dataDir（工作区是否是数据目录下的 sessions）。它们只做提示、不参与就绪判定，
 * 启动完成时把不对的地方打 WARN。toolServices 读的是探活缓存（{@link DaToolServiceProbes}，30 秒刷新一次，
 * 在单独的线程里探），/ready 请求本身不发网络请求。</p>
 *
 * @since 0.1.1
 */
@RestController
@ConditionalOnProperty(prefix = "deepanalyze.compat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DaHealthController implements DisposableBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaHealthController.class);

    private static final long TOOL_SERVICE_PROBE_TTL_MILLIS = 30_000L;

    private final ObjectProvider<DaSharedPgRepository> pgRepositoryProvider;
    private final ObjectProvider<DaMediaStore> mediaStoreProvider;
    private final DaProperties daProperties;
    private final ObjectProvider<DaDataProperties> dataPropertiesProvider;

    // 单线程、队列只容一个任务：DaToolServiceProbes 保证同一时刻只有一轮刷新，多出来的提交按拒绝处理
    private final ExecutorService probeExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(1), DaHealthController::newProbeThread);
    private final DaToolServiceProbes toolServiceProbes;

    private final ObjectProvider<AgentCoreExternalProperties> externalPropertiesProvider;

    /**
     * 构造健康端点。
     *
     * @param pgRepositoryProvider 共享 PG 数据面（未配置时为空）
     * @param mediaStoreProvider 媒体元数据访问（未配置时为空）
     * @param daProperties DA 宿主配置
     * @param dataPropertiesProvider 共享数据面配置（数据目录）
     * @param externalPropertiesProvider 外部服务配置（沙箱开关与地址）
     */
    public DaHealthController(ObjectProvider<DaSharedPgRepository> pgRepositoryProvider,
            ObjectProvider<DaMediaStore> mediaStoreProvider, DaProperties daProperties,
            ObjectProvider<DaDataProperties> dataPropertiesProvider,
            ObjectProvider<AgentCoreExternalProperties> externalPropertiesProvider) {
        this.externalPropertiesProvider = externalPropertiesProvider;
        this.pgRepositoryProvider = pgRepositoryProvider;
        this.mediaStoreProvider = mediaStoreProvider;
        this.daProperties = daProperties;
        this.dataPropertiesProvider = dataPropertiesProvider;
        this.toolServiceProbes = new DaToolServiceProbes(
                () -> DaDeploymentCheck.toolServices(daProperties.getToolServices(), DaDeploymentCheck::probedState),
                DaDeploymentCheck.toolServices(daProperties.getToolServices(), url -> DaDeploymentCheck.PROBING),
                TOOL_SERVICE_PROBE_TTL_MILLIS, System::currentTimeMillis, probeExecutor);
    }

    /**
     * 就绪检查：PG 连接（启用时）、模型客户端配置、工具注册表配置。
     *
     * @return 就绪 200 / 未就绪 503，components 明细随回
     */
    @GetMapping("/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("pg", pgStatus());
        components.put("model", modelStatus());
        components.put("media", mediaStatus());
        components.put("toolRegistry", toolRegistryStatus());
        components.put("toolServices", toolServiceProbes.current());
        components.put("dataDir", dataDirStatus());
        components.put("sandbox", sandboxStatus());
        boolean isReady = components.values().stream().noneMatch("down"::equals);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", isReady ? "ready" : "not_ready");
        body.put("components", components);
        return ResponseEntity.status(isReady ? 200 : 503).body(body);
    }

    private String pgStatus() {
        DaSharedPgRepository pg = pgRepositoryProvider.getIfAvailable();
        if (pg == null) {
            return "disabled";
        }
        return pg.ping() ? "up" : "down";
    }

    private String modelStatus() {
        Map<String, Object> backend = daProperties.getModel().getBackend();
        boolean isConfigured = backend != null && backend.get("api_key") != null
                && (backend.get("base_url") != null || backend.get("api_base") != null);
        return isConfigured ? "up" : "down";
    }

    private String mediaStatus() {
        return mediaStoreProvider.getIfAvailable() == null ? "disabled" : "up";
    }

    /**
     * 启动完成时自检一次部署接线，不对的地方打 WARN（服务化工具服务这时可能还没起，探不通只是提示）。
     * 服务化工具服务在探活线程里探，探完再打，不拖慢启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warnDeploymentWiring() {
        toolServiceProbes.refresh(states -> states.forEach(this::warnIfNeeded));
        warnIfNeeded("dataDir", dataDirStatus());
        warnIfNeeded("sandbox", sandboxStatus());
    }

    /**
     * 关停探活线程（正在探的那一轮随之结束）。
     */
    @Override
    public void destroy() {
        probeExecutor.shutdownNow();
    }

    private static Thread newProbeThread(Runnable task) {
        Thread thread = Executors.defaultThreadFactory().newThread(task);
        thread.setName("da-ready-probe");
        thread.setDaemon(true);
        return thread;
    }

    private void warnIfNeeded(String component, String state) {
        String advice = DaDeploymentCheck.advice(component, state);
        if (!advice.isEmpty()) {
            LOGGER.warn("deployment check {}={}: {}", component, state, advice);
        }
    }

    private String dataDirStatus() {
        DaDataProperties data = dataPropertiesProvider.getIfAvailable();
        return DaDeploymentCheck.dataDir(daProperties.getWorkspace().getRoot(),
                data == null ? null : data.getMediaDir());
    }

    // 文件与命令类工具的执行去处：local / sandbox / not_configured（开关打开但没配地址，这些工具不执行）
    private String sandboxStatus() {
        return switch (DaEngineConfiguration.sandboxMode(externalPropertiesProvider.getIfAvailable())) {
            case LOCAL -> "local";
            case SANDBOX -> "sandbox";
            case NOT_CONFIGURED -> DaDeploymentCheck.NOT_CONFIGURED;
        };
    }

    private String toolRegistryStatus() {
        String fallbackDir = daProperties.getSkills().getLocalFallbackDir();
        boolean isConfigured = fallbackDir != null && !fallbackDir.isBlank()
                && Files.isDirectory(Path.of(fallbackDir));
        return isConfigured ? "up" : "disabled";
    }
}
