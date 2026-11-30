/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRepository;
import com.openjiuwen.lead.admin.role.RoleEntity;
import com.openjiuwen.lead.admin.role.RoleRepository;
import com.openjiuwen.lead.mcp.McpServiceEntity;
import com.openjiuwen.lead.mcp.McpServiceEntityRepository;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;
import com.openjiuwen.lead.registry.repository.AgentRegistrationRepository;
import com.openjiuwen.lead.skill.SkillEntity;
import com.openjiuwen.lead.skill.SkillRepository;
import com.openjiuwen.lead.tool.ToolEntity;
import com.openjiuwen.lead.tool.ToolRepository;
import com.openjiuwen.lead.admin.user.UserEntity;
import com.openjiuwen.lead.admin.user.UserRepository;
import com.openjiuwen.lead.conversation.ConversationRepository;
import com.openjiuwen.lead.security.AuthContext;
import com.openjiuwen.lead.security.JwtUtil;
import com.openjiuwen.lead.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 用户可见资源 Controller — 用户侧前端按岗位过滤可见的 Agent/Skill/MCP/KB。
 * 
 * <p>路径前缀 {@code /api/user}（用户侧 API，非 /admin 管理后台）。
 * 聚合逻辑对齐 {@code RoleController.getResources}：
 * <ul>
 *   <li>agents = role.agent_ids 查 agents 表</li>
 *   <li>skills = skill.agent_ids 与 role.agent_ids 交集（skill.agent_ids 空=所有 Agent 共享）</li>
 *   <li>mcps/kbs = roles 字段含该岗位（roles 空=共享）</li>
 * </ul>
 * 
 * <p>返回字段精简为前端展示用（不含 endpoint/url/密钥等运维字段，脱敏）。
 * role 为空时返回全部资源（admin/全角色视图）；role 指定但不存在时返回空（未知岗位无可见资源）。
 * 
 * <p>岗位 id 对齐问题：后端 role 表种子为 credit_analyst/research_analyst/admin，
 * 原型 ROLES 用 ib_researcher/bank_rm/advisor/admin。前端迁移时通过 {@code /api/user/roles}
 * 取后端权威岗位列表（登录页岗位选择），避免硬编码不一致。
 * 
 * <ul>
 *   <li>GET /api/user/roles — 岗位列表（登录页岗位选择用，无需认证）</li>
 *   <li>GET /api/user/resources?role=xxx — 聚合（一次拿四类，减少往返）</li>
 *   <li>GET /api/user/agents?role=xxx — Agent 列表</li>
 *   <li>GET /api/user/skills?role=xxx — Skill 列表</li>
 *   <li>GET /api/user/mcps?role=xxx — MCP 列表</li>
 *   <li>GET /api/user/kbs?role=xxx — 知识库列表</li>
 *   <li>GET /api/user/tools — 工具列表(全岗位可见,不按 role 过滤)</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/user")
