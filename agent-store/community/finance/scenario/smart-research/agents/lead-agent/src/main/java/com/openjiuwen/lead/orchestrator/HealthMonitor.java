/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.orchestrator.alert.AlertEvaluator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * HealthMonitor — 健康检测与状态监控（框架方案 §5.3）。
 * 
 * <p>这是框架需新建的核心基础设施（jiuwenswarm heartbeat 仅定时探活无状态机，agent-runtime-java 仅基础探针）。
 * 
 * <p>三层检测机制：
 * <ol>
 *   <li>心跳检测（被动）：Agent 每 10s 向 Redis 写心跳 key（TTL 30s），Monitor 每 5s 扫描</li>
 *   <li>主动探测：对 suspect 状态的 Agent，调用 A2A {@code GET /health}，连续 3 次失败标记 dead</li>
 *   <li>负载采集：HealthCheck 响应含 active_tasks/cpu/memory，供 Router 负载均衡</li>
 * </ol>
 * 
 * <p>状态机：online →(心跳超时)→ suspect →(3次探测失败)→ dead；dead →(心跳恢复+探测成功)→ online。
 * 
 * <p>当前骨架实现状态机，心跳走内存，待 Phase 1 接入 Redis + 主动 HTTP 探测 + 告警（企业微信/钉钉）。
 *
 * @since v1.0.0
 */
@Component
public class HealthMonitor {
    private static final Logger log = LoggerFactory.getLogger(HealthMonitor.class);

    private final RegistryService registry;
    private final AlertEvaluator alertEvaluator;
    private final ConcurrentMap<String, AgentHealth> healthMap = new ConcurrentHashMap<>();
    private final RestTemplate rest = new RestTemplate();

    public HealthMonitor(RegistryService registry, AlertEvaluator alertEvaluator) {
        this.registry = registry;
        this.alertEvaluator = alertEvaluator;
    }

    /**
     * 心跳上报（Agent 调用，更新负载）。按副本（agentId+endpoint）——同 agentId 多副本各自独立心跳。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @param loadRatio 负载比例。
     */
    public void onHeartbeat(String agentId, String endpoint, double loadRatio) {
        String key = agentId + "|" + (endpoint == null ? "" : endpoint);
        AgentHealth h = healthMap.computeIfAbsent(key, k -> new AgentHealth());
        h.agentId = agentId;
        h.endpoint = endpoint;
        h.lastHeartbeatAt = System.currentTimeMillis();
        h.loadRatio = loadRatio;
        if ("suspect".equals(h.state) || "dead".equals(h.state)) {
            h.state = "online";
            registry.updateStatus(agentId, endpoint, "online");
            log.info("Agent {} @ {} recovered to online", agentId, endpoint);
        }
        registry.updateLoad(agentId, endpoint, loadRatio);
    }

    /**
     * 每 5s 扫描心跳超时 + 评估指标型告警（并发/延迟/错误率）。 
     */
    @Scheduled(fixedDelay = 5000)
    public void scanHeartbeats() {
        long now = System.currentTimeMillis();
        healthMap.forEach((key, h) -> {
            if (now - h.lastHeartbeatAt > 30_000 && "online".equals(h.state)) {
                h.state = "suspect";
                h.probeFailures = 0;
                registry.updateStatus(h.agentId, h.endpoint, "suspect");
                log.warn("Agent {} @ {} heartbeat timeout → suspect", h.agentId, h.endpoint);
            }
        });
        // 评估 A2A 智能体的指标型告警（HIGH_CONCURRENCY/HIGH_LATENCY/HIGH_ERROR_RATE）。
        // 这三条度量的是 lead→子智能体 A2A 往返与副本负载，对进程内 Agent（internal://example.internal/…）无意义，
        // 故此处直接跳过（判据单源在 AgentEntry#isInProcess；2026-10-13 起平台现役智能体全为进程内，
        // 即「无 A2A 智能体则不再监控告警」）。AGENT_DEAD 在 probeSuspects 状态变化时触发，此处不重复。
        for (RegistryService.AgentEntry entry : registry.listAll()) {
            if ("online".equals(entry.getStatus()) && !entry.isInProcess()) {
                alertEvaluator.evaluate(entry, entry.getDisplayName());
            }
        }
    }

    /**
     * 对 suspect Agent 主动探测：GET endpoint/health。
     * 成功 → online（并记录延迟）；失败 → probeFailures++，连续 3 次 → dead。 
     */
    @Scheduled(fixedDelay = 5000)
    public void probeSuspects() {
        healthMap.forEach((key, h) -> {
            if (!"suspect".equals(h.state)) {
                return;
            }
            RegistryService.AgentEntry entry = registry.getByEndpoint(h.agentId, h.endpoint);
            if (entry == null || entry.getEndpoint() == null) {
                return;
            }
            try {
                long t0 = System.currentTimeMillis();
                rest.getForObject(entry.getEndpoint() + "/health", String.class);
                long latency = System.currentTimeMillis() - t0;
                // 探测成功：恢复 online，记录延迟
                h.state = "online";
                h.probeFailures = 0;
                h.lastHeartbeatAt = System.currentTimeMillis();
                registry.updateStatus(h.agentId, h.endpoint, "online");
                registry.updateLoad(h.agentId, h.endpoint, h.loadRatio);
                // 延迟也回写到 AgentEntry 供 Router 用
                if (entry.getAvgLatencyMs() == 0) {
                    entry.setAvgLatencyMs(latency);
                }
                log.info("Agent {} @ {} probe succeeded ({}ms) → online", h.agentId, h.endpoint, latency);
            } catch (RestClientException e) {
                // 边界兜底：HTTP 健康探测失败（连接/超时/非 2xx）；失败按探测失败计数
                h.probeFailures++;
                if (h.probeFailures >= 3) {
                    h.state = "dead";
                    registry.updateStatus(h.agentId, h.endpoint, "dead");
                    log.warn("Agent {} @ {} probe failed {} times → dead: {}", h.agentId, h.endpoint, h.probeFailures,
                            e.getMessage());
                    // 触发 AGENT_DEAD 告警（状态变 dead 时评估，含阻断性规则）
                    RegistryService.AgentEntry deadEntry = registry.getByEndpoint(h.agentId, h.endpoint);
                    if (deadEntry != null) {
                        alertEvaluator.evaluate(deadEntry, deadEntry.getDisplayName());
                    }
                } else {
                    log.debug("Agent {} @ {} probe failed ({}/3): {}", h.agentId, h.endpoint, h.probeFailures,
                            e.getMessage());
                }
            }
        });
    }

    private static class AgentHealth {
        String agentId;
        String endpoint;
        long lastHeartbeatAt = System.currentTimeMillis();
        double loadRatio = 0.0;
        String state = "online";
        int probeFailures = 0;
    }
}
