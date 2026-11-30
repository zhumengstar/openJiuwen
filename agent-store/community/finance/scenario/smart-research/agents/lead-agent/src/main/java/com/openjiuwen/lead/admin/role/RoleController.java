/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.role;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRepository;
import com.openjiuwen.lead.mcp.McpServiceEntity;
import com.openjiuwen.lead.mcp.McpServiceEntityRepository;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;
import com.openjiuwen.lead.registry.repository.AgentRegistrationRepository;
import com.openjiuwen.lead.skill.SkillEntity;
import com.openjiuwen.lead.skill.SkillRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 岗位管理 Controller（系统设置内 + 岗位管理页）。
 * 
 * <p>{@code /admin/roles} — 岗位 CRUD（底层表/字段名保留 role 不改，概念称"岗位"）。
 * 系统内置岗位（is_system=1）不可删。
 * 
 * <p>{@code /admin/roles/{id}/resources} — 岗位资源聚合/编辑（岗位管理页用）：
 * <ul>
 *   <li>GET：反向聚合该岗位关联的四类资源（子智能体/Skill/MCP/知识库）。</li>
 *   <li>PUT：跨资源编辑绑定——更新 role.agent_ids + 在 MCP/KB 的 roles 里增删该岗位。
 *       不接受 Skill 编辑（Skill 绑 Agent 不绑岗位）。</li>
 * </ul>
 * 
 * <p>POST 按 id upsert。agentIds/roles 前端发 JSON 字符串，库存 TEXT、返回原样、前端 parse。
 *
 * @since v1.0.0
 */