public class UserResourceController {
    private static final Logger log = LoggerFactory.getLogger(UserResourceController.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RoleRepository roleRepo;
    private final AgentRegistrationRepository agentRepo;
    private final SkillRepository skillRepo;
    private final McpServiceEntityRepository mcpRepo;
    private final KnowledgeBaseRepository kbRepo;
    private final ToolRepository toolRepo;
    private final UserRepository userRepo;
    private final ConversationRepository conversationRepo;
    private final JwtUtil jwtUtil;
    private final PasswordEncoder passwordEncoder;

    public UserResourceController(RoleRepository roleRepo,
                                  AgentRegistrationRepository agentRepo,
                                  SkillRepository skillRepo,
                                  McpServiceEntityRepository mcpRepo,
                                  KnowledgeBaseRepository kbRepo,
                                  ToolRepository toolRepo,
                                  UserRepository userRepo,
                                  ConversationRepository conversationRepo,
                                  JwtUtil jwtUtil,
                                  PasswordEncoder passwordEncoder) {
        this.roleRepo = roleRepo;
        this.agentRepo = agentRepo;
        this.skillRepo = skillRepo;
        this.mcpRepo = mcpRepo;
        this.kbRepo = kbRepo;
        this.toolRepo = toolRepo;
        this.userRepo = userRepo;
        this.conversationRepo = conversationRepo;
        this.jwtUtil = jwtUtil;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * 接口格式能力目录（批2 用户面 BYOK 表单：滑杆范围/思考区显隐/effort 档数据源）。
     * <p>从 UserModelController 迁入（2026-09-10 线上实证 404）：那边类级前缀
     * {@code /api/user/models} 与方法级全路径 "/api/user/model-formats" 被 Spring 拼接成
     * /api/user/models/api/user/model-formats，前端请求 404 → formats 目录空 → 思考参数区不渲染。
     * 本类前缀 /api/user + /model-formats 拼出正确路径；纯静态注册表无依赖，认证同用户面其它端点。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/model-formats")
    public List<com.openjiuwen.gateway.format.ApiFormatSpec> modelFormats() {
        return com.openjiuwen.gateway.format.ApiFormatRegistry.ALL;
    }

    /**
     * 用户登录（统一登录入口，PUBLIC）。
     * <p>校验用户名 + BCrypt 密码，按 roleIds（多岗位）决定签发策略：
     * <ul>
     *   <li>含 admin 岗 → 直接签 JWT(roleId="admin")，管理员直进。</li>
     *   <li>传了 roleId（登录第二步选岗）→ 校验 ∈ roleIds → 签 JWT(roleId)。</li>
     *   <li>未传 roleId 且恰 1 岗 → 签 JWT(该岗)。</li>
     *   <li>未传 roleId 且 ≥2 岗 → 不签 token，返回 {selectRoleRequired:true, roleIds, roles}。</li>
     *   <li>未传 roleId 且 roleIds 为空 → 岗位屏蔽后普通用户不绑岗位，签非 admin JWT(roleId="")，下游全角色视图。</li>
     * </ul>
     * 响应（签发时）：{id, username, roleIds(数组), roleId(活动), role(活动详情), roles(全岗详情), token}。
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body) {
        String username = body.get("username") == null ? null : body.get("username").toString().trim();
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入用户名");
        }
        UserEntity user = userRepo.findByUsername(username);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在: " + username);
        }
        if (!"active".equals(user.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户已禁用: " + username);
        }
        // BCrypt 密码校验：passwordHash 为空（存量未迁移）或密码不匹配 → 401
        String password = body.get("password") == null ? "" : body.get("password").toString();
        if (user.getPasswordHash() == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        List<String> roleIds = parseStrList(user.getRoleIds());
        List<Map<String, Object>> roles = roleDetails(roleIds);

        // 决定活动岗位。岗位屏蔽重构后普通用户 roleIds 可能为空 []（管理面只留 管理员/普通 二分，
        // 普通用户不绑岗位 → 后端全角色视图可见全部资源）。此时不再 403，签非 admin 的 JWT，
        // roleId 留空串（aggregate(null) → 全量视图）。仅 admin 仍直接进管理后台。
        String chosenRoleId = body.get("roleId") == null ? null : body.get("roleId").toString().trim();
        String activeRoleId;
        if (roleIds.contains("admin")) {
            activeRoleId = "admin";  // 管理员直接进
        } else if (chosenRoleId != null && !chosenRoleId.isBlank()) {
            if (!roleIds.contains(chosenRoleId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权选择该岗位: " + chosenRoleId);
            }
            activeRoleId = chosenRoleId;
        } else if (roleIds.size() == 1) {
            activeRoleId = roleIds.get(0);
        } else if (roleIds.isEmpty()) {
            // 普通用户无岗位：签非 admin JWT（roleId=""），下游 aggregate(null) 返回全量视图
            activeRoleId = "";
        } else {
            // 多岗位未选 → 返回岗位列表让前端弹选择，不签 token
            Map<String, Object> select = new LinkedHashMap<>();
            select.put("selectRoleRequired", true);
            select.put("id", user.getId());
            select.put("username", user.getUsername());
            select.put("roleIds", roleIds);
            select.put("roles", roles);
            return select;
        }

        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), activeRoleId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", user.getId());
        result.put("username", user.getUsername());
        result.put("roleIds", roleIds);
        result.put("roleId", activeRoleId);
        result.put("role", roleRepo.findById(activeRoleId).map(this::roleView).orElse(null));
        result.put("roles", roles);
        result.put("token", token);
        return result;
    }

    /**
     * 切换活动岗位（免重登）。JwtAuthFilter 已保证登录，从 JWT 取 userId，
     * 校验目标 roleId ∈ user.roleIds 后重签 JWT。返回 {token, roleId, role}。
     *
     * @param body 请求体。
     * @param req 请求。
     * @return 返回处理结果。
     */
    @PostMapping("/switch-role")
    public Map<String, Object> switchRole(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        UserPrincipal p = AuthContext.current(req).orElse(null);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        String roleId = body.get("roleId") == null ? null : body.get("roleId").toString().trim();
        if (roleId == null || roleId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择岗位");
        }
        UserEntity user = userRepo.findById(p.userId()).orElseThrow();
        List<String> roleIds = parseStrList(user.getRoleIds());
        if (!roleIds.contains(roleId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权切换到该岗位: " + roleId);
        }
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), roleId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("token", token);
        result.put("roleId", roleId);
        result.put("role", roleRepo.findById(roleId).map(this::roleView).orElse(null));
        return result;
    }

    /**
     * roleIds → 岗位详情列表（{id,name,desc,icon,...}，DB 无此岗位则最小视图）。 
     *
     * @param roleIds 岗位ID列表。
     * @return 返回岗位详情的结果。
     */
    private List<Map<String, Object>> roleDetails(List<String> roleIds) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String rid : roleIds) {
            Optional<RoleEntity> found = roleRepo.findById(rid);
            if (found.isPresent()) {
                list.add(roleView(found.get()));
            } else {
                Map<String, Object> minimal = new LinkedHashMap<>();
                minimal.put("id", rid);
                minimal.put("name", rid);
                list.add(minimal);
            }
        }
        return list;
    }

