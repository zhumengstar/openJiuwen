/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * McpServiceRegistry — MCP 服务注册中心（契约 C9.1，最大缺口填补）。
 * 
 * <p>框架级 MCP 服务目录：管理跨 Agent 共享的 MCP 服务（traceability/memory 等）的 name→endpoint 映射。
 * 子 Agent agent.yaml 声明 required_tools 后，框架按名查本注册中心得端点，打包进 A2A mcpEndpoints 下发（C9.3/C4）。
 * 
 * <p><b>不复用 agent-core ResourceMgr</b>：ResourceMgr 是进程内工具注入（建 client+注册 McpTool 到 ToolMgr），
 * 不是"有哪些 MCP 服务"的目录。本注册中心是框架级目录，ResourceMgr 仍负责进程内注入（McpInjector 复用它）。
 * 
 * <p>加载来源：DB {@code mcp_service} 表为权威（管理面 CRUD 维护）+ 启动幂等预置联网检索两源。
 * 2026-10-08 清理：classpath {@code mcp-services.yml} 兜底删除——DB 因启动预置恒非空、兜底零条目
 * 永不生效（123 灰度实锤），死路径不留。后续支持 MCP 服务启动时自注册（POST /registry/mcp-services，C9.5）。
 * 
 * <p>角色绑定（C9.3）：查询时传 userRole，校验 McpServiceConfig.roles，不匹配不返回。
 *
 * @author lead-agent
 * @since v1.0.0
 */
@Component
public class McpServiceRegistry {
    private static final Logger log = LoggerFactory.getLogger(McpServiceRegistry.class);

    private final McpServiceEntityRepository repo;
    private final com.openjiuwen.lead.admin.crypto.AesUtil aes;

    /** 检索 MCP 服务暴露给 lead 的端点基址（形态 A=__YOUR_IP_ADDRESS__:__YOUR_PORT__，形态 B=127.0.0.1:__YOUR_PORT__）；
     *  仅由配置（env {@code MCP_SEARCH_BASE_URL}）注入，未配置时为空串→跳过种子化。 */
    private final String searchBaseUrl;
    private final ConcurrentMap<String, McpServiceConfig> services = new ConcurrentHashMap<>();

    public McpServiceRegistry(McpServiceEntityRepository repo,
                              com.openjiuwen.lead.admin.crypto.AesUtil aes,
                              @Value("${mcp.search-base-url:}") String searchBaseUrl) {
        this.repo = repo;
        this.aes = aes;
        this.searchBaseUrl = searchBaseUrl;
    }

    @PostConstruct
    void init() {
        seedDefaultSearchServices();
        reloadFromDb();
    }

    /**
     * 检索源预置（2026-09-27 交付预演定案）：联网检索两源启动时幂等入 mcp_service 表——
     * 此前是交付说明书的手工 SQL 步骤（漏灌=检索降级还难排查）。仅插缺失行（按主键 name 查缺）：
     * 存量环境（已有同名行，URL 按其自身配置）零操作、已改配的行不被覆盖；
     * URL 基址由 {@code mcp.search-base-url}（env {@code MCP_SEARCH_BASE_URL}）驱动，由部署层
     * （compose 的 {@code ${MCP_SEARCH_BASE_URL:-...}} / .env）提供寻址形态
     * （形态 A=example.internal:__YOUR_PORT__ / 形态 B=127.0.0.1:__YOUR_PORT__），支持管理面改配；
     * 基址未配置（空）则跳过种子化，仅告警、不落默认址。失败不阻塞启动
     * （读库失败时注册中心空转，管理面改配/重启后 reloadFromDb 补载）。
     */
    void seedDefaultSearchServices() {
        try {
            Optional<String> base = normalizeBase(searchBaseUrl);
            if (base.isEmpty()) {
                log.warn("McpServiceRegistry: mcp.search-base-url not configured (env MCP_SEARCH_BASE_URL empty), "
                    + "skip seeding default search sources; to auto-provision web-search-petal/smartnet, "
                    + "configure this base url in .env");
                return;
            }
            seedIfAbsent("web-search-petal", base.get() + "/mcp/petal", "示例网页检索源");
            seedIfAbsent("web-search-smartnet", base.get() + "/mcp/smartnet", "示例智能联网检索源");
        } catch (DataAccessException e) {
            log.warn("McpServiceRegistry: seed default search services failed ({}), continue startup", e.getMessage());
        }
    }

