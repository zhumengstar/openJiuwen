/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.repository.McpServerRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP server 注册表：mcp_servers 表（管理页 CRUD）→ SDK {@link McpServerConfig} 快照，
 * 并把连接注册进 Runner.resourceMgr()（移植 Python backend/app/agent/runtime.py 的
 * _load_mcp_configs / reload_mcps / warm_up）。
 *
 * <p>相对 Python 的两点强化：</p>
 * <ol>
 * <li>serverId 带 revision 后缀（mcp-{id}-r{rev}，rev=url|token 的 SHA-256 前 8 位 hex）：
 * Python 用固定 serverId "mcp-{id}"，同 id 行改 URL/token 后 resource_mgr 里
 * get_mcp_server_config(sid) 非 None → 跳过注册，旧连接永远不更新（已知缺陷，
 * 只能重启进程解决）；Java 侧配置变更即产生新 sid，注册新连接并 best-effort
 * 移除旧 revision 连接。</li>
 * <li>所有配置注入两处 SDK 0.1.15 缺陷规避（缺一个都会注册失败 [110512]）：
 * <ol type="a">
 * <li>authHeaders 补 Accept 头（SDK 不带 Accept 会被 FastMCP 回 406，见
 * {@link #requestHeaders}）；api_token 非空时同通道携带 Authorization。</li>
 * <li>params 注入 HTTP/1.1 HttpClient（SDK 默认 HTTP_2 客户端对明文 http 发
 * h2c upgrade，POST body 被 uvicorn 判空 → 400 JSON-RPC parse error，
 * 见 {@link #sdkHttpClientParams()}）。</li>
 * </ol></li>
 * </ol>
 *
 * <p>表空（首启 seed 前）回落 properties 两条（serverId wealth-customer / wealth-product，
 * 对齐 Python _load_mcp_configs 的 env 硬编码兜底）。快照 volatile 不可变，读路径无锁；
 * 注册在 ReentrantLock 下串行，防 warmUp 与 reloadMcps 并发重复注册。注册失败进入 60s
 * 熔断冷却窗口：会话构建路径（force=false）窗口内直接跳过，避免 MCP 不可达时
 * 每个新会话都在 30s 网络 join 上车队式阻塞（Python get_pair 不做注册，无此放大）。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class McpRegistry {
    /**
     * 注册 tag（对齐 Python runtime.py add_mcp_server(cfg, tag="wealthpilot-shared")）
     */
    static final String TAG = "wealthpilot-shared";

    /**
     * addMcpServer 超时秒数（连接 + listTools）
     */
    private static final double ADD_TIMEOUT_SECONDS = 30.0;

    /**
     * 注册失败后的熔断冷却窗口：窗口内非 force 的 ensureRegistered(false) 直接跳过（发现5）
     */
    static final long REGISTRATION_FAILURE_COOLDOWN_MILLIS = 60_000L;

    /**
     * 上次注册失败时刻（0=无熔断）；volatile 单写多读，registrationLock 下更新
     */
    private volatile long lastFailureAtMillis;

    /**
     * DB 行生成的 serverId 形态：mcp-{id}-r{8位hex rev}
     */
    private static final Pattern REVISION_SID = Pattern.compile("^(mcp-\\d+)-r([0-9a-f]{8})$");

    private final McpServerRepository mcpServerRepository;
    private final WealthpilotProperties properties;

    private final ReentrantLock registrationLock = new ReentrantLock();

    /**
     * baseId（mcp-{id} 或兜底字面量）→ 已注册 sid；仅 registrationLock 下读写
     */
    private final Map<String, String> registeredSids = new HashMap<>();

    private volatile List<McpServerConfig> snapshot;

    /**
     * McpRegistry.
     *
     * @param mcpServerRepository mcpServerRepository
     * @param properties properties
     */
    public McpRegistry(McpServerRepository mcpServerRepository, WealthpilotProperties properties) {
        this.mcpServerRepository = mcpServerRepository;
        this.properties = properties;
    }

    /**
     * 重建配置快照（mcp_servers 表 → 回落 properties）；管理页写 MCP 后调用。
     */
    public void reload() {
        snapshot = loadConfigs();
    }

    /**
     * 当前配置快照（供 DeepAgentConfig.mcps 与 ensureRegistered 用）。首次访问惰性加载。
     *
     * @return result
     */
    public List<McpServerConfig> configs() {
        List<McpServerConfig> s = snapshot;
        if (s == null) {
            synchronized (this) {
                s = snapshot;
                if (s == null) {
                    reload();
                    s = snapshot;
                }
            }
        }
        return s;
    }

    /**
     * 把快照里的配置逐条注册进 Runner.resourceMgr()（幂等：已存在同 sid 跳过）——force 语义，
     * warmUp/reloadMcps 用。注册失败抛 IllegalStateException（对齐 Python raise result.msg()，
     * 启动期失败要响亮）并进入熔断冷却窗口（见 {@link #ensureRegistered(boolean)}）。
     */
    public void ensureRegistered() {
        ensureRegistered(true);
    }

    /**
     *
     * @param force true=启动/管理路径（warmUp/reloadMcps），忽略冷却窗口直接尝试；
     */
    public void ensureRegistered(boolean force) {
        if (!force && inFailureCooldown()) {
            log.debug("MCP 注册处于失败冷却窗口，跳过本次注册（按当前快照构建）");
            return;
        }
        registrationLock.lock();
        try {
            for (McpServerConfig cfg : configs()) {
                String sid = cfg.getServerId();
                if (Runner.resourceMgr().getMcpServerConfig(sid) == null) {
                    // 0.1.15：addMcpServer 同步返回 List<Result>（0.1.14 是单 Result 的 future）
                    List<Result<String>> results = Runner.resourceMgr()
                            .addMcpServer(cfg, List.of(TAG), ADD_TIMEOUT_SECONDS);
                    for (Result<String> result : results) {
                        if (result.isError()) {
                            throw new IllegalStateException(
                                    "MCP server 注册失败: " + sid + " -> " + result.getError());
                        }
                    }
                    log.info("Registered MCP server {} ({})", sid, cfg.getServerPath());
                }

                // 同 baseId 旧 revision 连接 best-effort 移除（改 URL/token 后的清理）
                String baseId = baseId(sid);
                String previous = registeredSids.put(baseId, sid);
                if (previous != null && !previous.equals(sid)) {
                    removeQuietly(previous);
                }
            }
            lastFailureAtMillis = 0L; // 全部成功 → 解除熔断
        } catch (RuntimeException e) {
            noteRegistrationFailure();
            throw e;
        } finally {
            registrationLock.unlock();
        }
    }

    /**
     * 上次注册失败是否仍在冷却窗口内（包级可见：单测断言熔断状态机）
     */
    boolean inFailureCooldown() {
        long failedAt = lastFailureAtMillis;
        return failedAt > 0 && System.currentTimeMillis() - failedAt < REGISTRATION_FAILURE_COOLDOWN_MILLIS;
    }

    void noteRegistrationFailure() {
        lastFailureAtMillis = System.currentTimeMillis();
    }

    private List<McpServerConfig> loadConfigs() {
        List<McpServer> rows = mcpServerRepository.findByOrderByIdAsc().stream()
                .filter(row -> Boolean.TRUE.equals(row.getEnabled()))
                .toList();
        if (!rows.isEmpty()) {
            List<McpServerConfig> configs = new ArrayList<>(rows.size());
            for (McpServer row : rows) {
                configs.add(toConfig(row));
            }
            return List.copyOf(configs);
        }

        // Python runtime.py _load_mcp_configs：表空回落 env 硬编码两条（id 不带 revision，保持字面量）
        WealthpilotProperties.Mcp mcp = properties.getMcp();
        return List.of(
                fallbackConfig("wealth-customer", "wealth-assistant-customer", mcp.getCustomerUrl()),
                fallbackConfig("wealth-product", "wealth-assistant-product", mcp.getProductUrl()));
    }

    private static McpServerConfig toConfig(McpServer row) {
        String token = row.getApiToken() == null ? "" : row.getApiToken();
        String rev = shortHash(row.getUrl() + "|" + token);
        McpServerConfig.McpServerConfigBuilder builder = McpServerConfig.builder()
                .serverId("mcp-" + row.getId() + "-r" + rev)
                .serverName(row.getName())
                .serverPath(row.getUrl())
                .clientType("streamable-http")
                .authHeaders(requestHeaders(token))
                .params(sdkHttpClientParams());
        return builder.build();
    }

    private static McpServerConfig fallbackConfig(String serverId, String serverName, String url) {
        return McpServerConfig.builder()
                .serverId(serverId)
                .serverName(serverName)
                .serverPath(url)
                .clientType("streamable-http")
                .authHeaders(requestHeaders(""))
                .params(sdkHttpClientParams())
                .build();
    }

    /**
     * SDK 0.1.15 缺陷规避（2026-09-08 e2e 实证）：其内置 streamable-http 客户端
     * （AbstractHttpMcpClient.postJsonRpc，字节码实证）只带 Content-Type，不带
     * Accept 头——违反 MCP streamable-http 规范（客户端 MUST Accept
     * application/json 与 text/event-stream），FastMCP 严格按规范回 406
     * 「Client must accept application/json」→ 注册失败 [110512]。
     * authHeaders 会被平铺进每个 JSON-RPC POST 的请求头（同一 postJsonRpc），
     * 借道补上 Accept；api_token 非空时同通道携带 Authorization。
     */
    private static Map<String, String> requestHeaders(String token) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept", "application/json, text/event-stream");
        if (!token.isBlank()) {
            headers.put("Authorization", "Bearer " + token);
        }
        return headers;
    }

    /**
     * 惰性单例：全部 MCP server 共用一个 HTTP/1.1 客户端（JDK HttpClient 线程安全、按 origin 连接池化）
     */
    private static final class SdkHttpClientHolder {
        static final HttpClient CLIENT = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))  // 对齐 SDK resolveConnectTimeout 默认值
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * SDK 0.1.15 缺陷规避之二：其 streamable-http 客户端用
     * {@code HttpClient.newBuilder().build()} 构建，JDK 默认版本 HTTP_2 对明文 http:// 会发
     * h2c upgrade——uvicorn/h11 收到的 POST body 为空，回 400
     * {@code {"error":{"code":-32700,"message":"Parse error ... (char 0)"}}}；SDK 的
     * postJsonRpc 不检查 HTTP 状态码，把 error 响应体当正常 JSON-RPC 交给 callRpc，
     * 抛出的 IllegalStateException 又被 connect() 吞掉重试，最终 ToolMgr 报出
     * reason 为空串的「mcp server connect failed」。
     * 字节码实证 AbstractHttpMcpClient.resolveHttpClient：params 里键 {@code _ojw_http_client}
     * 若是 HttpClient 实例则直接采用（SDK 官方预留的注入口）——注入强制 HTTP/1.1 的客户端。
     */
    private static Map<String, Object> sdkHttpClientParams() {
        return Map.of("_ojw_http_client", SdkHttpClientHolder.CLIENT);
    }

    /**
     * 旧 revision 连接移除：失败仅告警，接受孤儿连接（对齐计划：删连接有跨任务风险，进程重启自然干净）
     *
     * @param oldSid oldSid
     */
    private void removeQuietly(String oldSid) {
        try {
            Runner.resourceMgr().removeMcpServer(List.of(oldSid), null, null, TagMatchStrategy.ANY, false);
            log.info("Removed stale MCP server revision {}", oldSid);
        } catch (Exception e) { // 0.1.15 removeMcpServer 声明 throws Exception
            log.warn("移除旧 MCP 连接 {} 失败（接受孤儿连接，进程重启后自然干净）: {}", oldSid, e.toString());
        }
    }

    /**
     * mcp-{id}-r{rev} → mcp-{id}；兜底字面量 id（wealth-customer 等）原样返回
     */
    static String baseId(String serverId) {
        Matcher matcher = REVISION_SID.matcher(serverId);
        return matcher.matches() ? matcher.group(1) : serverId;
    }

    /**
     * url|token 的 SHA-256 前 8 位 hex（内容寻址 revision；token 不落日志）
     */
    static String shortHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
