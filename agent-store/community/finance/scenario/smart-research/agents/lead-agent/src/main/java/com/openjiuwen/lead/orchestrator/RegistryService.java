/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.skill.SkillManifest;
import com.openjiuwen.lead.admin.role.RoleEntity;
import com.openjiuwen.lead.admin.role.RoleRepository;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;
import com.openjiuwen.lead.registry.repository.AgentRegistrationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * RegistryService — Agent 注册中心（框架方案 §5.1）。
 * 
 * <p>这是框架需新建的核心基础设施（jiuwenswarm registry 是进程内 Provider 注册，非独立服务）。
 * 管理所有 Agent 的生命周期：注册/注销、能力声明、端点管理、版本管理、灰度路由。
 * 
 * <p>存储结构（持久化到 MySQL，§5.1；设计文档原写 PG，按项目约束改 MySQL）：
 * <ul>
 *   <li>agents: agent_id(VARCHAR PK), display_name(VARCHAR), role(VARCHAR), version(VARCHAR),
 *       endpoint(VARCHAR), status(VARCHAR), traffic_weight(INT), canary_tag(VARCHAR),
 *       avg_latency_ms(BIGINT), total_calls(BIGINT), success_calls(BIGINT), load_ratio(DOUBLE)</li>
 *   <li>agent_capabilities: agent_id(VARCHAR FK), capability_type(VARCHAR), capability_value(VARCHAR)
 *       —— capability_type 取 intent/tag，capability_value 为对应值</li>
 *   <li>agent_tools: agent_id(VARCHAR FK), tool_name(VARCHAR), required(TINYINT)</li>
 *   <li>agent_skills: agent_id(VARCHAR FK), skill_id(VARCHAR)</li>
 * </ul>
 * Hibernate 方言用 MySQL8Dialect；JPA Entity/Repository 已定义规范（见 entity/ 子包），
 * 当前骨架用内存 ConcurrentMap（L1），后续接 MySQL 只改配置不改代码。
 *
 * @since v1.0.0
 */
