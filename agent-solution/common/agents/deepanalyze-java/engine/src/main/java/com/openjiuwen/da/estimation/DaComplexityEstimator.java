/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.estimation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * DA 复杂度估算器：纯启发式打分（输入长度、关键词命中、句数、Agent 类型先验）。
 *
 * <p>不调模型、不引入网络或外部服务依赖、零成本、确定性可重复（同一输入同一档位）。
 * 档位阈值经宿主配置面可覆盖（EstimationThresholds）。容量边界：估算输入按
 * {@link #MAX_INPUT_LENGTH} 截断，超出部分不参与打分（固定上限，配置说明见 L2 §6.2）。
 * 建议轮次经 core 弹性预算"建议轮数"配置面注入（前置：core 特性合入）；
 * 前置未满足时估算器照常产出事件，不注入、不改变现状固定轮次行为。</p>
 *
 * @since 0.1.1
 */
public class DaComplexityEstimator {
    /**
     * 估算输入最大长度（字符数，容量边界固定值）：超出部分截断不参与打分。
     */
    public static final int MAX_INPUT_LENGTH = 10000;

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。.!！?？；;\\n]+");
    private static final List<String> COMPLEX_KEYWORDS = List.of("深度", "全面", "对比", "分析", "报告", "梳理",
            "汇总", "评估", "deep", "comprehensive", "compare", "analyze", "analyse", "report", "evaluate",
            "summary");
    private static final int LENGTH_MEDIUM_THRESHOLD = 200;
    private static final int LENGTH_COMPLEX_THRESHOLD = 1000;
    private static final int SENTENCE_MEDIUM_THRESHOLD = 3;
    private static final int SENTENCE_COMPLEX_THRESHOLD = 6;
    private static final int KEYWORD_COMPLEX_THRESHOLD = 3;

    private final int simpleRounds;
    private final int mediumRounds;
    private final int complexRounds;
    private final int agentTypePrior;
    private final EstimationThresholds thresholds;

    /**
     * 构造估算器（Agent 类型先验档位为 0、默认档位阈值，DA 宿主主 Agent 场景）。
     *
     * @param simpleRounds 简单档建议轮次
     * @param mediumRounds 中等档建议轮次
     * @param complexRounds 复杂档建议轮次
     */
    public DaComplexityEstimator(int simpleRounds, int mediumRounds, int complexRounds) {
        this(simpleRounds, mediumRounds, complexRounds, 0, EstimationThresholds.DEFAULT);
    }

    /**
     * 构造估算器（默认档位阈值）。
     *
     * @param simpleRounds 简单档建议轮次
     * @param mediumRounds 中等档建议轮次
     * @param complexRounds 复杂档建议轮次
     * @param agentTypePrior Agent 类型先验档位分（0-2，计入总分）
     */
    public DaComplexityEstimator(int simpleRounds, int mediumRounds, int complexRounds, int agentTypePrior) {
        this(simpleRounds, mediumRounds, complexRounds, agentTypePrior, EstimationThresholds.DEFAULT);
    }

    /**
     * 构造估算器。
     *
     * @param simpleRounds 简单档建议轮次
     * @param mediumRounds 中等档建议轮次
     * @param complexRounds 复杂档建议轮次
     * @param agentTypePrior Agent 类型先验档位分（0-2，计入总分）
     * @param thresholds 档位阈值（宿主配置面可覆盖）
     */
    public DaComplexityEstimator(int simpleRounds, int mediumRounds, int complexRounds, int agentTypePrior,
            EstimationThresholds thresholds) {
        if (agentTypePrior < 0 || agentTypePrior > 2) {
            throw new IllegalArgumentException("agentTypePrior must be in [0, 2], got " + agentTypePrior);
        }
        this.simpleRounds = simpleRounds;
        this.mediumRounds = mediumRounds;
        this.complexRounds = complexRounds;
        this.agentTypePrior = agentTypePrior;
        this.thresholds = thresholds;
    }

    /**
     * 对任务输入做启发式估算。
     *
     * @param taskInput 任务输入文本（可为 null，按简单档处理；超出 MAX_INPUT_LENGTH 截断）
     * @return 估算结果（档位 + 建议轮次 + 打分因子明细）
     */
    public ComplexityEstimate estimate(String taskInput) {
        String input = taskInput == null ? "" : taskInput;
        if (input.length() > MAX_INPUT_LENGTH) {
            input = input.substring(0, MAX_INPUT_LENGTH);
        }
        Map<String, Integer> factors = new LinkedHashMap<>();
        int lengthScore = scoreLength(input);
        int keywordScore = scoreKeywords(input);
        int sentenceScore = scoreSentences(input);
        factors.put("lengthScore", lengthScore);
        factors.put("keywordScore", keywordScore);
        factors.put("sentenceScore", sentenceScore);
        // Agent 类型先验：DA 宿主主 Agent 先验档位为 0（子 Agent 场景预留，经构造参数覆盖）
        factors.put("agentTypePrior", agentTypePrior);
        int total = lengthScore + keywordScore + sentenceScore + agentTypePrior;
        factors.put("totalScore", total);
        if (total >= thresholds.scoreComplex()) {
            return new ComplexityEstimate(ComplexityEstimate.Tier.COMPLEX, complexRounds, Map.copyOf(factors));
        }
        if (total >= thresholds.scoreMedium()) {
            return new ComplexityEstimate(ComplexityEstimate.Tier.MEDIUM, mediumRounds, Map.copyOf(factors));
        }
        return new ComplexityEstimate(ComplexityEstimate.Tier.SIMPLE, simpleRounds, Map.copyOf(factors));
    }

    private static int scoreLength(String input) {
        if (input.length() > LENGTH_COMPLEX_THRESHOLD) {
            return 2;
        }
        if (input.length() >= LENGTH_MEDIUM_THRESHOLD) {
            return 1;
        }
        return 0;
    }

    private static int scoreKeywords(String input) {
        String lowered = input.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String keyword : COMPLEX_KEYWORDS) {
            if (lowered.contains(keyword)) {
                hits++;
            }
        }
        if (hits >= KEYWORD_COMPLEX_THRESHOLD) {
            return 2;
        }
        return hits > 0 ? 1 : 0;
    }

    private static int scoreSentences(String input) {
        long count = SENTENCE_SPLIT.splitAsStream(input).filter(segment -> !segment.isBlank()).count();
        if (count > SENTENCE_COMPLEX_THRESHOLD) {
            return 2;
        }
        if (count >= SENTENCE_MEDIUM_THRESHOLD) {
            return 1;
        }
        return 0;
    }
}
