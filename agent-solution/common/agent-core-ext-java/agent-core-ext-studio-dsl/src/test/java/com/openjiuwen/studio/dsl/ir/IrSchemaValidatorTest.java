/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for Studio IR schema validation — L1#27 oracle parity.
 *
 * @since 0.1.1
 */
class IrSchemaValidatorTest {
    @Test
    void acceptsValidMinimalIr() {
        IrSchemaValidator.validate(validIr());
    }

    @Test
    void rejectsMissingWorkflowVersion() {
        Map<String, Object> ir = validIr();
        ir.remove("workflowVersion");
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("IR_REQUIRED_FIELD");
                            assertThat(ex.getMessage()).contains("workflowVersion");
                        });
    }

    @Test
    void ignoresSchemaVersion_doesNotRequireIt() {
        Map<String, Object> ir = validIr();
        ir.remove("schemaVersion");
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
    }

    @Test
    void rejectsUnsupportedWorkflowVersion() {
        Map<String, Object> ir = validIr();
        ir.put("workflowVersion", "9.9.9");
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_VERSION_NOT_SUPPORTED"));
    }

    @Test
    void rejectsComponentsTypeMismatch() {
        Map<String, Object> ir = validIr();
        ir.put("components", "not-a-list");
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class, ex -> assertThat(ex.code()).isEqualTo("IR_TYPE_MISMATCH"));
    }

    @Test
    void rejectsUnknownComponentType() {
        Map<String, Object> ir = validIr();
        Object compsObj = ir.get("components");
        assertThat(compsObj).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> comps = (List<Map<String, Object>>) compsObj;
        comps.add(comp("x", "jiuwen.notARealType"));
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_COMPONENT_UNKNOWN"));
    }

    @Test
    void toleratesBrokenConnection_oracleIgnoresUnknownEndpoints() {
        Map<String, Object> ir = validIr();
        Object connsObj = ir.get("connections");
        assertThat(connsObj).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conns = (List<Map<String, Object>>) connsObj;
        conns.add(Map.of(
                "source", Map.of("componentId", "node_start"),
                "target", Map.of("componentId", "missing_node")));
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
    }

    @Test
    void toleratesMissingConnections_singleComponentDebug() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put("workflowVersion", "0.6.0");
        ir.put("components", List.of(comp("only", "jiuwen.message")));
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
    }

    @Test
    void toleratesNoStart_singleComponentDebug() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put("workflowVersion", "0.6.0");
        ir.put("components", List.of(comp("only", "jiuwen.message")));
        ir.put("connections", List.of());
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
    }

    @Test
    void toleratesDuplicateComponentId_laterWinsAtAssemble() {
        Map<String, Object> ir = validIr();
        Object compsObj = ir.get("components");
        assertThat(compsObj).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> comps = (List<Map<String, Object>>) compsObj;
        comps.add(comp("node_start", "jiuwen.start"));
        assertThatCode(() -> IrSchemaValidator.validate(ir)).doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingComponentId() {
        Map<String, Object> ir = validIr();
        Object compsObj = ir.get("components");
        assertThat(compsObj).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> comps = (List<Map<String, Object>>) compsObj;
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("type", "jiuwen.message");
        bad.put("configs", Map.of());
        comps.add(bad);
        assertThatThrownBy(() -> IrSchemaValidator.validate(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class, ex -> assertThat(ex.code()).isEqualTo("IR_REQUIRED_FIELD"));
    }

    private static Map<String, Object> validIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> comps = new ArrayList<>();
        comps.add(comp("node_start", "jiuwen.start"));
        comps.add(comp("node_end", "jiuwen.end"));
        ir.put("components", comps);
        List<Map<String, Object>> conns = new ArrayList<>();
        conns.add(Map.of(
                "source", Map.of("componentId", "node_start"),
                "target", Map.of("componentId", "node_end")));
        ir.put("connections", conns);
        return ir;
    }

    private static Map<String, Object> comp(String id, String type) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("configs", Map.of());
        return n;
    }
}
