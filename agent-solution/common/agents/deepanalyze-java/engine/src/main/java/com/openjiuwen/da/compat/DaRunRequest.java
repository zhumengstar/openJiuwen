/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * DA run-stream 请求模型（与 DA 前端/后端既有入体契约一致，字段名 camelCase 不动）。
 *
 * @param sessionId 会话 id（映射 ServeRequest.conversationId）
 * @param input 用户输入文本
 * @param mediaIds 上传媒体 id 列表
 * @param agentType agent 类型（缺省 general）
 * @param maxTurns 每请求轮次上限（消费通道以 core 弹性预算特性合入为前置）
 * @param scope 知识库范围（kbIds 或 knowledgeBases 双形态）
 * @param toolsOverride 本 run 工具清单覆盖
 * @param teamId 团队标识（FEAT-069 R1——装配解析唯一键；存在时走团队执行通道）
 * @param settingsRef settings 引用标识（一期透传占位——只入 metadata 不被消费）
 * @param sessionMemoryRef 会话记忆引用标识（一期透传占位——只声明引用关系）
 * @param runtimeConfig 运行时配置快照（MCP/hooks 等用户级动态配置随任务载荷传入）
 * @since 0.1.1
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DaRunRequest(String sessionId, String input, List<String> mediaIds, String agentType, Integer maxTurns,
        Map<String, Object> scope, List<String> toolsOverride, String teamId, String settingsRef,
        String sessionMemoryRef, DaRuntimeConfig runtimeConfig) {

    /**
     * 七参便捷构造（既有调用方零改动——三新字段缺省 null）。
     *
     * @param sessionId 会话
     * @param input 输入
     * @param mediaIds 媒体
     * @param agentType 类型
     * @param maxTurns 轮上限
     * @param scope 范围
     * @param toolsOverride 工具覆盖
     */
    public DaRunRequest(final String sessionId, final String input, final List<String> mediaIds,
            final String agentType, final Integer maxTurns, final Map<String, Object> scope,
            final List<String> toolsOverride) {
        this(sessionId, input, mediaIds, agentType, maxTurns, scope, toolsOverride, null, null, null, null);
    }
}