@RestController
public class RoleController {
    private static final Logger log = LoggerFactory.getLogger(RoleController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RoleRepository repo;
    private final AgentRegistrationRepository agentRepo;
    private final SkillRepository skillRepo;
    private final McpServiceEntityRepository mcpRepo;
    private final KnowledgeBaseRepository kbRepo;
    private final McpServiceRegistry mcpRegistry;
    private final KnowledgeBaseRegistry kbRegistry;
    private final RegistryService registryService;

    public RoleController(RoleRepository repo,
                          AgentRegistrationRepository agentRepo,
                          SkillRepository skillRepo,
                          McpServiceEntityRepository mcpRepo,
                          KnowledgeBaseRepository kbRepo,
                          McpServiceRegistry mcpRegistry,
                          KnowledgeBaseRegistry kbRegistry,
                          RegistryService registryService) {
        this.repo = repo;
        this.agentRepo = agentRepo;
        this.skillRepo = skillRepo;
        this.mcpRepo = mcpRepo;
        this.kbRepo = kbRepo;
        this.mcpRegistry = mcpRegistry;
        this.kbRegistry = kbRegistry;
        this.registryService = registryService;
    }

    /**
     * 列表。
     *
     * @return 返回列表的结果。
     */
    @GetMapping("/admin/roles")
    public List<RoleEntity> list() {
        return repo.findAll();
    }

    /**
     * 按 id upsert：新 id 创建，已有 id 更新（保留系统标记）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/admin/roles")
    public RoleEntity upsert(@RequestBody RoleEntity body) {
        if (body.getId() == null || body.getId().isBlank()) {
            body.setId("role_" + Long.toString(System.currentTimeMillis(), 36));
        }
        if (body.getAgentIds() == null) {
            body.setAgentIds("[]");
        }
        repo.findById(body.getId()).ifPresent(existing -> {
            if (existing.getIsSystem()) {
                body.setIsSystem(true);
            }
        });
        repo.save(body);
        log.info("Role saved: {} ({})", body.getId(), body.getName());
        return body;
    }

    /**
     * 更新。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/admin/roles/{id}")
    public RoleEntity update(@PathVariable String id, @RequestBody RoleEntity body) {
        RoleEntity existing = repo.findById(id).orElseThrow();
        if (body.getName() != null) {
            existing.setName(body.getName());
        }
        if (body.getIcon() != null) {
            existing.setIcon(body.getIcon());
        }
        if (body.getDesc() != null) {
            existing.setDesc(body.getDesc());
        }
        if (body.getAgentIds() != null) {
            existing.setAgentIds(body.getAgentIds());
        }
        repo.save(existing);
        return existing;
    }

    /**
     * 删除。
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/admin/roles/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        RoleEntity existing = repo.findById(id).orElse(null);
        if (existing != null && existing.getIsSystem()) {
            return Map.of("ok", false, "message", "系统内置岗位不可删除");
        }
        repo.deleteById(id);
        log.info("Role deleted: {}", id);
        return Map.of("ok", true);
    }

    // ===================== 岗位资源聚合/编辑（岗位管理页）=====================

    /**
     * 反向聚合该岗位关联的四类资源。
     * <ul>
     *   <li>agents：role.agent_ids 查 agents 表</li>
     *   <li>skills：skill.agent_ids 与 role.agent_ids 的交集（Skill 绑 Agent 不绑岗位）</li>
     *   <li>mcps：mcp.roles 含该岗位</li>
     *   <li>kbs：kb.roles 含该岗位</li>
     * </ul>
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    @GetMapping("/admin/roles/{id}/resources")
    public Map<String, Object> getResources(@PathVariable String id) {
        // 岗位不存在（如智能体自注册的 role=report_reviewer 但 DB 无此岗位）返回空资源，不抛 500
        RoleEntity role = repo.findById(id).orElse(null);
        if (role == null) {
            log.warn("getResources: role {} not found, returning empty", id);
            return Map.of("agents", List.of(), "skills", List.of(), "mcps", List.of(), "kbs", List.of(), "notFound",
                    true);
        }
        List<String> agentIds = parseStrList(role.getAgentIds());

        Map<String, Object> result = new LinkedHashMap<>();
        // agents：按 agentIds 查
        List<Map<String, Object>> agents = new ArrayList<>();
        for (String aid : agentIds) {
            List<AgentRegistrationEntity> replicas = agentRepo.findByAgentId(aid);
            if (!replicas.isEmpty()) {
                agents.add(agentView(replicas.get(0)));
            }
        }
        result.put("agents", agents);

        // skills：skill.agent_ids 与 role.agent_ids 交集
        List<Map<String, Object>> skills = new ArrayList<>();
        for (SkillEntity s : skillRepo.findAll()) {
            List<String> sAgentIds = parseStrList(s.getAgentIds());
            if (sAgentIds.isEmpty() || sAgentIds.stream().anyMatch(agentIds::contains)) {
                skills.add(Map.of("name", s.getName(), "description", s.getDescription() == null ? ""
                        : s.getDescription(), "status", s.getStatus() == null ? "" : s.getStatus()));
            }
        }
        result.put("skills", skills);

        // mcps：mcp.roles 含该岗位（或 roles 空=共享）
        List<Map<String, Object>> mcps = new ArrayList<>();
        for (McpServiceEntity m : mcpRepo.findAll()) {
            if (containsRole(m.getRoles(), id)) {
                mcps.add(Map.of("name", m.getName(), "transport", m.getTransport() == null ? "" : m.getTransport(),
                        "description", m.getDescription() == null ? "" : m.getDescription()));
            }
        }
        result.put("mcps", mcps);

        // kbs：kb.roles 含该岗位（或 roles 空=共享）
        List<Map<String, Object>> kbs = new ArrayList<>();
        for (KnowledgeBaseEntity k : kbRepo.findAll()) {
            if (containsRole(k.getRoles(), id)) {
                kbs.add(Map.of("id", k.getId(), "name", k.getName(), "storeType", k.getStoreType() == null ? ""
                        : k.getStoreType()));
            }
        }
        result.put("kbs", kbs);

        return result;
    }

    /**
     * 跨资源编辑岗位绑定。请求体 {agentIds, mcpNames, kbNames}：
     * <ul>
     *   <li>agentIds → 更新 role.agent_ids</li>
     *   <li>mcpNames → 遍历所有 MCP：在列表中的确保 roleId 在 mcp.roles；不在的移除 roleId</li>
     *   <li>kbNames → 同上</li>
     * </ul>
     * 不接受 skills 编辑（忽略）。编辑后刷 McpServiceRegistry/KnowledgeBaseRegistry 缓存。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PutMapping("/admin/roles/{id}/resources")
    public Map<String, Object> updateResources(@PathVariable String id, @RequestBody Map<String, Object> body) {
        RoleEntity role = repo.findById(id).orElseThrow();

        // 1. 更新 role.agent_ids
        List<String> agentIds = strListFromBody(body.get("agentIds"));
        role.setAgentIds(toJson(agentIds));
        repo.save(role);

        // 2. MCP roles 增删该岗位
        List<String> mcpNames = strListFromBody(body.get("mcpNames"));
        for (McpServiceEntity m : mcpRepo.findAll()) {
            List<String> roles = parseStrList(m.getRoles());
            boolean should = mcpNames.contains(m.getName());
            boolean has = roles.contains(id);
            if (should && !has) {
                roles.add(id);
                m.setRoles(toJson(roles));
                mcpRepo.save(m);
            } else if (!should && has) {
                roles.remove(id);
                m.setRoles(toJson(roles));
                mcpRepo.save(m);
            } else {
                // should 与 has 一致：该 MCP 已是目标状态，无需增删 roles（G.CTL.02 补全 else，行为不变）
                log.debug("updateResources: mcp {} already in target state", m.getName());
            }
        }

        // 3. KB roles 增删该岗位
        List<String> kbNames = strListFromBody(body.get("kbNames"));
        for (KnowledgeBaseEntity k : kbRepo.findAll()) {
            List<String> roles = parseStrList(k.getRoles());
            boolean should = kbNames.contains(k.getName());
            boolean has = roles.contains(id);
            if (should && !has) {
                roles.add(id);
                k.setRoles(toJson(roles));
                kbRepo.save(k);
            } else if (!should && has) {
                roles.remove(id);
                k.setRoles(toJson(roles));
                kbRepo.save(k);
            } else {
                // should 与 has 一致：该知识库已是目标状态，无需增删 roles（G.CTL.02 补全 else，行为不变）
                log.debug("updateResources: kb {} already in target state", k.getName());
            }
        }

        // 4. 刷缓存（岗位驱动下发实时生效）
        mcpRegistry.reloadFromDb();
        kbRegistry.reloadFromDb();
        registryService.reloadRoleBindings();  // role/岗位框架侧分配：agentId→岗位绑定变更，刷 RegistryService 内存 L1
        log.info("Role resources updated: {} (agents={}, mcps={}, kbs={})", id, agentIds.size(), mcpNames.size(),
                kbNames.size());
        return Map.of("ok", true, "roleId", id);
    }

    // ===================== 辅助 =====================

    private Map<String, Object> agentView(AgentRegistrationEntity a) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("agentId", a.getAgentId());
        v.put("displayName", a.getDisplayName());
        v.put("role", a.getRole());
        v.put("status", a.getStatus());
        return v;
    }

    /**
     * roles JSON 含 role（空=共享，含）。 
     *
     * @param rolesJson 参数 rolesJson。
     * @param role 岗位。
     * @return 返回处理结果。
     */
    private boolean containsRole(String rolesJson, String role) {
        if (rolesJson == null || rolesJson.isBlank() || "[]".equals(rolesJson.trim())) {
            return true;
        }
        return parseStrList(rolesJson).contains(role);
    }

    @SuppressWarnings("unchecked")
    private List<String> parseStrList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>((List<String>) MAPPER.readValue(json, List.class));
        } catch (JsonProcessingException e) {
            return new ArrayList<>();
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> strListFromBody(Object o) {
        if (o == null) {
            return new ArrayList<>();
        }
        if (o instanceof List<?> list) {
            return new ArrayList<>((List<String>) list);
        }
        if (o instanceof String s) {
            return parseStrList(s);
        }
        return new ArrayList<>();
    }

    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    // ===================== 首次启动 seed 系统岗位 =====================

    /**
     * 预置若为空。
     */
    @PostConstruct
    public void seedIfEmpty() {
        if (repo.count() > 0) {
            return;
        }
        seed("credit_analyst", "信贷分析师", "贷前/贷中/贷后", "[\"credit_report_v1\"]");
        seed("research_analyst", "投研分析师", "投价报告/IPO 研究", "[\"investment_report_v1\"]");
        seed("admin", "管理员", "管理全部资源", "[]");
        log.info("Seeded 3 system roles");
    }

    private void seed(String id, String name, String desc, String agentIds) {
        RoleEntity r = new RoleEntity();
        r.setId(id);
        r.setName(name);
        r.setDesc(desc);
        r.setAgentIds(agentIds);
        r.setIsSystem(true);
        repo.save(r);
    }
}
