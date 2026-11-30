/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.studio.dsl.testsupport.StubModelContext;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Python extension {@code SubWorkflow._build_invoke_params} history parity: every
 * sub-workflow boundary appends its query to the SHARED model context as a user message
 * (the source of the duplicated current input seen in Studio LLM prompt corpora).
 *
 * @since 0.1.3
 */
class LazySubWorkflowHistoryContextTest {
    private static List<String> contents(ModelContext context) {
        return context.getMessages().stream().map(BaseMessage::getContentAsString).toList();
    }

    @Test
    void appendsChildQueryToSharedContext() {
        ModelContext context = new StubModelContext(new UserMessage("上一轮提问"));

        Optional<ModelContext> child = LazySubWorkflowComponent.childHistoryContext(
                context, Map.of("inputs", Map.of("query", "本轮提问")), null);

        assertThat(child).containsSame(context);
        assertThat(contents(context)).containsExactly("上一轮提问", "本轮提问");
    }

    @Test
    void nestedBoundariesAccumulateQueries() {
        ModelContext context = new StubModelContext(new UserMessage("根查询"));

        LazySubWorkflowComponent.childHistoryContext(
                context, Map.of("inputs", Map.of("query", "一级查询")), null);
        LazySubWorkflowComponent.childHistoryContext(
                context, Map.of("inputs", Map.of("query", "二级查询")), null);

        assertThat(contents(context)).containsExactly("根查询", "一级查询", "二级查询");
    }

    @Test
    void blankQueryDoesNotAppend() {
        ModelContext context = new StubModelContext(new UserMessage("上一轮提问"));

        LazySubWorkflowComponent.childHistoryContext(context, Map.of("inputs", Map.of()), null);

        assertThat(contents(context)).containsExactly("上一轮提问");
    }

    @Test
    void nullContextStaysEmpty() {
        assertThat(LazySubWorkflowComponent.childHistoryContext(null, Map.of(), null)).isEmpty();
    }

    @Test
    void resumedParentUsesInteractiveInputInsteadOfStaleStartQuery() {
        ModelContext context = new StubModelContext(new UserMessage("上一轮提问"));
        com.openjiuwen.core.session.NodeSessionApi session =
                org.mockito.Mockito.mock(com.openjiuwen.core.session.NodeSessionApi.class);
        org.mockito.Mockito.when(session.getState("__interactive_input__"))
                .thenReturn(new com.openjiuwen.core.session.interaction.InteractiveInput("用户回复"));

        LazySubWorkflowComponent.childHistoryContext(
                context, Map.of("inputs", Map.of("query", "上一轮提问")), session);

        assertThat(contents(context)).containsExactly("上一轮提问", "用户回复");
    }
}
