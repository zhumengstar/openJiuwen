/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import java.util.List;

/**
 * DA 请求级工具上下文（会话/租户/知识库作用域）。
 *
 * <p>工具平台（OpenAPI 服务）按 RFC-002 铁律要求每次请求携带四个上下文头
 * （X-Session-Id/X-Tenant-Id/X-Kb-Scope/X-Request-Id），其中会话、租户、KB
 * 作用域是请求级动态值，不能写死在 YAML。本记录是宿主侧从 DA run 请求到
 * OpenAPI 工具调用之间传递这些值的载体：controller 入体 → ServeRequest
 * metadata → Handler 建档（{@link DaToolContextRegistry}）→ Rail 解析
 * （按 conversationId）→ 工具调用窗口 ThreadLocal（{@link DaToolContextHolder}）
 * → {@code DaOpenApiClient} 写入 HTTP Header。</p>
 *
 * @param sessionId DA 会话 id（= ServeRequest conversationId）
 * @param tenantId 租户 id（缺省 default-user，RLS 收窄口径与 controller 一致）
 * @param kbScope 知识库作用域 id 列表（空列表表示无作用域）
 * @param webSearch 联网开关（请求 scope.webSearch；只有显式 false 才关闭，DA 同源
 *                  agent-runner.ts:1829 {@code scope?.webSearch ?? true}）
 * @since 0.1.1
 */
public record DaToolContext(String sessionId, String tenantId, List<String> kbScope, boolean webSearch) {
    /**
     * 构造上下文（kbScope 防御性拷贝为不可变列表）。
     *
     * @param sessionId DA 会话 id
     * @param tenantId 租户 id
     * @param kbScope 知识库作用域 id 列表（null 归一为空列表）
     * @param webSearch 联网开关
     */
    public DaToolContext {
        kbScope = kbScope == null ? List.of() : List.copyOf(kbScope);
    }

    /**
     * 构造上下文（联网开关缺省打开）。
     *
     * @param sessionId DA 会话 id
     * @param tenantId 租户 id
     * @param kbScope 知识库作用域 id 列表
     */
    public DaToolContext(String sessionId, String tenantId, List<String> kbScope) {
        this(sessionId, tenantId, kbScope, true);
    }

    /**
     * 是否存在知识库作用域（条件展示与 X-Kb-Scope 取值判定输入）。
     *
     * @return 有作用域为 true
     */
    public boolean hasKbScope() {
        return !kbScope.isEmpty();
    }
}
