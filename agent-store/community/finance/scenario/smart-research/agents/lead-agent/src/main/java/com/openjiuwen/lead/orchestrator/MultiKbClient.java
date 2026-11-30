/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.mvp.KbClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * MultiKbClient — 组合多个 {@link KbClient}，统一检索聚合。
 * 
 * <p>每个 KB（公共或用户）对应一个 KbClient（InternalKbClient），
 * 本类包装多个 KbClient，检索时并发查所有 KB，合并去重排序。
 * 
 * <p>对子智能体透明：它只拿到一个 KbClient，不知道背后是 1 个还是 N 个 KB。
 *
 * @since v1.0.0
 */
public class MultiKbClient implements KbClient {
    private static final Logger log = LoggerFactory.getLogger(MultiKbClient.class);

    private final List<KbClient> clients;
    private final List<String> kbNames;

    public MultiKbClient(List<KbClient> clients, List<String> kbNames) {
        this.clients = new ArrayList<>(clients);
        this.kbNames = new ArrayList<>(kbNames);
    }

    @Override
    public List<KbResult> retrieve(String query, int topK) {
        List<KbResult> all = new ArrayList<>();
        for (int i = 0; i < clients.size(); i++) {
            KbClient c = clients.get(i);
            if (!c.isAvailable()) {
                log.debug("MultiKbClient: kb '{}' not available, skip", kbNames.get(i));
                continue;
            }
            try {
                List<KbResult> results = c.retrieve(query, topK);
                all.addAll(results);
                log.debug("MultiKbClient: kb '{}' returned {} results for query='{}'",
                        kbNames.get(i), results.size(), query.length() > 50 ? query.substring(0, 50) + "..." : query);
            } catch (IllegalStateException e) {
                // 边界兜底：子 KbClient 检索失败（RAG 实现侧包装）；单个 KB 失败不影响其它 KB
                log.warn("MultiKbClient: kb '{}' retrieve failed: {}", kbNames.get(i), e.getMessage());
            }
        }
        return deduplicateAndLimit(all, topK);
    }

    @Override
    public boolean isAvailable() {
        return clients.stream().anyMatch(KbClient::isAvailable);
    }

    @Override
    public String getLastError() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clients.size(); i++) {
            String err = clients.get(i).getLastError();
            if (!err.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append("; ");
                }
                sb.append(kbNames.get(i)).append(": ").append(err);
            }
        }
        return sb.toString();
    }

    @Override
    public String fetchSectionText(String sectionId, int topK) {
        int fetchTopK = Math.max(topK, 50);
        StringBuilder sb = new StringBuilder();
        sb.append("【章节全文：").append(sectionId).append("（多 KB 聚合）】\n\n");
        int total = 0;
        for (int i = 0; i < clients.size(); i++) {
            KbClient c = clients.get(i);
            if (!c.isAvailable()) {
                continue;
            }
            try {
                String text = c.fetchSectionText(sectionId, fetchTopK);
                if (text != null && !text.isEmpty() && !text.contains("*无检索结果*")) {
                    sb.append("--- 来源：").append(kbNames.get(i)).append(" ---\n");
                    sb.append(text).append("\n");
                    total++;
                }
            } catch (IllegalStateException e) {
                // 边界兜底：子 KbClient 章节全文获取失败（RAG 实现侧包装）；单个 KB 失败不影响其它 KB
                log.warn("MultiKbClient: kb '{}' fetchSectionText failed: {}", kbNames.get(i), e.getMessage());
            }
        }
        if (total == 0) {
            return "*无检索结果*";
        }
        return sb.toString();
    }

    /**
     * 去重：前 100 字相同的片段只保留分数最高的。 
     *
     * @param results 结果列表。
     * @param limit 上限。
     * @return 返回处理结果。
     */
    private List<KbResult> deduplicateAndLimit(List<KbResult> results, int limit) {
        results.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<KbResult> deduped = new ArrayList<>();
        for (KbResult r : results) {
            String prefix = r.text().length() > 100 ? r.text().substring(0, 100) : r.text();
            boolean isDup = false;
            for (KbResult existing : deduped) {
                String existingPrefix = existing.text().length() > 100
                        ? existing.text().substring(0, 100) : existing.text();
                if (prefix.equals(existingPrefix)) {
                    isDup = true;
                    break;
                }
            }
            if (!isDup) {
                deduped.add(r);
                if (deduped.size() >= limit) {
                    break;
                }
            }
        }
        return deduped;
    }
}