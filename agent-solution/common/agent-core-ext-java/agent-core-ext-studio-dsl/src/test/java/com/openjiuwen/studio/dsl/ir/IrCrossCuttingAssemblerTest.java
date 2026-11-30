/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for IR cross-cutting assemble (io log / stream / python config).
 *
 * @since 0.1.1
 */
class IrCrossCuttingAssemblerTest {
    @Test
    void assemblesIoLogStreamAndPythonFromIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "cc-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("configs", Map.of("ioLogLevel", "DEBUG", "stream", true));
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node(
                                "node_code",
                                "jiuwen.code",
                                Map.of(
                                        "language",
                                        "python",
                                        "code",
                                        "def main(args): return {}",
                                        "timeoutMs",
                                        5000,
                                        "ioLogLevel",
                                        "INFO")),
                        node("node_llm", "jiuwen.LLMComponent", Map.of("stream", true)),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true))));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_code"),
                        conn("node_code", "node_llm"),
                        conn("node_llm", "node_end")));

        IrCrossCuttingConfig cfg = IrCrossCuttingAssembler.fromIr(ir);
        assertThat(cfg.workflowId()).isEqualTo("cc-wf");
        assertThat(cfg.workflowIoLogLevel()).isEqualTo("DEBUG");
        assertThat(cfg.workflowStreamEnabled()).isTrue();
        assertThat(cfg.ioLogLevel("node_code")).isEqualTo("INFO");
        assertThat(cfg.ioLogLevel("node_llm")).isEqualTo("DEBUG");
        assertThat(cfg.isStreamEnabled("node_llm")).isTrue();
        assertThat(cfg.isStreamEnabled("node_end")).isTrue();
        assertThat(cfg.node("node_code").pythonConfig())
                .containsEntry("language", "python")
                .containsEntry("timeoutMs", 5000);
    }

    @Test
    void assembleResultDrivesEndStreamingAndStreamEdges() throws Exception {
        Map<String, Object> ir = minimalStreamIr();
        IrAssembleResult result =
                StudioIrSdk.loadResult(ir, IrAssembleContext.builder().workflowId("stream-wf").build());

        assertThat(result.crossCutting().isStreamEnabled("node_llm")).isTrue();
        assertThat(result.crossCutting().isStreamEnabled("node_end")).isTrue();
        assertThat(readStreamingFlag(result.workflow())).isTrue();
        assertThat(streamEdges(result.workflow()))
                .as("LLM stream=true → stream edge into end")
                .containsKey("node_llm");
        assertThat(streamEdges(result.workflow()).get("node_llm")).contains("node_end");
    }

    @Test
    void llmFixtureExposesEndIsStreamOutOnCrossCutting() throws Exception {
        String json;
        try (InputStream in = getClass().getResourceAsStream("/ir_fixtures/test_llm_flow_ir.json")) {
            assertThat(in).isNotNull();
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> ir = new ObjectMapper().readValue(json, Map.class);
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "test-key");
        IrAssembleResult result =
                StudioIrSdk.loadResult(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("test_llm_id")
                                .modelMapping(mapping)
                                .build());
        assertThat(result.crossCutting().isStreamEnabled("node_end")).isTrue();
        assertThat(result.crossCutting().node("node_end").streamEnabled()).isTrue();
        assertThat(readStreamingFlag(result.workflow())).isTrue();
        // Upstream LLM has no stream=true → no stream edge from llm
        assertThat(streamEdges(result.workflow())).doesNotContainKey("node_llm");
    }

    private static Map<String, Object> minimalStreamIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "stream-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node("node_llm", "jiuwen.LLMComponent", Map.of("stream", true)),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true))));
        ir.put(
                "connections",
                List.of(conn("node_start", "node_llm"), conn("node_llm", "node_end")));
        return ir;
    }

    private static Map<String, Object> node(String id, String type, Map<String, Object> configs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        Map<String, Object> cfg = configs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(configs);
        if ("jiuwen.end".equals(type)) {
            Object tpl = cfg.get("responseTemplate");
            if (tpl == null || String.valueOf(tpl).isEmpty()) {
                cfg.put("responseTemplate", "{{answer}}");
            }
        }
        n.put("configs", cfg);
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> conn(String src, String tgt) {
        return Map.of(
                "source", Map.of("componentId", src),
                "target", Map.of("componentId", tgt));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> streamEdges(Workflow workflow) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        return internal.getConfig().getSpec().getStreamEdges();
    }

    private static boolean readStreamingFlag(Workflow workflow) throws Exception {
        Field f = Workflow.class.getDeclaredField("isStreaming");
        f.setAccessible(true);
        return f.getBoolean(workflow);
    }
}
