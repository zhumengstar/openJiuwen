/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.core.singleagent.AddAbilityResult;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.da.compat.DaRuntimeConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * 任务载荷 MCP 快照的消费面（Remote 缺口定案）——经 core 注册链挂载：
 * resourceMgr.addMcpServer（全局按 serverId 缓存，连接与工具发现由 core
 * 承接）＋ abilityManager.add(config)（Agent 视图注册，工具对模型暴露为
 * mcp_服务名_工具名，与 core 构建期 .mcps() 路径同机制）。
 *
 * <p>纪律：指纹只用于变化比较（自算指纹为 SHA-256 单向散列，不含可反推
 * 凭据的明文）；有效 serverId 携带指纹前缀，同 id 不同配置的全局冲突
 * 报错因此消解为"换指纹即换 id"；缓存键含租户隔离段，禁止跨租户串用；
 * 单 server 失败只跳过该 server 并告警，不拖垮任务（与 DA 本地引擎 MCP
 * 连接失败的降级语义同源）；同名旧配置先卸后挂——快照对运行中 Agent
 * 是权威面，连接失败不回退旧配置。快照内容不进日志。</p>
 *
 * <p>全局注册不随卸载回收：core 的 server 注册本是进程级缓存，跨会话
 * 共享同指纹注册；卸挂载只摘 Agent 视图（abilityManager.remove），避免
 * 多会话并发挂卸的竞态。进程生命周期内不同指纹的注册累积量级受配置
 * 变更频率约束，进程重启即清。</p>
 *
 * @since 0.1.4
 */
