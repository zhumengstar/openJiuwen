/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Minimal contract reproduction for the Studio IR start-input mapping observed by the A2A test.
 */
@Tag("contract")
@Tag("feat-031")
class StudioDslIrContractReproductionTest {
    @BeforeEach
    void installInMemoryConversationStore() {
        ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
    }

    @AfterEach
    void clearConversationStoreOverride() {
        ConversationValsStores.setDefault(null);
    }

    @Test
    @DisplayName("RT-031-04-13 diagnostic: direct Workflow invocation preserves query")
    void sameStudioIrPreservesTopLevelQueryWhenInvokedDirectly() throws Exception {
        String json;
        try (InputStream in = getClass().getResourceAsStream("/ir/sit-no-llm.json")) {
            assertThat(in).as("same Studio-exported IR used by the E2E fixture").isNotNull();
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Workflow workflow = StudioIrSdk.loadWorkflowJson(json);
        WorkflowSession session =
                new WorkflowSession("studio-dsl-contract", null, null, InMemoryState.create(), null);
        WorkflowOutput output = workflow.invoke(Map.of("query", "hello"), session, null);

        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        List<Object> resultFrames = readableResultFrames(output.getResult());
        assertThat(String.valueOf(resultFrames))
                .as("direct Workflow result from top-level query; actual frames=%s", resultFrames)
                .contains("hello");
    }

    private static List<Object> readableResultFrames(Object result) {
        List<Object> frames = new ArrayList<>();
        if (!(result instanceof Iterable<?> iterable)) {
            frames.add(result);
            return frames;
        }
        for (Object item : iterable) {
            if (item instanceof OutputSchema schema) {
                frames.add(Map.of(
                        "type", String.valueOf(schema.getType()),
                        "index", schema.getIndex(),
                        "payload", String.valueOf(schema.getPayload())));
            } else {
                frames.add(item);
            }
        }
        return frames;
    }
}
