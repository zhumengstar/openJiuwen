/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import com.openjiuwen.lead.orchestrator.RegistryService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 业务智能体配置 API（批次A）。
 * <p>role/岗位完全框架侧分配后，智能体不自注册 role，岗位绑定在岗位管理页（RoleController.updateResources）做。
 * <p>能力说明（description/capabilities）可经此端点更新，内存+DB 双写实时生效，不必重启 lead-agent ——
 * 能力边界拦截层（OrchestratorController.recognizeCapability）依赖这两个字段做 LLM 路由判断。
 *
 * @since v1.0.0
 */
@RestController
public class AgentConfigController {
    private final RegistryService registry;

    public AgentConfigController(RegistryService registry) {
        this.registry = registry;
    }

    /**
     * 更新能力说明（description + capabilities），实时生效。role 字段保留兼容（框架侧分配，忽略）。 
     *
     * @param agentId 智能体ID。
     * @param req 请求。
     * @return 返回更新配置的结果。
     */
    @PutMapping("/admin/agents/{agentId}/config")
    public Map<String, Object> updateConfig(@PathVariable String agentId, @RequestBody ConfigRequest req) {
        registry.updateConfig(agentId, req.getRole());  // role 框架侧分配，no-op（兼容）
        int replicas = 0;
        if (req.getDescription() != null || req.getCapabilities() != null) {
            replicas = registry.updateCapabilities(agentId, req.getDescription(), req.getCapabilities());
        }
        return Map.of("ok", true, "agentId", agentId,
                "replicasRefreshed", replicas,
                "message", replicas > 0 ? "能力说明已更新（实时生效）" : "未提供 description/capabilities，仅 role 框架侧分配");
    }

    /**
     * 配置请求。
     */
    public static class ConfigRequest {
        /**
         * 岗位。
         */
        private String role;  // 已废弃（role 框架侧分配），保留字段避免反序列化失败

        /** 能力说明（可为空表示不更新；传空串=清空）。 */
        private String description;

        /** 能力列表（可为空表示不更新）。 */
        private List<String> capabilities;

        // --- getter/setter ---
        public String getRole() {
            return role;
        }
        public void setRole(String role) {
            this.role = role;
        }
        public String getDescription() {
            return description;
        }
        public void setDescription(String description) {
            this.description = description;
        }
        public List<String> getCapabilities() {
            return capabilities;
        }
        public void setCapabilities(List<String> capabilities) {
            this.capabilities = capabilities;
        }
    }
}
