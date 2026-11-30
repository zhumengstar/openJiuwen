/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Fallback excerpts retain bounded source facts, never inferred assistant claims.
 *
 * @since 2026-10-19
 */
class ExcerptTest {
    @Test
    void boundsDistinctUserExcerptsWithoutSplittingUnicode() {
        List<BaseMessage> messages = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            var user = new UserMessage("u" + i + ":" + "🐳".repeat(210));
            messages.add(user);
            if (i == 0) {
                messages.add(new UserMessage(user.getContentAsString()));
            }
            messages.add(new AssistantMessage("unverified assistant conclusion"));
        }
        String summary = fallback(messages);
        assertThat(summary).contains("u0:", "u9:", "🐳…").doesNotContain("u10:", "u11:",
                "unverified assistant conclusion");
        assertThat(summary.codePoints()).noneMatch(point -> point >= 0xD800 && point <= 0xDFFF);
        assertThat(summary).containsOnlyOnce("u0:");
    }

    @Test
    void readsNestedKeyedFactsAndIgnoresMalformedArguments() {
        var calls = List.of(new ToolCall("nested", "function", "lookup", """
                {"requests":[{"file_path":"/tmp/full name.txt","query":"exact query"}],
                 "ignored":"not a query or path"}
                """, null), new ToolCall("invalid", "function", "lookup", "{broken", null));
        var assistant = new AssistantMessage("");
        assistant.setToolCalls(calls);
        String summary = fallback(List.of(new UserMessage("do not submit anything"), assistant,
                new ToolMessage("report has not been submitted", "nested"), new ToolMessage("no result", "invalid")));
        assertThat(summary).contains("do not submit anything", "report has not been submitted", "/tmp/full name.txt",
                "exact query", "lookup").doesNotContain("not a query or path", "{broken");
    }

    @Test
    void independentlyBoundsToolsPathsQueriesAndResults() {
        List<BaseMessage> messages = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            var assistant = new AssistantMessage("");
            assistant.setToolCalls(List.of(new ToolCall("c" + i, "function", "tool" + i,
                    "{\"path\":\"file" + i + "\",\"query\":\"term" + i + "\"}", null)));
            messages.add(assistant);
            messages.add(new ToolMessage("finding" + i + ":" + "r".repeat(100), "c" + i));
        }
        String summary = fallback(messages);
        // Identifier protection is independent of excerpt quotas and still retains every selected file value.
        assertThat(summary).contains("file20");
        String excerpts = summary.substring(0, summary.indexOf("<preserved_identifiers>"));
        assertThat(excerpts).contains("tool7", "file19", "term14", "finding4:").doesNotContain("tool8", "file20",
                "term15", "finding5:");
    }

    private static String fallback(List<BaseMessage> prefix) {
        List<BaseMessage> history = new ArrayList<>(prefix);
        history.addAll(ProcessorTest.history());
        var created = new ContextEngine().createContext("excerpts", null, List.of(), history, null);
        if (!(created instanceof SessionModelContext context)) {
            throw new AssertionError("expected session context");
        }
        var processor = ProcessorTest.processor((messages, options) -> CompletableFuture
                .failedFuture(new IllegalStateException("provider unavailable")), 30000);
        var result = processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of())
                .toCompletableFuture().join();
        assertThat(ProcessorTest.details(result)).containsEntry("outcome", "DETERMINISTIC_COMPACTED");
        return context.getMessages().get(0).getContentAsString();
    }
}
