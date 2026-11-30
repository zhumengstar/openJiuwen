/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import java.util.List;

/**
 * 网页搜索客户端抽象（采集层多路检索用）。
 * 
 * <p>实现按配置注入：Petal 联网增强（默认）或博查2，由 {@code search.provider} 切换。
 * 
 * <p><b>多源路由（2026-09-15 起，MR-S）</b>：多个 provider 可并存装配（各自 key 已配即装配），
 * {@link SearchRouter} 为唯一 {@code SearchClient} bean，按 {@code search.provider} 定默认源、
 * 按 {@code provider} 参数选源。存量消费方注入 {@code SearchClient} 拿 Router，行为=默认源，零改动。
 * 
 * <p>路由元数据（供 {@link SearchRouter} 构建路由表）：
 * <ul>
 *   <li>{@link #providerName()} — provider 标识（petal/bochaai），空=不可路由被忽略</li>
 *   <li>{@link #isConfigured()} — 是否已配置（key 非空），未配的源不进路由表</li>
 * </ul>
 *
 * @since v1.0.0
 */
public interface SearchClient {
    /**
     * 网页搜索（默认源）。
     *
     * @param keyword 搜索关键词
     * @return 拼接素材文本（每条 标题+摘要）；key 未配或调用失败返回空串
     */
    String search(String keyword);

    /**
     * 网页搜索（按 provider 选源）。
     *
     * <p>默认实现回落 {@link #search(String)}（默认源）；{@link SearchRouter} override 后
     * 按 {@code provider} 路由：未知/未配的 provider 回落默认源。MCP 能力容器（fin-mcp-server）
     * 的 web_search_{provider} 工具按此参数透传选源。
     *
     * @param keyword  搜索关键词
     * @param provider 搜索源标识（如 petal / bochaai）
     * @return 拼接素材文本；key 未配或调用失败返回空串
     */
    default String search(String keyword, String provider) {
        return search(keyword);
    }

    /**
     * 网页搜索（带站点白名单，2026-09-22 事前定向）。
     *
     * <p>默认实现丢弃 domains 走单参版——<b>不支持站点参数的源自然回落「事后过滤兜底」</b>；
     * 原生支持站点参数的源覆写把白名单透传给引擎，检索结果本身即白名单内。
     *
     * @param keyword 搜索关键词
     * @param domains 站点白名单域（null/空 = 不约束，等同单参版）
     * @return 拼接素材文本；key 未配或调用失败返回空串
     */
    default String search(String keyword, List<String> domains) {
        return search(keyword);
    }

    /**
     * 是否支持站点白名单事前定向（2026-09-22 源能力标注）：true=覆写了 {@link #search(String, List)}
     * 把 domains 透传引擎；false=domains 被丢弃，走事后过滤兜底。
     * 供 fin-mcp-server /sources 源目录下发、编排页「检索引擎」下拉标注展示。
     *
     * @return 返回处理结果。
     */
    default boolean supportsDomains() {
        return false;
    }

    /**
     * provider 标识（默认空=不可路由，SearchRouter 忽略；BaseWebSearchClient 返回 name()）。 
     *
     * @return 返回提供者名称的结果。
     */
    default String providerName() {
        return "";
    }

    /**
     * 是否已配置（默认 true；BaseWebSearchClient 按 key 非空判断）。 
     *
     * @return 返回布尔结果。
     */
    default boolean isConfigured() {
        return true;
    }

    /**
     * 是否启用（2026-09-21 启用维度：key 已配 ≠ 启用——mock/占位 key 的源不进路由表、
     * 不计可用，根治哑弹骗过上游源健康门；默认 true=旧行为）。
     *
     * @return 返回布尔结果。
     */
    default boolean isEnabled() {
        return true;
    }
}
