/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowqa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrComponentFactory;
import com.openjiuwen.studio.dsl.ir.IrNodeDeclarations;
import com.openjiuwen.studio.dsl.nodes.FlowQaNode;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parity tests vs Python {@code flow_qa.py}.
 *
 * @since 2026-08-26
 */

class FlowQaParityTest {
@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    @Nested
    class Strategy {
        @Test
        void index_picksOption() {
            FlowQaEngine engine = FlowQaEngine.fromConfigs(
                    "q",
                    Map.of(
                            "needReply",
                            false,
                            "qaStrategy",
                            "index",
                            "options",
                            List.of("A", "B", "C"),
                            "index_key",
                            "index"));
            Map<String, Object> out = engine.invoke(Map.of("userFields", Map.of("index", 1)),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(uf(out)).containsEntry("response", "B");
        }

        @Test
        void unsupportedStrategyFails() {
            FlowQaEngine engine =
                    FlowQaEngine.fromConfigs("q",
                            Map.of("needReply", false, "qaStrategy", "round", "options", List.of("A")));
            assertThatThrownBy(() -> engine.invoke(Map.of("userFields", Map.of()),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("Unsupported QA strategy");
        }

        @Test
        void missingPlaceholderKeyFails() {
            FlowQaEngine engine = FlowQaEngine.fromConfigs(
                    "q", Map.of("needReply", false, "qaStrategy", "index", "options", List.of("hi {{name}}")));
            assertThatThrownBy(() -> engine.invoke(Map.of("userFields", Map.of("index", 0)),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("QA parameter key not found: name");
        }

        @Test
        void placeholderRenders() {
            FlowQaEngine engine = FlowQaEngine.fromConfigs(
                    "q",
                    Map.of(
                            "needReply",
                            false,
                            "qaStrategy",
                            "index",
                            "options",
                            List.of("hi {{name}}"),
                            "index_key",
                            "index"));
            assertThat(uf(engine.invoke(Map.of("userFields", Map.of("index", 0, "name", "Kayla")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("response", "hi Kayla");
        }

        /**
         * M14 / Python {@code int(inputs.get(index_key, 0))}: an unparsable index fails the node
         * instead of silently picking the first option.
         */
        @Test
        void nonNumericIndexFails() {
            FlowQaEngine engine = indexEngine();
            assertThatThrownBy(() -> engine.invoke(Map.of("userFields", Map.of("index", "abc")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("invalid literal for int() with base 10: 'abc'");
        }

        /**
         * M14 / Python {@code int(None)} raises TypeError — an explicit null is not the same as an
         * absent key, which defaults to 0.
         */
        @Test
        void explicitNullIndexFails() {
            FlowQaEngine engine = indexEngine();
            Map<String, Object> userFields = new HashMap<>();
            userFields.put("index", null);
            assertThatThrownBy(() -> engine.invoke(Map.of("userFields", userFields),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class);
        }

        /**
         * M14 / Python negative indexing counts from the tail ({@code options[-1]} is the last one).
         */
        @Test
        void negativeIndexCountsFromTail() {
            assertThat(uf(indexEngine().invoke(Map.of("userFields", Map.of("index", -1)),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("response", "C");
        }

        /**
         * M14 / Python {@code inputs.get(index_key, 0)} — an absent key is index 0.
         */
        @Test
        void missingIndexKeyDefaultsToZero() {
            assertThat(uf(indexEngine().invoke(Map.of("userFields", Map.of()),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("response", "A");
        }

        @Test
        void indexZeroPicksFirstOption() {
            assertThat(uf(indexEngine().invoke(Map.of("userFields", Map.of("index", 0)),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("response", "A");
        }

        private static FlowQaEngine indexEngine() {
            return FlowQaEngine.fromConfigs(
                    "q",
                    Map.of(
                            "needReply",
                            false,
                            "qaStrategy",
                            "index",
                            "options",
                            List.of("A", "B", "C"),
                            "index_key",
                            "index"));
        }
    }

    /**
     * M30 / Python {@code flow_qa._write_interaction_stream}: {@code should_interrupt} is hard-coded
     * {@code True} for both frames; {@code need_reply} carries the caller's flag.
     */
    @Nested
    class Stream {
        @Test
        void shouldInterruptIsTrueEvenWithoutNeedReply() {
            FlowQaEngine engine = FlowQaEngine.fromConfigs(
                    "q",
                    Map.of(
                            "needReply",
                            false,
                            "qaStrategy",
                            "index",
                            "options",
                            List.of("A", "B", "C"),
                            "index_key",
                            "index"));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> written = new ArrayList<>();
            doAnswer(inv -> {
                        written.add(inv.getArgument(0));
                        return null;
                    })
                    .when(session)
                    .writeCustomStream(any());

            assertThat(uf(engine.invoke(Map.of("userFields", Map.of("index", 1)), session, null)))
                    .containsEntry("response", "B");

            assertThat(written).hasSize(2);
            for (Map<String, Object> frame : written) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = (Map<String, Object>) frame.get("data");
                assertThat(data).containsEntry("should_interrupt", true).containsEntry("need_reply", false);
            }
        }
    }

    @Nested
    class StructSchema {
        @Test
        void normalizeFillsMissingObjectFields() {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put(
                    "properties",
                    Map.of(
                            "amount",
                            Map.of("default", ""),
                            "currency",
                            Map.of("default", "CNY")));
            @SuppressWarnings("unchecked")
            Map<String, Object> normalized = (Map<String, Object>)
                    StructInputSchemas.normalizeWithSchema(Map.of("amount", "10"), schema);
            assertThat(normalized).containsEntry("amount", "10").containsEntry("currency", "CNY");
            // schema order: amount then currency (LinkedHashMap from Map.of may not preserve — check keys)
            assertThat(normalized.keySet()).containsExactlyInAnyOrder("amount", "currency");
        }

        @Test
        void structMessageUsesNormalizedInputs() {
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("needReply", false);
            conf.put("qaStrategy", "index");
            conf.put("options", List.of("ask"));
            conf.put("isStructMessage", true);
            conf.put("struct_output_template", "amt={{confirmData}}");
            conf.put(
                    "struct_input_schemas",
                    Map.of(
                            "confirmData",
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("amount", Map.of("default", ""), "unit", Map.of("default", "yuan")))));
            FlowQaEngine engine = FlowQaEngine.fromConfigs("q", conf);
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> ufIn = new LinkedHashMap<>();
            ufIn.put("index", 0);
            ufIn.put("confirmData", Map.of("amount", "9"));
            Map<String, Object> out = engine.invoke(Map.of("userFields", ufIn), session, null);
            assertThat(uf(out)).containsEntry("response", "ask");
        }
    }

    @Nested
    class Handler {
        @Test
        void needReply_hangsThenResumes() {
            ComponentExecutable exec = FlowQaNode.fromConfigs("q",
                    Map.of("needReply", true, "options", List.of("hello"),
                    "qaStrategy", "index"));
            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getState(any())).thenReturn(null);
            assertThat(uf(exec.invoke(Map.of("userFields", Map.of()), session, null)))
                    .containsEntry("hangState", "INPUT_REQUIRED")
                    .containsEntry("response", "hello");

            when(session.getState(any()))
                    .thenReturn(Map.of("status", "user_interact", "question", "hello", "inputs", Map.of()));
            assertThat(uf(exec.invoke(Map.of("userFields", Map.of("userReply", "yes")), session, null)))
                    .containsEntry("response", "yes");
        }

        /**
         * Studio Python clears INTERACTIVE_INPUT then interact(); Java must not treat a leftover
         * userLatestInput (e.g. this turn's query after loop re-entry) as the QA reply.
         */
        @Test
        void needReply_startIgnoresStaleUserLatestInput() {
            ComponentExecutable exec = FlowQaNode.fromConfigs(
                    "q",
                    Map.of("needReply", true, "options", List.of("ask-menu"), "qaStrategy", "index"));
            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getState(any())).thenReturn(null);
            when(session.userLatestInput(any())).thenReturn("stale-round2-query");
            when(session.interact(any())).thenReturn(null);

            assertThat(uf(exec.invoke(Map.of("userFields", Map.of()), session, null)))
                    .containsEntry("hangState", "INPUT_REQUIRED")
                    .containsEntry("response", "ask-menu")
                    .doesNotContainEntry("response", "stale-round2-query");

            org.mockito.Mockito.verify(session, org.mockito.Mockito.never()).userLatestInput(any());
            org.mockito.Mockito.verify(session, org.mockito.Mockito.atLeastOnce()).interact(any());
        }

        @Test
        void alias_flowQa() {
            ComponentExecutable exec = FlowQaNode.fromConfigs("q", Map.of("needReply", false, "qaStrategy", "index",
                    "options", List.of("X")));
            assertThat(uf(exec.invoke(Map.of("userFields", Map.of("index", 0)),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("response", "X");
        }
    }

    /**
     * M29 / Python {@code ir_converter._create_component} + {@code flow_qa.build_struct_input_schemas}:
     * node-level {@code inputs} + {@code configs.userFields.inputs} + explicit
     * {@code struct_input_schemas} merge into the QA render schemas.
     */
    @Nested
    class NodeLevelStructInputs {
        /**
         * Narrow an assembled component to {@link FlowQaNode}, failing the test on a type mismatch.
         *
         * @param component assembled component
         * @return the QA node
         */
        private FlowQaNode qaNode(WorkflowComponent component) {
            if (component instanceof FlowQaNode qa) {
                return qa;
            }
            throw new AssertionError("expected FlowQaNode but was " + component.getClass().getName());
        }

        @Test
        void nodeLevelInputsFeedStructInputSchemas() {
            // Only the node-level declaration carries confirmData — configs.userFields.inputs is absent.
            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa1",
                    "EI.qa",
                    Map.of("needReply", false, "options", List.of("ask")),
                    new IrNodeDeclarations("问答", List.of(confirmDataField()), null),
                    IrAssembleContext.builder().workflowId("wf").build()));

            Map<String, Object> schemas = node.engine().config().structInputSchemas();
            assertThat(schemas).containsKey("confirmData");

            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("confirmData", Map.of("amount", "9"));
            @SuppressWarnings("unchecked")
            Map<String, Object> normalized = (Map<String, Object>)
                    StructInputSchemas.normalizeStructInputs(incoming, schemas);
            @SuppressWarnings("unchecked")
            Map<String, Object> confirm = (Map<String, Object>) normalized.get("confirmData");
            assertThat(confirm).containsEntry("amount", "9").containsEntry("currency", "CNY");
        }

        @Test
        void configsUserFieldsInputsRemainASource() {
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("needReply", false);
            configs.put("options", List.of("ask"));
            configs.put("userFields", Map.of("inputs", List.of(confirmDataField())));

            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa2",
                    "EI.qa",
                    configs,
                    IrNodeDeclarations.none(),
                    IrAssembleContext.builder().workflowId("wf").build()));

            assertThat(node.engine().config().structInputSchemas()).containsKey("confirmData");
        }

        @Test
        void explicitSchemasWinOverDeclaredSources() {
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("needReply", false);
            configs.put("options", List.of("ask"));
            configs.put(
                    "struct_input_schemas",
                    Map.of(
                            "confirmData",
                            Map.of("type", "object", "properties", Map.of("amount", Map.of("default", "EXPLICIT"))),
                            "explicitOnly",
                            Map.of("type", "object", "properties", Map.of("k", Map.of("default", "v")))));
            configs.put("userFields", Map.of("inputs", List.of(otherObjectField())));

            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa3",
                    "EI.qa",
                    configs,
                    new IrNodeDeclarations("问答", List.of(confirmDataField(), nodeOnlyObjectField()), null),
                    IrAssembleContext.builder().workflowId("wf").build()));

            Map<String, Object> schemas = node.engine().config().structInputSchemas();
            // node-level + configs.userFields.inputs + explicit are all present...
            assertThat(schemas).containsKeys("confirmData", "otherData", "nodeOnlyData", "explicitOnly");
            // ...and the explicit declaration wins for the key it repeats.
            assertThat(schemas.get("confirmData")).isEqualTo(
                    Map.of("type", "object", "properties", Map.of("amount", Map.of("default", "EXPLICIT"))));
        }

        @Test
        void scalarNodeLevelInputsAreIgnored() {
            // Python _has_struct_schema: plain string fields carry no struct schema.
            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa4",
                    "EI.qa",
                    Map.of("needReply", false, "options", List.of("ask")),
                    new IrNodeDeclarations(
                            "问答", List.of(Map.of("id", "user_input", "type", "string")), null),
                    IrAssembleContext.builder().workflowId("wf").build()));

            assertThat(node.engine().config().structInputSchemas()).doesNotContainKey("user_input");
        }

        @Test
        void bareArrayInputsAreIgnored() {
            // Python _array_item_schema returns None without items/schema → _has_struct_schema False.
            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa5",
                    "EI.qa",
                    Map.of("needReply", false, "options", List.of("ask")),
                    new IrNodeDeclarations("问答", List.of(Map.of("id", "tags", "type", "array")), null),
                    IrAssembleContext.builder().workflowId("wf").build()));

            assertThat(node.engine().config().structInputSchemas()).doesNotContainKey("tags");
        }

        @Test
        void arrayInputsWithItemSchemaAreKept() {
            FlowQaNode node = qaNode(IrComponentFactory.createSimple(
                    "qa6",
                    "EI.qa",
                    Map.of("needReply", false, "options", List.of("ask")),
                    new IrNodeDeclarations(
                            "问答",
                            List.of(Map.of(
                                    "id",
                                    "items",
                                    "type",
                                    "array",
                                    "schema",
                                    Map.of("id", "amount", "type", "string", "value", Map.of("default", "")))),
                            null),
                    IrAssembleContext.builder().workflowId("wf").build()));

            assertThat(node.engine().config().structInputSchemas()).containsKey("items");
        }

        /**
         * Studio DSL object field: {@code schema} list children carry the nested field defs.
         *
         * @return field definition
         */
        private static Map<String, Object> confirmDataField() {
            return Map.of(
                    "id",
                    "confirmData",
                    "type",
                    "object",
                    "schema",
                    List.of(
                            Map.of("id", "amount", "type", "string", "value", Map.of("default", "")),
                            Map.of("id", "currency", "type", "string", "value", Map.of("default", "CNY"))));
        }

        /**
         * Second object field used to prove the configs source is still merged.
         *
         * @return field definition
         */
        private static Map<String, Object> otherObjectField() {
            return Map.of(
                    "id",
                    "otherData",
                    "type",
                    "object",
                    "schema",
                    List.of(Map.of("id", "note", "type", "string", "value", Map.of("default", ""))));
        }

        /**
         * Node-level-only object field — absent from configs and from explicit schemas.
         *
         * @return field definition
         */
        private static Map<String, Object> nodeOnlyObjectField() {
            return Map.of(
                    "id",
                    "nodeOnlyData",
                    "type",
                    "object",
                    "schema",
                    List.of(Map.of("id", "flag", "type", "string", "value", Map.of("default", ""))));
        }
    }
}
