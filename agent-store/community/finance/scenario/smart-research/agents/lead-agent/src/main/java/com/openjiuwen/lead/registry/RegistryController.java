/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.registry;

import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.orchestrator.HealthMonitor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * RegistryController — Agent 注册中心 HTTP API（供子 Agent 的 AutoRegistrar 调用）。
 * 
 * <p>框架方案 §5.1 注册流程的 HTTP 落地：
 * <ul>
 *   <li>POST /registry/agents — Agent 注册</li>
 *   <li>DELETE /registry/agents/{id} — Agent 注销</li>
 *   <li>POST /registry/agents/{id}/heartbeat — 心跳上报（含负载）</li>
 *   <li>GET /registry/agents — 列出所有 Agent（管理用）</li>
 *   <li>POST /registry/agents/reload — 从 DB 重新加载 agent 注册表（改 DB 后刷新，免重启）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/registry")
public class RegistryController {
    private final RegistryService registry;
    private final HealthMonitor healthMonitor;

    public RegistryController(RegistryService registry, HealthMonitor healthMonitor) {
        this.registry = registry;
        this.healthMonitor = healthMonitor;
    }

    /**
     * 注册。
     *
     * @param entry 条目。
     * @return 返回注册的结果。
     */
    @PostMapping("/agents")
    public Map<String, Object> register(@RequestBody RegistryService.AgentEntry entry) {
        registry.register(entry);
        // 返回 lead-agent 签发的 per-agent secret（entry.agentSecret 经 register() 填充，必非空）。
        // 用 LinkedHashMap（Map.of 不允许 null 值，且保持字段顺序）。子智能体存内存，后续请求带 X-Agent-Secret。
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("status", "registered");
        resp.put("agentId", entry.getAgentId());
        resp.put("agentSecret", entry.getAgentSecret());
        return resp;
    }

    /**
     * 注销。
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @return 返回注销的结果。
     */
    @DeleteMapping("/agents/{agentId}")
    public Map<String, Object> deregister(@PathVariable String agentId,
                                          @RequestParam(value = "endpoint", required = false) String endpoint) {
        // endpoint 非空 → 按 agentId+endpoint 精确注销单副本（多副本场景）；
        // endpoint 为空 → 注销同 agentId 所有副本（原行为，向后兼容）。
        if (endpoint != null && !endpoint.isBlank()) {
            registry.deregister(agentId, endpoint);
        } else {
            registry.deregister(agentId);
        }
        return Map.of("status", "deregistered", "agentId", agentId);
    }

    /**
     * 心跳。
     *
     * @param agentId 智能体ID。
     * @param req 请求。
     * @return 返回心跳的结果。
     */
    @PostMapping("/agents/{agentId}/heartbeat")
    public Map<String, Object> heartbeat(@PathVariable String agentId, @RequestBody HeartbeatRequest req) {
        // 先校验该副本确在注册表：lead 重启后内存注册表清空，若对未知 agent 静默返回 200，
        // 子 Agent 会误以为仍已注册而永不重注册（静默掉线）。404 触发 AutoRegistrar 重注册。
        RegistryService.AgentEntry entry = (req.getEndpoint() != null && !req.getEndpoint().isBlank())
                ? registry.getByEndpoint(agentId, req.getEndpoint())
                : registry.get(agentId).orElse(null);
        if (entry == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "agent not registered: " + agentId);
        }
        healthMonitor.onHeartbeat(agentId, req.getEndpoint(), req.getLoadRatio());
        return Map.of("status", "ok");
    }

    /**
     * 列表。
     *
     * @return 返回列表的结果。
     */
    @GetMapping("/agents")
    public List<RegistryService.AgentEntry> list() {
        return registry.listAll();
    }

    /**
     * 从 DB 重新加载 agent 注册表到运行时内存 L1。
     *  <p>管理后台/curl 直接改 agents 表后调本端点刷新，删改立即在 GET /registry/agents 生效，免重启 lead。
     *  <p>注意：路由路径放 POST /agents/reload（在 /agents/{agentId} 之外，不会被PathVariable误匹配）。 
     *
     * @return 返回重载的结果。
     */
    @PostMapping("/agents/reload")
    public Map<String, Object> reload() {
        registry.reloadFromDb();
        return Map.of("status", "reloaded", "count", registry.listAll().size());
    }

    /**
     * 心跳请求。
     */
    public static class HeartbeatRequest {
        /**
         * 负载比例。
         */
        private double loadRatio;

        /**
         * activeTasks 字段。
         */
        private int activeTasks;

        /**
         * 端点。
         */
        private String endpoint;  // 副本端点（多副本区分用；旧子智能体不传则 null，退化为单副本行为）

        // --- getter/setter ---
        public double getLoadRatio() {
            return loadRatio;
        }
        public void setLoadRatio(double loadRatio) {
            this.loadRatio = loadRatio;
        }
        public int getActiveTasks() {
            return activeTasks;
        }
        public void setActiveTasks(int activeTasks) {
            this.activeTasks = activeTasks;
        }
        public String getEndpoint() {
            return endpoint;
        }
        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }
    }
}