public final class DaRuntimeMcpTools {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaRuntimeMcpTools.class);

    /** 自算指纹的散列截断长度（有效 serverId 后缀用）。 */
    private static final int FINGERPRINT_PREFIX = 12;

    /** 已挂载记录：Agent 实例键控（WeakHashMap，实例销毁后自动可回收）。 */
    private static final Map<BaseAgent, MountedSnapshot> MOUNTED =
            Collections.synchronizedMap(new WeakHashMap<>());

    private DaRuntimeMcpTools() {
    }

    /**
     * 确保当前 Agent 挂载快照中的 MCP 工具（同实例指纹不变为幂等空转）。
     *
     * <p>以 Agent 实例为缓存键：per-Task 模式每任务新建实例，自然隔离；
     * task-loop 多轮共享同一实例，指纹不变时幂等，指纹变化时先卸后挂。</p>
     *
     * @param agent 当前执行 Agent（rail 上下文给出）
     * @param conversationId 会话 id（传递 core 注册链）
     * @param snapshot 运行时配置快照
     */
    public static void ensureMounted(final BaseAgent agent, final String conversationId,
            final DaRuntimeConfig snapshot) {
        if (snapshot == null || snapshot.mcpServers() == null || snapshot.mcpServers().isEmpty()) {
            releaseAgent(agent);
            return;
        }
        String fingerprint = fingerprintOf(snapshot);
        String cacheKey = tenantOf(snapshot) + "|" + fingerprint;
        MountedSnapshot current = MOUNTED.get(agent);
        if (current != null && cacheKey.equals(current.cacheKey())) {
            return;
        }
        unmount(agent);
        List<String> mounted = new ArrayList<>();
        for (Map<String, Object> server : snapshot.mcpServers()) {
            if (Boolean.FALSE.equals(server.get("enabled"))) {
                continue;
            }
            mountServer(agent, server, fingerprint).ifPresent(mounted::add);
        }
        if (!mounted.isEmpty()) {
            MOUNTED.put(agent, new MountedSnapshot(cacheKey, List.copyOf(mounted)));
        }
    }

    /**
     * Agent 销毁时清理——摘除该实例的 MCP 视图并回收缓存条目
     * （DaRuntimeConfigRail.uninit 调用）。
     *
     * @param agent 当前执行 Agent
     */
    public static void releaseAgent(final BaseAgent agent) {
        unmount(agent);
    }

    private static void unmount(final BaseAgent agent) {
        MountedSnapshot old = MOUNTED.remove(agent);
        if (old == null) {
            return;
        }
        for (String serverName : old.serverNames()) {
            agent.getAbilityManager().remove(serverName);
        }
    }

    private static Optional<String> mountServer(final BaseAgent agent, final Map<String, Object> server,
            final String fingerprint) {
        McpServerConfig config = toServerConfig(server, fingerprint);
        String serverName = config.getServerName();
        if (serverName == null || serverName.isBlank()) {
            LOGGER.warn("runtime mcp server skipped: serverName empty");
            return Optional.empty();
        }
        if (agent.getAbilityManager().getMcpServers().containsKey(serverName)) {
            agent.getAbilityManager().remove(serverName);
        }
        List<Result<String>> results =
                Runner.resourceMgr().addMcpServer(config, agent.getCard().getId(), null);
        if (results.stream().anyMatch(Result::isError)) {
            LOGGER.warn("runtime mcp server {} unavailable, its tools are skipped", serverName);
            return Optional.empty();
        }
        AddAbilityResult added = agent.getAbilityManager().add(config);
        if (!added.isAdded()) {
            LOGGER.warn("runtime mcp server {} not visible: {}", serverName, added.getReason());
            return Optional.empty();
        }
        return Optional.of(serverName);
    }

    private static String tenantOf(final DaRuntimeConfig snapshot) {
        return snapshot.tenantId() == null || snapshot.tenantId().isBlank()
                ? "default-user" : snapshot.tenantId();
    }

    /**
     * 快照指纹：优先用调用方携带的 configFingerprint；缺省时自算
     * （serverId/serverPath/clientType/serverName/callTimeoutSeconds/
     * authHeaders 键值对/参数键值规范化后的 SHA-256 截断）。
     * 键名双态兼容：先查 core 键（serverId/serverPath/clientType），
     * 缺省回退到 TS 原生键（id/url/type）。
     *
     * <p>authHeaders 键与值均进散列——只进键名时，凭据值轮换不改变指纹，
     * 导致旧凭据连接被持续复用（stale-credential-cache）。外层 SHA-256
     * 单向，指纹字符串不可逆推明文。上游 configFingerprint 生产方须遵循
     * 同等纪律（凭据变更必须使指纹变化）。</p>
     *
     * @param snapshot 快照
     * @return 指纹
     */
    static String fingerprintOf(final DaRuntimeConfig snapshot) {
        if (snapshot.configFingerprint() != null && !snapshot.configFingerprint().isBlank()) {
            return snapshot.configFingerprint();
        }
        MessageDigest digest = newSha256();
        for (Map<String, Object> server : snapshot.mcpServers()) {
            digest.update(firstStr(server, "serverId", "id", "?").getBytes(StandardCharsets.UTF_8));
            digest.update(firstStr(server, "serverPath", "url", "?").getBytes(StandardCharsets.UTF_8));
            digest.update(firstStr(server, "clientType", "type", "?").getBytes(StandardCharsets.UTF_8));
            digest.update(firstStr(server, "serverName", "name", "?").getBytes(StandardCharsets.UTF_8));
            digest.update(String.valueOf(server.getOrDefault("callTimeoutSeconds", ""))
                    .getBytes(StandardCharsets.UTF_8));
            // authHeaders 键值均进散列（凭据轮换 → 值变 → 指纹变 → 触发重挂）；
            // 外层 SHA-256 单向，指纹字符串不可逆推明文。
            if (server.get("authHeaders") instanceof Map<?, ?> headers) {
                headers.entrySet().stream()
                        .sorted(java.util.Comparator.comparing(e -> String.valueOf(e.getKey())))
                        .forEach(e -> {
                            digest.update(String.valueOf(e.getKey()).getBytes(StandardCharsets.UTF_8));
                            digest.update(String.valueOf(e.getValue()).getBytes(StandardCharsets.UTF_8));
                        });
            }
            Object params = server.get("params");
            if (params instanceof Map<?, ?> map) {
                map.entrySet().stream()
                        .sorted(java.util.Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                        .forEach(entry -> {
                            digest.update(String.valueOf(entry.getKey()).getBytes(StandardCharsets.UTF_8));
                            digest.update(String.valueOf(entry.getValue()).getBytes(StandardCharsets.UTF_8));
                        });
            } else {
                // stdio 形态：command/args/env 挂顶层（TS 原生格式）
                digest.update(String.valueOf(server.getOrDefault("command", "")).getBytes(StandardCharsets.UTF_8));
                digest.update(String.valueOf(server.getOrDefault("args", "")).getBytes(StandardCharsets.UTF_8));
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.substring(0, Math.min(FINGERPRINT_PREFIX * 2, hex.length()));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static McpServerConfig toServerConfig(final Map<String, Object> server,
            final String fingerprint) {
        // 键名双态归一：TS 原生 (id/name/type/url) → core 形态 (serverId/serverName/clientType/serverPath)
        String serverId = firstStr(server, "serverId", "id", "mcp");
        String serverName = firstStr(server, "serverName", "name", serverId);
        String clientType = firstStr(server, "clientType", "type", "openapi-da");
        String serverPath = firstStr(server, "serverPath", "url", "");

        String effectiveId = serverId + "@" + fingerprint.substring(0,
                Math.min(FINGERPRINT_PREFIX, fingerprint.length()));

        Map<String, Object> params = new LinkedHashMap<>();
        if (server.get("params") instanceof Map<?, ?> raw) {
            raw.forEach((key, value) -> params.put(String.valueOf(key), value));
        }
        // stdio 形态：TS 将 command/args/env 挂顶层，归入 params 子对象
        if (!params.containsKey("command") && server.containsKey("command")) {
            params.put("command", server.get("command"));
        }
        if (!params.containsKey("args") && server.containsKey("args")) {
            params.put("args", server.get("args"));
        }
        if (!params.containsKey("env") && server.containsKey("env")) {
            params.put("env", server.get("env"));
        }

        McpServerConfig.Builder builder = McpServerConfig.builder().serverId(effectiveId)
                .serverName(serverName)
                .serverPath(serverPath)
                .clientType(clientType)
                .params(params);
        McpServerConfig config = builder.build();
        if (server.get("authHeaders") instanceof Map<?, ?> headers) {
            Map<String, String> typed = new LinkedHashMap<>();
            headers.forEach((key, value) -> typed.put(String.valueOf(key), String.valueOf(value)));
            config.setAuthHeaders(typed);
        }
        if (server.get("callTimeoutSeconds") instanceof Number timeout) {
            config.setCallTimeoutSeconds(timeout.doubleValue());
        }
        return config;
    }

    /**
     * 返回 server 中第一个非 null 非空的键值，否则返回 fallback。
     *
     * @param server server 条目
     * @param key1 优先查的键
     * @param key2 回退键
     * @param fallback 均缺省时的默认值
     * @return 首个有值的字符串或 fallback
     */
    private static String firstStr(final Map<String, Object> server, final String key1,
            final String key2, final String fallback) {
        Object v1 = server.get(key1);
        if (v1 != null && !String.valueOf(v1).isBlank()) {
            return String.valueOf(v1);
        }
        Object v2 = server.get(key2);
        if (v2 != null && !String.valueOf(v2).isBlank()) {
            return String.valueOf(v2);
        }
        return fallback;
    }

    /**
     * 一次挂载的记录（指纹 + 挂载成功的服务名清单，卸载时按名摘 Agent 视图）。
     *
     * @param cacheKey 租户+指纹键
     * @param serverNames 挂载成功的服务名
     */
    private record MountedSnapshot(String cacheKey, List<String> serverNames) {
    }
}
