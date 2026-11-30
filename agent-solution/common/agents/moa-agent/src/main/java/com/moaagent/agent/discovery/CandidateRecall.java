/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 确定性候选召回算法：
 * utterance 归一化后与 query 完全相等得 1.0；否则 keyword 覆盖率 =
 * 命中关键词总字长 / max(query 字长, 命中关键词总字长)；零分剔除，
 * 分数降序 + id 字典序稳定排序，截取 top-K。
 *
 * @since 0.1.0
 */
public final class CandidateRecall {
    private CandidateRecall() {
    }

    /**
     * 按请求文本为目录候选计算匹配分数并返回相关候选。
     *
     * @param cards 待记录的能力候选列表
     * @param query 本次用户请求文本
     * @param topK 最多返回的候选数量
     * @return 按请求文本为目录候选计算匹配分数并返回相关候选
     */
    public static List<ScoredCandidate> recall(List<CandidateCard> cards, String query, int topK) {
        String normalized = normalize(query);
        if (normalized.isEmpty() || topK <= 0) {
            return List.of();
        }
        return cards.stream()
                .map(card -> new ScoredCandidate(card, score(card, normalized)))
                .filter(scored -> scored.score() > 0.0)
                .sorted(Comparator.comparingDouble(ScoredCandidate::score).reversed()
                        .thenComparing(scored -> scored.card().id()))
                .limit(topK)
                .toList();
    }

    static double score(CandidateCard card, String normalizedQuery) {
        for (String utterance : card.utterances()) {
            if (normalize(utterance).equals(normalizedQuery)) {
                return 1.0;
            }
        }
        int covered = 0;
        for (String keyword : card.keywords()) {
            String normalizedKeyword = normalize(keyword);
            if (!normalizedKeyword.isEmpty() && normalizedQuery.contains(normalizedKeyword)) {
                covered += normalizedKeyword.length();
            }
        }
        if (covered == 0) {
            return 0.0;
        }
        return (double) covered / Math.max(normalizedQuery.length(), covered);
    }

    static String normalize(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    }

    public record ScoredCandidate(CandidateCard card, double score) {
    }
}
