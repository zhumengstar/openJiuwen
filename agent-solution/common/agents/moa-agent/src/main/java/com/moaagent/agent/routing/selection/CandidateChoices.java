/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.selection;

import com.fasterxml.jackson.core.type.TypeReference;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 记录用户已选择的业务候选，为后续含糊请求提供选择历史参考。
 *
 * @since 0.1.0
 */
public final class CandidateChoices {
    /**
     * 会话持久化状态使用的字段键。
     */
    public static final String STATE_KEY = "__moa_candidate_choices__";

    private static final int MAX_CHOICES = 32;

    private CandidateChoices() {
    }

    /**
     * 保存用户明确选择的业务路由，用于后续含糊请求消歧。
     *
     * @param session 当前请求所属会话
     * @param request 待处理请求
     * @param selected 用户明确选择的候选
     */
    public static void remember(AgentSessionApi session, String request, CandidateCard selected) {
        String key = requestKey(request);
        if (key.isEmpty()) {
            return;
        }
        List<Choice> choices = read(session);
        Choice choice = new Choice(key, selected.adapter(), selected.intent());
        choices.remove(choice);
        choices.add(choice);
        if (choices.size() > MAX_CHOICES) {
            choices.remove(0);
        }
        session.updateState(Map.of(STATE_KEY, Json.write(choices)));
    }

    /**
     * 仅在明确续接且历史选择唯一匹配时提供候选参考。
     *
     * @param session 当前请求所属会话
     * @param request 待处理请求
     * @param recalled 本次请求召回的候选
     * @return 仅在明确续接且历史选择唯一匹配时提供候选参考
     */
    public static Optional<CandidateCard> resolve(AgentSessionApi session, String request,
            List<CandidateCard> recalled) {
        String text = normalize(request).replaceFirst("^(?:请|帮我)+", "");
        if (!text.startsWith("继续") && !text.startsWith("接着")) {
            return Optional.empty();
        }
        String key = requestKey(text);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        List<Choice> choices = read(session).stream().filter(choice -> choice.requestKey().equals(key)).distinct()
                .toList();
        if (choices.size() != 1) {
            return Optional.empty();
        }
        Choice choice = choices.get(0);
        List<CandidateCard> matches = recalled.stream().filter(card -> card.adapter().equals(choice.adapter())
                && card.intent().equals(choice.intent())).toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private static String requestKey(String request) {
        return normalize(request).replaceFirst("^(?:请|帮我|我要|我想|继续|接着)+", "");
    }

    private static String normalize(String request) {
        return request == null ? "" : request.strip().replaceAll("\\s+", "")
                .replaceFirst("[。！？!?]+$", "");
    }

    private static List<Choice> read(AgentSessionApi session) {
        Object stored = session.getState(STATE_KEY);
        if (stored == null) {
            return new ArrayList<>();
        }
        if (!(stored instanceof String text)) {
            throw new IllegalStateException("持久化会话状态必须为 JSON 字符串");
        }
        try {
            return Json.MAPPER.readValue(text, new TypeReference<List<Choice>>() { });
        } catch (IOException exception) {
            throw new IllegalStateException("候选澄清记录损坏", exception);
        }
    }

    public record Choice(String requestKey, String adapter, String intent) {
    }
}
