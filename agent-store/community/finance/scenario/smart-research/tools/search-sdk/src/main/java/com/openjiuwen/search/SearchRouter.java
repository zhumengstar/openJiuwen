/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * SearchRouter — 网页搜索多源路由（唯一 {@link SearchClient} bean，MR-S）。
 * 
 * <p>多 provider 并存装配（各自 key 已配即装配），本类经 {@code ApplicationContext} 收集为
 * {@code provider 名 → client} 路由表：
 * <ul>
 *   <li>{@link #search(String)} → 默认源（{@code search.provider} 指定；未指定或未装配回落路由表第一个）</li>
 *   <li>{@link #search(String, String)} → 按 {@code provider} 选源；未知/未配的 provider 回落默认源</li>
 * </ul>
 * 
 * <p><b>兼容存量</b>：消费方 {@code @Autowired SearchClient} 拿本类，行为=默认源，与旧单选装配等价
 * （单选场景路由表仅一个 provider）。未配任何源 → {@code search()} 返回空串 + 日志（对齐旧「key 未配返回空串」）。
 * 
 * <p><b>装配语义变化（2026-09-15）</b>：旧 {@code SearchAutoConfiguration} 按 {@code search.provider}
 * 单值装配一个 client；现所有 key 已配的 provider 都装配，{@code search.provider} 仅定默认源。
 * 各 client 的 {@link #providerName()} 非空且 {@link #isConfigured()} 且 {@link #isEnabled()}
 * 才入路由表（见接口默认方法；2026-09-21 起加启用维度——key 已配≠启用，mock/占位 key 治理）。
 *
 * @since v1.0.0
 */
@Component
public class SearchRouter implements SearchClient {
    private static final Logger log = LoggerFactory.getLogger(SearchRouter.class);

    private final Map<String, SearchClient> providers = new LinkedHashMap<>();

    @Autowired
    private ApplicationContext ctx;

    @Value("${search.provider:}")
    private String defaultProviderCfg;

    @PostConstruct
    void init() {
        // 用 ApplicationContext 收齐全部 SearchClient bean（避开构造器 List 注入的自引用循环）
        for (Map.Entry<String, SearchClient> e : ctx.getBeansOfType(SearchClient.class).entrySet()) {
            SearchClient c = e.getValue();
            if (c.getClass() == SearchRouter.class) {
                continue;
            }
            String pn = c.providerName();
            if (pn == null || pn.isBlank() || !c.isConfigured() || !c.isEnabled()) {
                log.debug("SearchRouter: skip source bean {} (providerName={}, configured={}, enabled={})",
                        e.getKey(), pn, c.isConfigured(), c.isEnabled());
                continue;
            }
            providers.put(pn, c);
        }
        String def = defaultProviderCfg == null ? "" : defaultProviderCfg.trim();
        if (def.isEmpty() || !providers.containsKey(def)) {
            if (!def.isEmpty() && !providers.isEmpty()) {
                log.warn("SearchRouter: default source {} not wired (key not configured?), fall back to {}", def,
                        providers.keySet().iterator().next());
            }
            defaultProviderCfg = providers.isEmpty() ? null : providers.keySet().iterator().next();
        } else {
            defaultProviderCfg = def;
        }
        if (providers.isEmpty()) {
            log.warn("SearchRouter: no available search source (no API key configured), search() returns empty string");
        }
        log.info("SearchRouter: sources={} default={}", providers.keySet(), defaultProviderCfg);
    }

    @Override
    public String search(String keyword) {
        return doSearch(keyword, defaultProviderCfg);
    }

    @Override
    public String search(String keyword, String provider) {
        return doSearch(keyword, provider);
    }

    /**
     * 网页搜索（按 provider 选源 + 站点白名单，2026-09-22 事前定向）。
     * 
     * <p>白名单经 {@link SearchClient#search(String, List)} 透传——原生支持站点参数的源
     * 事前定向，不支持的源丢弃走事后闸兜底。供 fin-mcp-server 的
     * web_search_{provider} 工具透传。
     *
     * @param keyword 关键词。
     * @param provider 提供者。
     * @param domains 域名列表。
     * @return 返回搜索的结果。
     */
    public String search(String keyword, String provider, java.util.List<String> domains) {
        return resolve(provider).map(c -> c.search(keyword, domains)).orElse("");
    }

    private String doSearch(String keyword, String provider) {
        return resolve(provider).map(c -> c.search(keyword)).orElse("");
    }

    /**
     * 按 provider 解析搜索客户端；未知/未配回落默认源，无任何源返回 {@link Optional#empty()}。
     * 
     * <p>公开供 fin-mcp-server 的 web_search_{provider} 工具及测试用。
     *
     * @param provider 提供者。
     * @return 返回解析的结果。
     */
    public Optional<SearchClient> resolve(String provider) {
        if (provider != null && !provider.isBlank() && providers.containsKey(provider)) {
            return Optional.of(providers.get(provider));
        }
        if (defaultProviderCfg != null) {
            return Optional.ofNullable(providers.get(defaultProviderCfg));
        }
        return Optional.empty();
    }

    /**
     * 当前默认源 provider 名（无可用源返回 null）。 
     *
     * @return 返回默认提供者。
     */
    public String getDefaultProvider() {
        return defaultProviderCfg;
    }

    /**
     * 路由表 provider 名集合（快照，测试/运维诊断用）。 
     *
     * @return 返回处理结果。
     */
    public Map<String, SearchClient> getProviders() {
        return new LinkedHashMap<>(providers);
    }
}
