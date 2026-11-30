/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * 任务载荷中的运行时配置快照（DA Remote 模式缺口定案：用户级动态配置
 * 随任务载荷传入，不经接口、不读库）。
 *
 * <p>纪律：快照在任务发起时固化，本次任务内不随配置变更而变化；内容可能含
 * 敏感材料（MCP 凭据）——不落盘、不进日志、不进事件流。version 不识别时
 * 受理侧按协议错误拒绝，不静默忽略。</p>
 *
 * @param version 协议版本（当前只认 1）
 * @param tenantId 租户隔离键
 * @param sessionId 会话隔离键
 * @param configFingerprint 配置指纹（只用于变化比较，不得含可反推凭据的信息）
 * @param mcpServers MCP server 生效快照（TS settings mcp_servers 原生行——
 *                   id/name/type/url/command/args/env/enabled 键族，消费侧
 *                   DaRuntimeMcpTools 做键族归一到宿主配置面）
 * @param hooks hooks 生效快照（TS settings agent_hooks 原生行数组；本期
 *              只建档暂存，执行语义随 hooks 承接特性落地）
 * @since 0.1.4
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DaRuntimeConfig(Integer version, String tenantId, String sessionId, String configFingerprint,
        List<Map<String, Object>> mcpServers, List<Map<String, Object>> hooks) {

    /** 当前协议版本。 */
    public static final int SUPPORTED_VERSION = 1;
}