@Component
public class RegistryService {
    private static final Logger log = LoggerFactory.getLogger(RegistryService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // ===================== per-agent 凭证（签发 + 校验）=====================

    private static final java.security.SecureRandom SECRET_RNG = new java.security.SecureRandom();

    private final AgentRegistrationRepository repo;
    private final RoleRepository roleRepo;

    /** C10.7 多副本：key = agentId + "|" + endpoint，支持同 agentId 多端点共存。 */
    private final ConcurrentMap<String, AgentEntry> agents = new ConcurrentHashMap<>();

    /** 内存 L1：agentId → 绑定的岗位 id 列表（框架侧 role 表 agent_ids 含 agentId）。
     *  role/岗位完全框架侧分配——子智能体不关心 role，下发/选模型/路由都反查此映射。改绑后 reloadRoleBindings 刷新。 */
    private final ConcurrentMap<String, List<String>> roleBindings = new ConcurrentHashMap<>();

    /** 启动时从库加载到内存 L1（lead-agent 重启后注册数据不丢）。 */
    @org.springframework.beans.factory.annotation.Value("${registry.load-on-startup:true}")
    private boolean shouldLoadOnStartup;

    public RegistryService(AgentRegistrationRepository repo, RoleRepository roleRepo) {
        this.repo = repo;
        this.roleRepo = roleRepo;
    }

    @jakarta.annotation.PostConstruct
    void loadFromDb() {
        if (!shouldLoadOnStartup) {
            return;
        }
        doLoadFromDb();
        loadRoleBindings();
    }

    /** 运行时从 DB 重新加载 agent 注册表到内存 L1（清空旧数据重载）。
     *  <p>用于管理后台/curl 直接改 DB 后刷新运行时 registry（AgentManage 页面走 /registry/agents 读内存 L1，
     *  DB 改动不会自动同步）。reload 后删改立即生效，不必重启 lead-agent。
     *  <p>注意：仅重载 DB 持久化的 agent 元数据（display_name/capabilities/role/secret 等）。
     *  运行时统计字段（totalCalls/avgLatencyMs/loadRatio）会按 DB 值恢复（最多丢最近刷新间隔数据）。 */
    public synchronized void reloadFromDb() {
        log.info("RegistryService: reloadFromDb triggered (was {} agents in L1)", agents.size());
        agents.clear();
        doLoadFromDb();
        loadRoleBindings();
    }

    private void doLoadFromDb() {
        try {
            List<AgentRegistrationEntity> entities = repo.findAll();
            for (AgentRegistrationEntity e : entities) {
                AgentEntry entry = toEntry(e);
                agents.put(entryKey(entry.getAgentId(), entry.getEndpoint()), entry);
            }
            log.info("RegistryService: loaded {} agents from DB to L1", entities.size());
        } catch (DataAccessException ex) {
            log.warn("RegistryService: load from DB failed ({}), starting empty", ex.getMessage());
        }
    }

    /**
     * 加载岗位绑定到内存 L1（role 表 agent_ids → agentId→岗位列表）。@PostConstruct + 改绑后调。 
     */
    void loadRoleBindings() {
        try {
            roleBindings.clear();
            for (RoleEntity r : roleRepo.findAll()) {
                List<String> agentIds = parseStrList(r.getAgentIds());
                for (String aid : agentIds) {
                    roleBindings.computeIfAbsent(aid, k -> new ArrayList<>()).add(r.getId());
                }
            }
            log.info("RegistryService: loaded role bindings for {} agents", roleBindings.size());
        } catch (DataAccessException e) {
            log.warn("RegistryService: load role bindings failed: {}", e.getMessage());
        }
    }

    /**
     * 反查 agentId 绑定的所有岗位 id（内存 L1，不查 DB）。多岗位返回列表。
     *  role/岗位框架侧分配：MCP/KB 下发、LLM 代理选模型、路由都用此反查，不读 entry.role。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    public List<String> findBoundRoles(String agentId) {
        if (agentId == null) {
            return List.of();
        }
        return roleBindings.getOrDefault(agentId, List.of());
    }

    /**
     * 岗位改绑后调（RoleController.updateResources），刷新内存 L1。 
     */
    public void reloadRoleBindings() {
        loadRoleBindings();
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

    /**
     * Agent 注册（内存 L1 + 库 L2 双写）。
     *  覆盖规则：DB 已有该副本则保留统计字段（avgLatencyMs/totalCalls/successCalls，
     *  不被新注册的 0 值冲掉——子 Agent 重启重新注册时统计应延续，不能清零）。
     *  <p>role/岗位完全框架侧分配：忽略 entry.role（子智能体上报的 role 不存不入库），
     *  下发/选模型/路由改用 findBoundRoles(agentId) 反查框架侧岗位表。 
     *
     * @param entry 条目。
     */
    public void register(AgentEntry entry) {
        entry.setRole(null);  // 忽略子智能体自注册 role（框架侧分配，不入库）
        // 平台所有 Agent 均为报告写作类，统一追加 report_writing 能力标签
        // 调用方可能传不可变 List（如 AgentBuilderService.publish 用 List.of），register 是唯一 add 的地方，
        // 这里防御性拷贝成可变 ArrayList 再追加（与 updateCapabilities 写法一致）
        if (!(entry.getCapabilities() instanceof java.util.ArrayList)) {
            entry.setCapabilities(new java.util.ArrayList<>(
                    entry.getCapabilities() == null ? java.util.Collections.emptyList() : entry.getCapabilities()));
        }
        if (!entry.getCapabilities().contains("report_writing")) {
            entry.getCapabilities().add("report_writing");
        }
        try {
            repo.findById(new com.openjiuwen.lead.registry.entity.AgentPk(entry.getAgentId(), entry.getEndpoint()))
                    .ifPresent(existing -> {
                // 统计延续：DB 已有统计则保留（新注册 entry 统计为 0，不能冲掉 DB 累计值）
                if (existing.getTotalCalls() > 0) {
                    entry.setAvgLatencyMs(existing.getAvgLatencyMs());
                    entry.setTotalCalls(existing.getTotalCalls());
                    entry.setSuccessCalls(existing.getSuccessCalls());
                }
                // loadRatio 不延续（新注册应等下次心跳上报真实值，不保留可能过时的 DB 值）
            });
        } catch (DataAccessException ignored) {
            // 可忽略：统计延续的 DB 查询失败时保留本次注册自带的统计值，不阻断注册主流程
        }
        // secret 按 agentId 共享沿用：查同 agentId 任意已有副本的非空 secret（不按 endpoint），
        // 同 agentId 多副本共享一个 secret——verifyCredential 按 agentId 校验即可，取任意副本等价。
        // 本副本 DB 行可能无 secret（新 endpoint 副本首次注册），但同 agentId 先注册的副本有 → 沿用。
        if (entry.getAgentSecret() == null || entry.getAgentSecret().isBlank()) {
            for (AgentRegistrationEntity sameAgent : repo.findByAgentId(entry.getAgentId())) {
                if (sameAgent.getAgentSecret() != null && !sameAgent.getAgentSecret().isBlank()) {
                    entry.setAgentSecret(sameAgent.getAgentSecret());
                    break;
                }
            }
        }
        // entry.agentSecret 仍为空 → 生成新 secret（首次注册 或 老数据无 secret 列值）
        if (entry.getAgentSecret() == null || entry.getAgentSecret().isBlank()) {
            entry.setAgentSecret(generateSecret());
        }
        String key = entryKey(entry.getAgentId(), entry.getEndpoint());
        agents.put(key, entry);
        try {
            repo.save(toEntity(entry));
            log.debug("Agent registered (persisted): {} @ {} role={} totalCalls={}", entry.getAgentId(),
                    entry.getEndpoint(), entry.getRole(), entry.getTotalCalls());
        } catch (DataAccessException e) {
            log.warn("Agent persist failed (L1 ok): {} - {}", entry.getAgentId(), e.getMessage());
        }
    }

    /**
     * Agent 注销（内存 + 库都删，同 agentId 所有副本）。 
     *
     * @param agentId 智能体ID。
     */
    @org.springframework.transaction.annotation.Transactional
    public void deregister(String agentId) {
        agents.entrySet().removeIf(e -> e.getValue().getAgentId().equals(agentId));
        try {
            repo.deleteByAgentId(agentId);
        } catch (DataAccessException e) {
            log.warn("deregister DB: {}", e.getMessage());
        }
    }

    /**
     * 按 agentId + endpoint 精确注销（多副本场景，只删该副本）。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     */
    @org.springframework.transaction.annotation.Transactional
    public void deregister(String agentId, String endpoint) {
        agents.remove(entryKey(agentId, endpoint));
        try {
            repo.deleteById(new com.openjiuwen.lead.registry.entity.AgentPk(agentId, endpoint));
        } catch (DataAccessException e) {
            log.warn("deregister DB: {}", e.getMessage());
        }
    }

    /**
     * 更新配置（管理后台调）。
     *  <p>role/岗位框架侧分配后，智能体配置 Modal 不再编辑 role（岗位绑定在岗位管理页做）。
     *  此方法保留为空操作（端点兼容），实际岗位绑定走 RoleController.updateResources + reloadRoleBindings。 
     *
     * @param agentId 智能体ID。
     * @param role 岗位。
     */
    public void updateConfig(String agentId, String role) {
        // role 框架侧分配：智能体不自注册 role，此方法不再写 role。保留签名避免调用方编译断裂。
        log.debug("updateConfig: no-op (role is framework-assigned, bind in role management page) agentId={}", agentId);
    }

    /**
     * 更新能力说明（description + capabilities），内存 L1 + DB 双写，实时生效无需重启。
     *  <p>能力边界拦截层（OrchestratorController.recognizeCapability）依赖这两个字段做 LLM 路由判断，
     *  此方法让管理后台/curl 改完即生效，不必重启 lead-agent 重新 loadFromDb。
     *  <p>同 agentId 多副本共享同一套能力说明（一个智能体=一类能力），按 agentId 刷新所有副本。 
     *
     * @param agentId 智能体ID。
     * @param description 描述。
     * @param capabilities 能力。
     * @return 返回更新能力的结果。
     */
    public int updateCapabilities(String agentId, String description, List<String> capabilities) {
        if (agentId == null || agentId.isBlank()) {
            return 0;
        }
        int updated = refreshInMemory(agentId, description, capabilities);
        persistToDb(agentId, description, capabilities);
        log.info("updateCapabilities: agentId={} replicas={} desc/caps refreshed (L1+DB)", agentId, updated);
        return updated;
    }

    /**
     * 内存层：刷新该 agentId 所有副本，返回刷新条数。
     *
     * @param agentId 智能体ID。
     * @param description 描述。
     * @param capabilities 能力。
     * @return 刷新的副本数。
     */
    private int refreshInMemory(String agentId, String description, List<String> capabilities) {
        int updated = 0;
        // 内存：刷新该 agentId 所有副本
        for (AgentEntry e : agents.values()) {
            if (!e.getAgentId().equals(agentId)) {
                continue;
            }
            if (description != null) {
                e.setDescription(description.isBlank() ? null : description);
            }
            if (capabilities != null) {
                e.setCapabilities(normalizeCapabilities(capabilities));
            }
            updated++;
        }
        return updated;
    }

    /**
     * DB 层：同 agentId 所有副本行写回（失败仅告警）。
     *
     * @param agentId 智能体ID。
     * @param description 描述。
     * @param capabilities 能力。
     */
    private void persistToDb(String agentId, String description, List<String> capabilities) {
        try {
            for (AgentRegistrationEntity ent : repo.findByAgentId(agentId)) {
                if (description != null) {
                    ent.setDescription(description.isBlank() ? null : description);
                }
                if (capabilities != null) {
                    ent.setCapabilities(toJson(normalizeCapabilities(capabilities)).orElse(null));
                }
                repo.save(ent);
            }
        } catch (DataAccessException ex) {
            log.warn("updateCapabilities DB persist failed for {}: {}", agentId, ex.getMessage());
        }
    }

    /**
     * 平台统一追加 report_writing 标签（与 register 一致）。
     *
     * @param capabilities 原始能力列表。
     * @return 追加标签后的新列表。
     */
    private static List<String> normalizeCapabilities(List<String> capabilities) {
        List<String> caps = new ArrayList<>(capabilities);
        if (!caps.contains("report_writing")) {
            caps.add("report_writing");
        }
        return caps;
    }

    // --- Entity ↔ Entry 转换 ---
    private AgentRegistrationEntity toEntity(AgentEntry e) {
        AgentRegistrationEntity entity = new AgentRegistrationEntity();
        entity.setAgentId(e.getAgentId());
        entity.setDisplayName(e.getDisplayName());
        entity.setRole(null);  // role 框架侧分配，不入 agents 表（下发/选模型反查 role 表）
        entity.setVersion(e.getVersion());
        entity.setEndpoint(e.getEndpoint());
        entity.setStatus(e.getStatus());
        entity.setTrafficWeight(e.getTrafficWeight());
        entity.setCanaryTag(e.getCanaryTag());
        entity.setLoadRatio(e.getLoadRatio());
        entity.setAvgLatencyMs(e.getAvgLatencyMs());
        entity.setTotalCalls(e.getTotalCalls());
        entity.setSuccessCalls(e.getSuccessCalls());
        entity.setTenantId("default"); // 单租户固定为 default
        entity.setIntents(toJson(e.getIntents()).orElse(null));
        entity.setTags(toJson(e.getTags()).orElse(null));
        entity.setCapabilities(toJson(e.getCapabilities()).orElse(null));
        entity.setDataSources(toJson(e.getDataSources()).orElse(null));
        entity.setDescription(e.getDescription());
        entity.setAgentSecret(e.getAgentSecret());
        return entity;
    }

    @SuppressWarnings("unchecked")
    private AgentEntry toEntry(AgentRegistrationEntity e) {
        AgentEntry entry = new AgentEntry(e.getAgentId(), e.getDisplayName(), null, e.getVersion(),
                e.getEndpoint(), fromJson(e.getIntents(), String.class), fromJson(e.getTags(), String.class));
        entry.setStatus(e.getStatus());
        entry.setTrafficWeight(e.getTrafficWeight());
        entry.setCanaryTag(e.getCanaryTag());
        entry.setLoadRatio(e.getLoadRatio());
        entry.setAvgLatencyMs(e.getAvgLatencyMs());
        entry.setTotalCalls(e.getTotalCalls());
        entry.setSuccessCalls(e.getSuccessCalls());
        entry.setCapabilities(fromJson(e.getCapabilities(), String.class));
        entry.setDataSources(fromJson(e.getDataSources(), String.class));
        entry.setDescription(e.getDescription());
        entry.setAgentSecret(e.getAgentSecret());  // 重启 loadFromDb 恢复到内存，供 verifyCredential 校验
        return entry;
    }

    private Optional<String> toJson(Object obj) {
        if (obj == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.writeValueAsString(obj));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private <T> List<T> fromJson(String json, Class<T> clazz) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, clazz));
        } catch (JsonProcessingException e) {
            log.warn("fromJson failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 生成 per-agent secret：32 字节随机 → Base64Url（无填充，~43 字符）。注册时签发，DB 持久。 
     *
     * @return 返回生成密钥的结果。
     */
    private static String generateSecret() {
        byte[] b = new byte[32];
        SECRET_RNG.nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /**
     * 校验子智能体凭证：agentId 存在且 secret 匹配。查内存 L1（不查库），常量时间比较防时序攻击。
     *  不校验 status==online（心跳/注销端点在注册过程中可能非 online；online 校验是业务端点 LlmProxyController 的职责）。
     *  secret 按 agentId 共享（register 沿用同 agentId 任意副本的 secret），多副本取任意副本校验等价。 
     *
     * @param agentId 智能体ID。
     * @param secret 密钥。
     * @return 返回验证凭证的结果。
     */
    public boolean verifyCredential(String agentId, String secret) {
        if (agentId == null || secret == null) {
            return false;
        }
        Optional<AgentEntry> found = get(agentId);
        if (found.isEmpty() || found.get().getAgentSecret() == null || found.get().getAgentSecret().isBlank()) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                found.get().getAgentSecret().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String entryKey(String agentId, String endpoint) {
        return agentId + "|" + (endpoint == null ? "" : endpoint);
    }

    /**
     * 查询匹配某意图、且状态为 online 的所有 Agent。 
     *
     * @param intent 意图。
     * @return 返回处理结果。
     */
    public List<AgentEntry> findOnlineByIntent(String intent) {
        List<AgentEntry> result = new ArrayList<>();
        for (AgentEntry e : agents.values()) {
            if ("online".equals(e.getStatus()) && e.getIntents().contains(intent)) {
                result.add(e);
            }
        }
        return result;
    }

    /**
     * 更新 Agent 状态（健康监控用）。精确到副本（agentId+endpoint），不波及同 agentId 其他副本。
     *  endpoint 为 null 时兜底取第一个副本（兼容未升级子智能体的旧心跳）。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @param status 状态。
     */
    public void updateStatus(String agentId, String endpoint, String status) {
        AgentEntry e = endpoint != null ? agents.get(entryKey(agentId, endpoint)) : get(agentId).orElse(null);
        if (e != null) {
            e.setStatus(status);
        }
    }

    /**
     * 更新 Agent 负载（心跳上报）。精确到副本（agentId+endpoint）。
     *  endpoint 为 null 时兜底取第一个副本（兼容未升级子智能体的旧心跳）。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @param loadRatio 负载比例。
     */
    public void updateLoad(String agentId, String endpoint, double loadRatio) {
        AgentEntry e = endpoint != null ? agents.get(entryKey(agentId, endpoint)) : get(agentId).orElse(null);
        if (e != null) {
            e.setLoadRatio(loadRatio);
        }
    }

    /**
     * 记录一次调用的延迟与成败（Router 调用子 Agent 后调用，供 5 因子路由统计）。
     *  精确到副本（agentId+endpoint）——只更新被路由选中的那个副本，不波及同 agentId 其他副本（多副本统计各自独立）。
     *  内存 L1 更新，DB 由 flushStatsToDb 定时刷。endpoint 为 null 时兜底取第一个副本（兼容）。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @param latencyMs 时延毫秒。
     * @param isSuccess 成功。
     */
    public void recordCall(String agentId, String endpoint, long latencyMs, boolean isSuccess) {
        AgentEntry e = endpoint != null ? agents.get(entryKey(agentId, endpoint)) : get(agentId).orElse(null);
        if (e == null) {
            return;
        }
        // 延迟用指数移动平均平滑，避免单次抖动（7:3 整数加权替代 0.7/0.3 浮点，避免浮点精度损失）
        e.setAvgLatencyMs(e.getAvgLatencyMs() == 0 ? latencyMs
                : (7 * e.getAvgLatencyMs() + 3 * latencyMs) / 10);
        e.setTotalCalls(e.getTotalCalls() + 1);
        if (isSuccess) {
            e.setSuccessCalls(e.getSuccessCalls() + 1);
        }
    }

    /**
     * 定时批量刷统计到 DB（持久化，重启不丢）。30s 一次，避免每次调用都写 DB。
     *  刷 avgLatencyMs/totalCalls/successCalls/loadRatio 到 agents 表。重启时 loadFromDb 从 DB 恢复（最多丢 30s 数据）。 
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30000)
    public void flushStatsToDb() {
        for (AgentEntry e : agents.values()) {
            try {
                repo.findById(new com.openjiuwen.lead.registry.entity.AgentPk(e.getAgentId(), e.getEndpoint()))
                        .ifPresent(entity -> {
                    entity.setAvgLatencyMs(e.getAvgLatencyMs());
                    entity.setTotalCalls(e.getTotalCalls());
                    entity.setSuccessCalls(e.getSuccessCalls());
                    entity.setLoadRatio(e.getLoadRatio());
                    repo.save(entity);
                });
            } catch (DataAccessException ex) {
                log.warn("flushStats {} @ {} failed: {}", e.getAgentId(), e.getEndpoint(), ex.getMessage());
            }
        }
    }

    /**
     * 列表全部。
     *
     * @return 返回列表全部的结果。
     */
    public List<AgentEntry> listAll() {
        return new ArrayList<>(agents.values());
    }

    /**
     * 按 agentId 查询（返回第一个匹配的副本，verifyCredential/兼容旧心跳用）。 
     *
     * @param agentId 智能体ID。
     * @return 返回获取的结果。
     */
    public Optional<AgentEntry> get(String agentId) {
        for (AgentEntry e : agents.values()) {
            if (e.getAgentId().equals(agentId)) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /**
     * 按 agentId + endpoint 精确查询单副本（多副本场景探活/状态/负载更新用）。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @return 返回端点对应的结果。
     */
    public AgentEntry getByEndpoint(String agentId, String endpoint) {
        return agents.get(entryKey(agentId, endpoint));
    }

    /**
     * 按 agentId 查所有副本（C10.7 多副本）。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    public List<AgentEntry> getAllReplicas(String agentId) {
        List<AgentEntry> result = new ArrayList<>();
        for (AgentEntry e : agents.values()) {
            if (e.getAgentId().equals(agentId)) {
                result.add(e);
            }
        }
        return result;
    }

    /**
     * 按 agentId + 版本查询（设计§5.1 版本管理：同 agentId 多版本共存）。
     * 当前骨架 agentId 已含版本（如 credit_report_v1），此方法预留供独立版本字段路由用。
     *
     * @param agentId Agent ID
     * @param version 指定版本（可空，空则返回 latest——当前实现返回注册的任意版本）
     * @return 匹配的 AgentEntry，无则空 Optional
     */
    public Optional<AgentEntry> get(String agentId, String version) {
        for (AgentEntry e : getAllReplicas(agentId)) {
            if (version == null || version.isBlank() || version.equals(e.getVersion())) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /**
     * 查询拥有某 Skill 的所有 online Agent（已废弃：Skill 改为按岗位绑定，不再由 Agent 声明）。
     *
     * @param skillName Skill 名
     * @return 空列表（Skill 改为按岗位绑定，不通过 Agent 自声明）
     */
    @Deprecated
    public List<AgentEntry> findAgentsBySkill(String skillName) {
        // Skill 改为按岗位绑定，不再由 Agent 自己声明
        // 如需按 Skill 查 Agent，应查询 Skill 表的 agentIds 字段
        return new ArrayList<>();
    }

    /** Agent 注册条目。 */
    public static class AgentEntry {
        /**
         * 智能体ID。
         */
        private String agentId;

        /**
         * 显示名称。
         */
        private String displayName;

        /**
         * 岗位。
         */
        private String role;

        /**
         * 版本。
         */
        private String version;

        /**
         * 端点。
         */
        private String endpoint;

        /**
         * intents 字段。
         */
        private List<String> intents;

        /**
         * tags 字段。
         */
        private List<String> tags;

        /** Agent 能力描述（如 ["生成信贷报告", "分析财务指标"]）。 */
        private List<String> capabilities;

        /** Agent 依赖信源（如 ["DEMO_DATA_SOURCE_A", "DEMO_DATA_SOURCE_B"]）。 */
        private List<String> dataSources;

        /** Agent 描述。 */
        private String description;

        /**
         * 状态。
         */
        private volatile String status = "online";

        /**
         * 负载比例。
         */
        private volatile double loadRatio = 0.0;

        /**
         * 4 因子路由统计：平均响应延迟(ms)、总调用数、成功调用数。
         *
         * <p><b>A2A 时代遗留</b>（2026-10-13 核实）：这套统计的服务对象是「多副本 + 权重/灰度/负载/延迟」
         * 的 A2A 路由，但该路由从未实现——{@code trafficWeight}/{@code canaryTag} 全仓零消费点，
         * {@code avgLatencyMs}/{@code loadRatio} 只被 {@code AlertEvaluator} 读。平台现役智能体已全部是
         * 进程内（{@link #isInProcess()}），不经 A2A 往返，故这些统计对它们无意义。
         * 用户面的「平均响应延迟」口径也已由 {@code ReportStatsController} 换成「报告平均生成时间」。
         */
        private volatile long avgLatencyMs = 0L;

        /**
         * 总数调用列表。
         */
        private volatile long totalCalls = 0L;

        /**
         * 成功调用列表。
         */
        private volatile long successCalls = 0L;

        /** 灰度路由权重（0-100，默认100；同 agentId 多版本时按权重加权随机分配流量）。 */
        private volatile int trafficWeight = 100;

        /** 灰度标签（可选，用于金丝雀发布按标签路由）。 */
        private volatile String canaryTag;

        /** lead-agent 签发的 per-agent secret（@JsonIgnore：不序列化到 GET /registry/agents 响应，防泄露；
         *  也不从注册请求 @RequestBody 入参注入，子智能体不该传）。注册时生成，DB 持久，重启 loadFromDb 恢复。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private volatile String agentSecret;

        public AgentEntry() { }
        public AgentEntry(String agentId, String displayName, String role, String version,
                          String endpoint, List<String> intents, List<String> tags) {
            this.agentId = agentId;
            this.displayName = displayName;
            this.role = role;
            this.version = version;
            this.endpoint = endpoint;
            this.intents = intents;
            this.tags = tags;
        }

        // --- getter/setter ---
        public String getAgentId() {
            return agentId;
        }
        public void setAgentId(String agentId) {
            this.agentId = agentId;
        }
        public String getDisplayName() {
            return displayName;
        }
        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }
        public String getRole() {
            return role;
        }
        public void setRole(String role) {
            this.role = role;
        }
        public String getVersion() {
            return version;
        }
        public void setVersion(String version) {
            this.version = version;
        }
        public String getEndpoint() {
            return endpoint;
        }
        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }
        public List<String> getIntents() {
            return intents;
        }
        public void setIntents(List<String> intents) {
            this.intents = intents;
        }
        public List<String> getTags() {
            return tags;
        }
        public void setTags(List<String> tags) {
            this.tags = tags;
        }
        public List<String> getCapabilities() {
            return capabilities;
        }
        public void setCapabilities(List<String> capabilities) {
            this.capabilities = capabilities;
        }
        public List<String> getDataSources() {
            return dataSources;
        }
        public void setDataSources(List<String> dataSources) {
            this.dataSources = dataSources;
        }
        public String getDescription() {
            return description;
        }
        public void setDescription(String description) {
            this.description = description;
        }
        public String getStatus() {
            return status;
        }
        public void setStatus(String status) {
            this.status = status;
        }
        public double getLoadRatio() {
            return loadRatio;
        }
        public void setLoadRatio(double loadRatio) {
            this.loadRatio = loadRatio;
        }
        public long getAvgLatencyMs() {
            return avgLatencyMs;
        }
        public void setAvgLatencyMs(long avgLatencyMs) {
            this.avgLatencyMs = avgLatencyMs;
        }
        public long getTotalCalls() {
            return totalCalls;
        }
        public void setTotalCalls(long totalCalls) {
            this.totalCalls = totalCalls;
        }
        public long getSuccessCalls() {
            return successCalls;
        }
        public void setSuccessCalls(long successCalls) {
            this.successCalls = successCalls;
        }
        public int getTrafficWeight() {
            return trafficWeight;
        }
        public void setTrafficWeight(int trafficWeight) {
            this.trafficWeight = trafficWeight;
        }
        public String getCanaryTag() {
            return canaryTag;
        }
        public void setCanaryTag(String canaryTag) {
            this.canaryTag = canaryTag;
        }
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String getAgentSecret() {
            return agentSecret;
        }
        @com.fasterxml.jackson.annotation.JsonIgnore
        public void setAgentSecret(String agentSecret) {
            this.agentSecret = agentSecret;
        }

        /**
         * 历史成功率（0-1），无调用记录时默认 1.0（不惩罚新 Agent）。 
         *
         * @return 返回成功速率的结果。
         */
        public double successRate() {
            return totalCalls == 0 ? 1.0 : (double) successCalls / totalCalls;
        }

        /**
         * 是否为进程内 Agent（endpoint 形如 {@code internal://example.internal/xxx}，由 lead 进程内 Runner 直接执行，
         * 不走 A2A HTTP——见 {@code OrchestratorController} 的 internal 分支）。
         * 
         * <p>用途：A2A 时代的指标型告警（并发/延迟/错误率）度量的是 lead→子智能体 <b>A2A 往返</b>，
         * 对进程内 Agent 无意义。若注册表内智能体全为 {@code internal://}、无真 A2A 调用，
         * 若不区分，就会对进程内 Agent 持续产生常驻僵尸告警（HIGH_LATENCY 每 30 分钟一条）。
         *
         * @return 返回布尔结果。
         */
        public boolean isInProcess() {
            return endpoint != null && endpoint.startsWith("internal://");
        }
    }
}
