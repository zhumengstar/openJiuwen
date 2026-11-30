/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Covers every message, and never separates an assistant call from its results.
 *
 * @since 2026-10-15
 */
final class ApiRoundPartitioner {
    Partition partition(List<BaseMessage> messages, int messagesToKeep) {
        int prefix = 0;
        while (prefix < messages.size() && "system".equals(messages.get(prefix).getRole())) {
            requireText(messages.get(prefix++));
        }
        List<List<BaseMessage>> groups = new ArrayList<>();
        int start = collectGroups(messages, prefix, groups);
        List<BaseMessage> tail = new ArrayList<>(messages.subList(start, messages.size()));
        int keep = groups.size();
        while (keep > 0 && tail.size() < messagesToKeep) {
            tail.addAll(0, groups.get(--keep));
        }
        return new Partition(List.copyOf(messages.subList(0, prefix)), List.copyOf(groups.subList(0, keep)),
                List.copyOf(tail));
    }

    private static int collectGroups(List<BaseMessage> messages, int prefix, List<List<BaseMessage>> groups) {
        Set<String> pending = new HashSet<>();
        Set<String> seenCalls = new HashSet<>();
        int start = prefix;
        for (int i = prefix; i < messages.size(); i++) {
            BaseMessage message = messages.get(i);
            requireText(message);
            if ("system".equals(message.getRole())) {
                throw new IllegalArgumentException("middle system message");
            }
            if (message instanceof ToolMessage tool) {
                if (!pending.remove(tool.getToolCallId())) {
                    throw new IllegalArgumentException("orphan or duplicate tool result");
                }
                if (pending.isEmpty()) {
                    groups.add(List.copyOf(messages.subList(start, i + 1)));
                    start = i + 1;
                }
                continue;
            }
            if (!pending.isEmpty()) {
                throw new IllegalArgumentException("interrupted tool round");
            }
            if (message instanceof AssistantMessage assistant) {
                if (assistant.getToolCalls() != null && !assistant.getToolCalls().isEmpty()) {
                    registerCalls(assistant, pending, seenCalls);
                } else {
                    groups.add(List.copyOf(messages.subList(start, i + 1)));
                    start = i + 1;
                }
            } else {
                // User messages stay with the next assistant response, or in the protected pending tail.
                if (!"user".equals(message.getRole())) {
                    throw new IllegalArgumentException("unsupported role");
                }
            }
        }
        return start;
    }

    private static void registerCalls(AssistantMessage assistant, Set<String> pending, Set<String> seenCalls) {
        for (ToolCall call : assistant.getToolCalls()) {
            if (call == null || call.getId() == null || call.getId().isBlank() || !seenCalls.add(call.getId())) {
                throw new IllegalArgumentException("missing or duplicate call id");
            }
            pending.add(call.getId());
        }
    }

    private static void requireText(BaseMessage message) {
        if (message == null || (message.getContent() != null && !(message.getContent() instanceof String))) {
            throw new IllegalArgumentException("only text messages supported");
        }
    }

    record Partition(List<BaseMessage> systemPrefix, List<List<BaseMessage>> middleGroups,
            List<BaseMessage> protectedTail) {
    }
}