    /**
     * 岗位列表（登录页选择岗位用，无需认证）。返回后端权威岗位，前端不硬编码。 
     *
     * @return 返回处理结果。
     */
    @GetMapping("/roles")
    public List<Map<String, Object>> roles() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (RoleEntity r : roleRepo.findAll()) {
            result.add(roleView(r));
        }
        return result;
    }

    /**
     * 平台统计（登录页左栏展示，PUBLIC 无需认证）。
     * 返回五类资源的 count + names（精简展示用，不含运维字段）：
     * agents/skills/mcps/kbs（全量，role=null 聚合）+ tools。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/platform-stats")
    public Map<String, Object> platformStats() {
        Map<String, Object> all = aggregate(null);  // role=null → 全量（admin 视图）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> agents = (List<Map<String, Object>>) all.get("agents");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) all.get("skills");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> mcps = (List<Map<String, Object>>) all.get("mcps");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> kbs = (List<Map<String, Object>>) all.get("kbs");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agents", stat(agents, "displayName"));
        result.put("skills", stat(skills, "name"));
        result.put("mcps", stat(mcps, "name"));
        result.put("kbs", stat(kbs, "name"));
        result.put("tools", stat(tools(null), "name"));
        return result;
    }

    /**
     * 资源列表 → {count, names} 精简统计视图。 
     *
     * @param list 列表。
     * @param nameField 名称字段。
     * @return 返回统计的结果。
     */
    private Map<String, Object> stat(List<Map<String, Object>> list, String nameField) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> m : list) {
            Object n = m.get(nameField);
            if (n != null) {
                names.add(n.toString());
            }
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("count", names.size());
        s.put("names", names);
        return s;
    }

    /**
     * RoleEntity → 前端岗位视图（login 与 roles 共用）。 
     *
     * @param r 参数 r。
     * @return 返回处理结果。
     */
    private Map<String, Object> roleView(RoleEntity r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", r.getId());
        v.put("name", r.getName());
        v.put("desc", r.getDesc());
        v.put("icon", r.getIcon());
        v.put("agentIds", parseStrList(r.getAgentIds()));
        v.put("isSystem", r.getIsSystem());
        return v;
    }

    /**
     * 聚合：一次返回四类资源（前端初始化时减少往返）。 
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/resources")
    public Map<String, Object> resources(@RequestParam(required = false) String role) {
        return aggregate(role);
    }

    /**
     * 执行 agents 相关逻辑。
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/agents")
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> agents(@RequestParam(required = false) String role) {
        return (List<Map<String, Object>>) aggregate(role).get("agents");
    }

    /**
     * 欢迎页「常用智能体 topN」——本人近 30 天优先，不足 limit 用全局近 30 天兜底补齐。
     * 口径：conversation 会话数（deleted=false, agentType 非空, updatedAt 近 30 天——
     * 老会话最近仍在聊的计入）；映射到真实注册智能体（拿 displayName，已下线跳过）。
     * 返回 [{agentId, displayName, callCount}]。principal 缺失时退化为纯全局近 30 天。
     *
     * @param limit 上限。
     * @param req 请求。
     * @return 返回处理结果。
     */
    @GetMapping("/top-agents")
    public List<Map<String, Object>> topAgents(@RequestParam(defaultValue = "3") int limit,
                                               HttpServletRequest req) {
        Map<String, AgentRegistrationEntity> registry = new HashMap<>();
        for (AgentRegistrationEntity e : agentRepo.findAll()) {
            registry.put(e.getAgentId(), e);
        }
        LocalDateTime since = LocalDateTime.now().minusDays(30);
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        UserPrincipal p = AuthContext.current(req).orElse(null);
        if (p != null) {
            for (ConversationRepository.AgentCallAgg agg : conversationRepo.countByAgentTypeForUserSince(p.userId(),
                    since)) {
                if (addTopAgent(result, seen, registry, agg, limit)) {
                    return result;
                }
            }
        }
        for (ConversationRepository.AgentCallAgg agg : conversationRepo.countByAgentTypeSince(since)) {
            if (addTopAgent(result, seen, registry, agg, limit)) {
                return result;
            }
        }
        return result;
    }

    /**
     * top-agents 装配：已下线/重复跳过，满 limit 返回 true。 
     *
     * @param result 结果。
     * @param seen 已见。
     * @param registry 注册表。
     * @param agg 聚合。
     * @param limit 上限。
     * @return 返回处理结果。
     */
    private boolean addTopAgent(List<Map<String, Object>> result, Set<String> seen,
                                Map<String, AgentRegistrationEntity> registry,
                                ConversationRepository.AgentCallAgg agg, int limit) {
        AgentRegistrationEntity agent = registry.get(agg.getAgentType());
        if (agent == null || !seen.add(agg.getAgentType())) {
            return false;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("agentId", agg.getAgentType());
        m.put("displayName", agent.getDisplayName());
        m.put("callCount", agg.getCnt());
        result.add(m);
        return result.size() >= limit;
    }

    /**
     * 执行 skills 相关逻辑。
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/skills")
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> skills(@RequestParam(required = false) String role) {
        return (List<Map<String, Object>>) aggregate(role).get("skills");
    }

    /**
     * 执行 mcps 相关逻辑。
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/mcps")
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> mcps(@RequestParam(required = false) String role) {
        return (List<Map<String, Object>>) aggregate(role).get("mcps");
    }

    /**
     * 执行 kbs 相关逻辑。
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/kbs")
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> kbs(@RequestParam(required = false) String role) {
        return (List<Map<String, Object>>) aggregate(role).get("kbs");
    }

    /**
     * 工具列表 — 全岗位可见(工具不绑岗位/智能体,给人下载)。忽略 role 参数。 
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    @GetMapping("/tools")
    public List<Map<String, Object>> tools(@RequestParam(required = false) String role) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ToolEntity t : toolRepo.findAll()) {
            result.add(toolView(t));
        }
        return result;
    }

    // ===================== 聚合逻辑（对齐 RoleController.getResources）=====================

    private Map<String, Object> aggregate(String role) {
        boolean isRoleSpecified = role != null && !role.isBlank();
        Optional<RoleEntity> roleOpt = isRoleSpecified ? roleRepo.findById(role) : Optional.empty();
        List<String> agentIds = roleOpt.map(r -> parseStrList(r.getAgentIds())).orElse(List.of());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agents", aggregateAgents(isRoleSpecified, roleOpt, agentIds));
        result.put("skills", aggregateSkills(isRoleSpecified, roleOpt, agentIds));
        result.put("mcps", aggregateMcps(isRoleSpecified, roleOpt, role));
        result.put("kbs", aggregateKbs(isRoleSpecified, roleOpt, role));
        return result;
    }

    /**
     * 聚合智能体：role 空→全部；role 存在→按 agentIds 查（取每个 agentId 的首个副本）；role 不存在→空。
     *
     * @param isRoleSpecified 是否指定了 role。
     * @param roleOpt 角色实体（未指定或不存在时为空）。
     * @param agentIds 角色绑定的 agentId 列表。
     * @return 智能体视图列表。
     */
    private List<Map<String, Object>> aggregateAgents(boolean isRoleSpecified, Optional<RoleEntity> roleOpt,
            List<String> agentIds) {
        List<Map<String, Object>> agents = new ArrayList<>();
        if (!isRoleSpecified) {
            for (AgentRegistrationEntity a : agentRepo.findAll()) {
                agents.add(agentView(a));
            }
        } else if (roleOpt.isPresent()) {
            for (String aid : agentIds) {
                List<AgentRegistrationEntity> replicas = agentRepo.findByAgentId(aid);
                if (!replicas.isEmpty()) {
                    agents.add(agentView(replicas.get(0)));
                }
            }
        } else {
            // role 已指定但不存在：agents 保持空列表，与方法契约一致（G.CTL.02 补全 else，行为不变）
            log.debug("aggregateAgents: role specified but absent, agents stay empty");
        }
        return agents;
    }

    /**
     * 聚合技能：skill.agent_ids 与 role.agent_ids 交集（skill.agent_ids 空=所有 Agent 共享）。
     *
     * @param isRoleSpecified 是否指定了 role。
     * @param roleOpt 角色实体（未指定或不存在时为空）。
     * @param agentIds 角色绑定的 agentId 列表。
     * @return 技能视图列表。
     */
    private List<Map<String, Object>> aggregateSkills(boolean isRoleSpecified, Optional<RoleEntity> roleOpt,
            List<String> agentIds) {
        List<Map<String, Object>> skills = new ArrayList<>();
        if (!isRoleSpecified) {
            for (SkillEntity s : skillRepo.findAll()) {
                skills.add(skillView(s));
            }
        } else if (roleOpt.isPresent()) {
            for (SkillEntity s : skillRepo.findAll()) {
                List<String> sAgentIds = parseStrList(s.getAgentIds());
                if (sAgentIds.isEmpty() || sAgentIds.stream().anyMatch(agentIds::contains)) {
                    skills.add(skillView(s));
                }
            }
        } else {
            // role 已指定但不存在：skills 保持空列表，与方法契约一致（G.CTL.02 补全 else，行为不变）
            log.debug("aggregateSkills: role specified but absent, skills stay empty");
        }
        return skills;
    }

    /**
     * 聚合 MCP：mcp.roles 含该岗位（空=共享）；role 空→全部。
     *
     * @param isRoleSpecified 是否指定了 role。
     * @param roleOpt 角色实体（未指定或不存在时为空）。
     * @param role 岗位标识。
     * @return MCP 视图列表。
     */
    private List<Map<String, Object>> aggregateMcps(boolean isRoleSpecified, Optional<RoleEntity> roleOpt,
            String role) {
        List<Map<String, Object>> mcps = new ArrayList<>();
        if (!isRoleSpecified) {
            for (McpServiceEntity m : mcpRepo.findAll()) {
                mcps.add(mcpView(m));
            }
        } else if (roleOpt.isPresent()) {
            for (McpServiceEntity m : mcpRepo.findAll()) {
                if (containsRole(m.getRoles(), role)) {
                    mcps.add(mcpView(m));
                }
            }
        } else {
            // role 已指定但不存在：mcps 保持空列表，与方法契约一致（G.CTL.02 补全 else，行为不变）
            log.debug("aggregateMcps: role specified but absent, mcps stay empty");
        }
        return mcps;
    }

    /**
     * 聚合知识库：kb.roles 含该岗位（空=共享）；role 空→全部。
     *
     * @param isRoleSpecified 是否指定了 role。
     * @param roleOpt 角色实体（未指定或不存在时为空）。
     * @param role 岗位标识。
     * @return 知识库视图列表。
     */
    private List<Map<String, Object>> aggregateKbs(boolean isRoleSpecified, Optional<RoleEntity> roleOpt,
            String role) {
        List<Map<String, Object>> kbs = new ArrayList<>();
        if (!isRoleSpecified) {
            for (KnowledgeBaseEntity k : kbRepo.findAll()) {
                kbs.add(kbView(k));
            }
        } else if (roleOpt.isPresent()) {
            for (KnowledgeBaseEntity k : kbRepo.findAll()) {
                if (containsRole(k.getRoles(), role)) {
                    kbs.add(kbView(k));
                }
            }
        } else {
            // role 已指定但不存在：kbs 保持空列表，与方法契约一致（G.CTL.02 补全 else，行为不变）
            log.debug("aggregateKbs: role specified but absent, kbs stay empty");
        }
        return kbs;
    }

    // ===================== 视图（精简字段，前端展示用，脱敏运维字段）=====================

    private Map<String, Object> agentView(AgentRegistrationEntity a) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("agentId", a.getAgentId());
        v.put("displayName", a.getDisplayName());
        v.put("role", a.getRole());
        v.put("status", a.getStatus());
        v.put("description", a.getDescription());
        v.put("tags", parseStrList(a.getTags()));
        v.put("capabilities", parseStrList(a.getCapabilities()));
        v.put("dataSources", parseStrList(a.getDataSources()));
        return v;
    }

    private Map<String, Object> skillView(SkillEntity s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", s.getName());
        v.put("description", s.getDescription());
        v.put("status", s.getStatus());
        v.put("agentIds", parseStrList(s.getAgentIds()));
        return v;
    }

    private Map<String, Object> mcpView(McpServiceEntity m) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", m.getName());
        v.put("transport", m.getTransport());
        v.put("description", m.getDescription());
        v.put("enabled", m.isEnabled());
        return v;
    }

    private Map<String, Object> kbView(KnowledgeBaseEntity k) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", k.getId());
        v.put("name", k.getName());
        v.put("storeType", k.getStoreType());
        v.put("docCount", k.getDocCount());
        v.put("status", k.getStatus());
        v.put("description", k.getDescription());
        return v;
    }

    /**
     * ToolEntity → 前端工具视图(含下载 URL,给人下载)。 
     *
     * @param t 参数 t。
     * @return 返回处理结果。
     */
    private Map<String, Object> toolView(ToolEntity t) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", t.getName());
        v.put("description", t.getDescription());
        v.put("fileType", t.getFileType());
        v.put("fileSize", t.getFileSize());
        v.put("downloadUrl", "/api/tools/" + t.getName() + "/download");
        v.put("updatedAt", t.getUpdatedAt() == null ? null : t.getUpdatedAt().toLocalDate().toString());
        return v;
    }

    // ===================== 辅助 =====================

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
}
