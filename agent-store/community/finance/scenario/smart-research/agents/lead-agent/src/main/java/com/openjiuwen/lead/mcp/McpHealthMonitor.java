/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import com.openjiuwen.lead.orchestrator.alert.AlertEvaluator;
import com.openjiuwen.lead.orchestrator.RegistryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * McpHealthMonitor — MCP 服务健康检查（契约 C9.4）。
 * 
 * <p><b>复用 HealthMonitor 模式</b>（同包 @Scheduled + 状态机 + RestTemplate 探测 + AlertEvaluator），
 * 数据源换 McpServiceRegistry，探 MCP 服务的 {@code GET /health}（SSE/HTTP 类）。
 * stdio 类 MCP 服务无法 HTTP 探活，跳过（标 unknown）。
 * 
 * <p>状态机：online →（探活失败）→ suspect →（连续 3 次失败）→ dead。
 * MCP 服务掉线 → 标 dead → 告警（AlertEvaluator）+ 路由时跳过（McpServiceRegistry.get 返回 null 时不下发）。
 * 
 * <p>探活按传输类型分流（{@link McpProbeUtil}）：streamable_http 走 POST initialize 握手
 * （裸 GET /health 对 Streamable HTTP 必返 404 "Invalid session id" 会被误判 dead）；
 * sse/其他 HTTP 类走 GET /health。stdio 类无法 HTTP 探活，跳过。
 *
 * @author lead-agent
 * @since v1.0.0
 */
@Component
public class McpHealthMonitor {
    private static final Logger log = LoggerFactory.getLogger(McpHealthMonitor.class);

    private final McpServiceRegistry registry;
    private final AlertEvaluator alertEvaluator;
    private final ConcurrentMap<String, McpHealth> healthMap = new ConcurrentHashMap<>();

    public McpHealthMonitor(McpServiceRegistry registry, AlertEvaluator alertEvaluator) {
        this.registry = registry;
        this.alertEvaluator = alertEvaluator;
    }

    /**
     * 每 30s 探活所有 MCP 服务（streamable_http 走 initialize 握手，sse 走 GET /health）。stdio 类跳过。 
     */
    @Scheduled(fixedDelay = 30_000)
    public void probeMcpServices() {
        for (McpServiceConfig config : registry.listAll()) {
            // stdio 类无法 HTTP 探活，跳过
            if ("stdio".equals(config.getClientType())) {
                continue;
            }
            String name = config.getName();
            McpHealth h = healthMap.computeIfAbsent(name, k -> new McpHealth());
            try {
                McpProbeUtil.probe(config.getEndpoint(), config.getClientType(), config.getAuthHeaders());
                h.state = "online";
                h.probeFailures = 0;
            } catch (IOException e) {
                // 边界兜底：MCP 服务探活失败（连接/超时/HTTP 非 2xx/响应非 JSON-RPC），驱动 online/suspect/dead 状态机
                h.probeFailures++;
                if (h.probeFailures >= 3) {
                    h.state = "dead";
                    log.warn("MCP service {} probe failed {} times → dead: {}", name, h.probeFailures, e.getMessage());
                    // 告警（复用 AlertEvaluator，构造伪 AgentEntry 触发 AGENT_DEAD 规则）
                    alertMcpDown(config);
                } else {
                    if ("online".equals(h.state)) {
                        h.state = "suspect";
                    }
                    log.debug("MCP service {} probe failed ({}/3): {}", name, h.probeFailures, e.getMessage());
                }
            }
        }
    }

    /**
     * MCP 服务是否可用（路由下发前判）。 
     *
     * @param serviceName 服务名称。
     * @return 返回布尔结果。
     */
    public boolean isAvailable(String serviceName) {
        McpHealth h = healthMap.get(serviceName);
        return h == null || "online".equals(h.state); // 未探活过的默认可用
    }

    private void alertMcpDown(McpServiceConfig config) {
        // 复用 AlertEvaluator 的 AGENT_DEAD 规则告警（MCP 服务掉线）
        RegistryService.AgentEntry pseudo = new RegistryService.AgentEntry();
        pseudo.setAgentId("mcp:" + config.getName());
        pseudo.setDisplayName("MCP服务:" + config.getName());
        pseudo.setStatus("dead");
        alertEvaluator.evaluate(pseudo, pseudo.getDisplayName());
    }

    private static class McpHealth {
        volatile String state = "online";
        volatile int probeFailures = 0;
    }
}