    /**
     * MCP 端点基址归一：空白→空 Optional（视为未配置，调用方跳过种子化）；否则去尾斜杠防拼出 //mcp/xxx。 
     *
     * @param base 基础。
     * @return 返回归一化基础的结果。
     */
    private static Optional<String> normalizeBase(String base) {
        if (base == null || base.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(base.replaceAll("/+$", ""));
    }

    /**
     * 按主键查缺插入一条检索源（transport=streamable-http，共享+启用，全角色可用）。 
     *
     * @param name 名称。
     * @param url URL。
     * @param description 描述。
     */
    private void seedIfAbsent(String name, String url, String description) {
        if (repo.findById(name).isPresent()) {
            return;
        }
        McpServiceEntity e = new McpServiceEntity();
        e.setName(name);
        e.setTransport("streamable-http");
        e.setUrl(url);
        e.setRoles("[]");
        e.setShared(true);
        e.setEnabled(true);
        e.setDescription(description);
        repo.save(e);
        log.info("McpServiceRegistry: seeded default search service '{}' -> {}", name, url);
    }

    /**
     * 从 DB 加载到内存 L1（管理 API 增删改后调）。 
     */
    public void reloadFromDb() {
        try {
            List<McpServiceEntity> entities = repo.findAll();
            if (entities.isEmpty()) {
                log.info("McpServiceRegistry: DB empty, registry empty");
                return;
            }
            services.clear();
            for (McpServiceEntity e : entities) {
                if (!e.isEnabled()) {
                    continue;
                }
                // DB 字段（transport/url）→ 旧 McpServiceConfig（clientType/endpoint）兼容
                String endpoint = e.getUrl() != null ? e.getUrl() : (e.getCommand() != null ? "stdio://" + e.getName()
                        : null);
                if (endpoint == null) {
                    continue;
                }
                List<String> roles = strList(e.getRoles());
                // headers AES 解密成 Map（探针 + 下发鉴权用；旧实现硬编码 null 致探针连鉴权都不带）
                Map<String, String> authHeaders = decryptHeaders(e.getHeaders());
                register(new McpServiceConfig(e.getName(), endpoint, e.getTransport(), authHeaders, roles, null,
                        e.isShared()));
            }
            log.info("McpServiceRegistry: loaded {} services from DB", services.size());
        } catch (DataAccessException e) {
            log.warn("McpServiceRegistry: load from DB failed ({}), registry empty (manage API / restart to reload)",
                    e.getMessage());
        }
    }

    /**
     * 注册/更新一个 MCP 服务（C9.5 MCP 服务自注册时调）。 
     *
     * @param config 配置。
     */
    public void register(McpServiceConfig config) {
        if (config == null || config.getName() == null) {
            return;
        }
        services.put(config.getName(), config);
    }

    /**
     * 注销。 
     *
     * @param name 名称。
     */
    public void deregister(String name) {
        services.remove(name);
    }

    /**
     * 按名查（不做角色校验，内部用）。 
     *
     * @param name 名称。
     * @return 返回获取的结果。
     */
    public McpServiceConfig get(String name) {
        return services.get(name);
    }

    /**
     * 按名查 + 角色校验（C9.3）：roles 为空→所有角色可用；非空且不匹配→返回空 Optional。
     *
     * @param name MCP 服务名
     * @param userRole 用户角色（可空）
     * @return 可用的 MCP 服务配置，不可用/不存在返回空 Optional
     */
    public Optional<McpServiceConfig> getForRole(String name, String userRole) {
        McpServiceConfig c = services.get(name);
        if (c == null) {
            return Optional.empty();
        }
        if (!c.isAvailableForRole(userRole)) {
            log.debug("MCP service {} not available for role {}", name, userRole);
            return Optional.empty();
        }
        return Optional.of(c);
    }

    /**
     * 全部 MCP 服务（快照）。 
     *
     * @return 返回列表全部的结果。
     */
    public List<McpServiceConfig> listAll() {
        return new ArrayList<>(services.values());
    }

    /**
     * 岗位驱动：返回该岗位可用的所有 MCP（roles 空=共享；非空=含 role）。
     * 供 OrchestratorController 岗位驱动下发（替代旧 requiredTools 驱动）。
     *
     * @param userRole 用户岗位。
     * @return 返回处理结果。
     */
    public List<McpServiceConfig> listForRole(String userRole) {
        List<McpServiceConfig> result = new ArrayList<>();
        for (McpServiceConfig c : services.values()) {
            if (c.isAvailableForRole(userRole)) {
                result.add(c);
            }
        }
        return result;
    }

    /**
     * 是否已注册。 
     *
     * @param name 名称。
     * @return 返回是否包含的结果。
     */
    public boolean has(String name) {
        return services.containsKey(name);
    }

    private static Optional<String> str(Object o) {
        return o == null ? Optional.empty() : Optional.of(String.valueOf(o));
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    /**
     * AES 解密 headers 列（JSON 字符串）成 Map。
     *  探针 initialize 握手 + A2A 下发鉴权头都用它（旧实现 reloadFromDb 硬编码 null，致探针连鉴权都不带）。
     *  空/异常返回空 Map——不影响下发流程，仅鉴权头缺失。 
     *
     * @param encrypted 已加密。
     * @return 返回解密请求头的结果。
     */
    @SuppressWarnings("unchecked")
    private Map<String, String> decryptHeaders(String encrypted) {
        if (encrypted == null || encrypted.isBlank()) {
            return Map.of();
        }
        try {
            String json = aes.decrypt(encrypted);
            if (json == null || json.isBlank()) {
                return Map.of();
            }
            Map<String, String> m = new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
            return m != null ? m : Map.of();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 边界兜底：Jackson 解析失败（JsonProcessingException）；AesUtil.decrypt 内部已兜底不抛，失败仅鉴权头缺失
            log.warn("McpServiceRegistry: decrypt headers failed ({})", e.getMessage());
            return Map.of();
        }
    }
}
