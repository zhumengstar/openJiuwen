/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python wires composite nodes with
 * {@code inputs_schema = _convert_schema(node.get("inputs"))}.
 * Java must keep {@code userFields} (e.g. {@code last_user_input}).
 *
 * @since 0.1.2
 */
class IrSubWorkflowInputsSchemaParityTest {
    private static final String QUERY_REF =
            "${node_start.systemFields.query}";

    /**
     * Empty / missing inputs still expose child-start envelope keys.
     *
     * @throws Exception reflection failure
     */
    @Test
    void buildSchema_defaultsWhenInputsMissing() throws Exception {
        final Map<String, Object> node =
                Map.of("id", "node_sub", "type", "jiuwen.workflowComposite");
        final Map<String, Object> schema = invokeBuild(node);
        assertThat(schema)
                .containsEntry("query", "${query}")
                .containsEntry("sys", "${sys}")
                .containsEntry("global_variables", "${global_variables}");
    }

    /**
     * Keeps Studio {@code userFields.last_user_input} and nested query.
     *
     * @throws Exception reflection failure
     */
    @Test
    void buildSchema_keepsUserFieldsLastUserInput() throws Exception {
        final Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_1772589638126");
        node.put("type", "jiuwen.workflowComposite");
        final Map<String, Object> userFields = new LinkedHashMap<>();
        userFields.put("last_user_input", QUERY_REF);
        userFields.put(
                "processed_query",
                "${node_rag.userFields.result_string}");
        final Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("userFields", userFields);
        inputs.put("systemFields", Map.of("query", QUERY_REF));
        node.put("inputs", inputs);

        final Map<String, Object> schema = invokeBuild(node);
        assertThat(schema).containsEntry("query", QUERY_REF);
        assertThat(schema.get("userFields")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        final Map<String, Object> uf =
                (Map<String, Object>) schema.get("userFields");
        assertThat(uf)
                .containsEntry("last_user_input", QUERY_REF)
                .containsEntry(
                        "processed_query",
                        "${node_rag.userFields.result_string}");
        assertThat(schema.get("systemFields")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        final Map<String, Object> sf =
                (Map<String, Object>) schema.get("systemFields");
        assertThat(sf).containsEntry("query", QUERY_REF);
    }

    /**
     * Top-level inputs.query wins for the child {@code query} key.
     *
     * @throws Exception reflection failure
     */
    @Test
    void buildSchema_topLevelQueryPreferred() throws Exception {
        final Map<String, Object> node = new LinkedHashMap<>();
        node.put(
                "inputs",
                Map.of(
                        "query",
                        "${parent.query}",
                        "systemFields",
                        Map.of("query", QUERY_REF),
                        "userFields",
                        Map.of("last_user_input", QUERY_REF)));
        final Map<String, Object> schema = invokeBuild(node);
        assertThat(schema)
                .containsEntry("query", "${parent.query}")
                .containsKey("userFields");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeBuild(
            final Map<String, Object> node) throws Exception {
        final Method m =
                IrWorkflowAssembler.class.getDeclaredMethod(
                        "buildSubWorkflowInputsSchema", Map.class);
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(null, node);
    }
}
