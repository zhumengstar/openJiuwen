/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.routing.context.RequestEnvelope;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 构造候选业务选择提示，并解析用户的编号或名称选择。
 *
 * @since 0.1.0
 */
public final class CandidateSelection {
    private CandidateSelection() {
    }

    /**
     * 按候选顺序生成编号、名称和描述组成的选择项。
     *
     * @param candidates 按展示顺序排列的候选列表
     * @return 按候选顺序生成编号、名称和描述组成的选择项
     */
    public static List<Map<String, Object>> options(List<CandidateCard> candidates) {
        List<Map<String, Object>> options = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            CandidateCard candidate = candidates.get(index);
            String number = String.valueOf(index + 1);
            options.add(Map.of("label", number + ". " + candidate.name(), "value", number,
                    "candidate_id", candidate.id(), "description", candidate.description()));
        }
        return options;
    }

    /**
     * 仅在编号、名称或标识唯一匹配时解析用户选择。
     *
     * @param candidates 按展示顺序排列的候选列表
     * @param input 待解析的输入数据
     * @return 仅在编号、名称或标识唯一匹配时解析用户选择
     */
    public static Optional<CandidateCard> resolve(List<CandidateCard> candidates, Object input) {
        String answer = answer(input);
        List<CandidateCard> matches = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            CandidateCard candidate = candidates.get(index);
            String number = String.valueOf(index + 1);
            if (number.equals(answer) || (number + ". " + candidate.name()).equals(answer)
                    || candidate.id().equals(answer) || candidate.name().equals(answer) || candidate.intent()
                            .equals(answer)) {
                matches.add(candidate);
            }
        }
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    /**
     * 从原始响应或结构化回答中提取用户选择文本。
     *
     * @param input 待解析的输入数据
     * @return 从原始响应或结构化回答中提取用户选择文本
     */
    public static String answer(Object input) {
        if (input instanceof String text) {
            return RequestEnvelope.query(text).trim();
        }
        if (input instanceof Number number) {
            return number.toString();
        }
        if (input instanceof Map<?, ?> map) {
            if (map.get("answer") instanceof String text) {
                return RequestEnvelope.query(text).trim();
            }
            if (map.get("answer") instanceof Number number) {
                return number.toString();
            }
            if (map.get("answers") instanceof Map<?, ?> answers && answers.size() == 1) {
                return RequestEnvelope.query(String.valueOf(answers.values().iterator().next())).trim();
            }
            return RequestEnvelope.query(map).trim();
        }
        return "";
    }
}
