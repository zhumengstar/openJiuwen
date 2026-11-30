/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C-1 parity:workflow_parameters 按 start 节点 systemFields/userFields 派生
 * (oracle WorkspaceUtils.get_workflow_params)。
 *
 * @since 0.1.1
 */
class ContextManagerWorkflowParamsTest {
    @Test
    void derivesPropertiesFromStartNodeFields() {
        Map<String, Object> params = ContextManager.deriveWorkflowParameters(
                StartNodeIrFixtures.startNodeIr("card_no"));
        assertThat(params.get("name")).isEqualTo("查订单");
        assertThat(params.get("description"))
                .isEqualTo("查订单工作流" + WorkflowConstants.WORKFLOW_PROMPT);
        @SuppressWarnings("unchecked")
        Map<String, Object> parameters = (Map<String, Object>) params.get("parameters");
        assertThat(parameters.get("type")).isEqualTo("object");
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) parameters.get("properties");
        assertThat(properties).containsKeys("query", "card_no");
        @SuppressWarnings("unchecked")
        Map<String, Object> cardNo = (Map<String, Object>) properties.get("card_no");
        // transform_fields_to_dict: type 归一小写 + description/required 透传
        assertThat(cardNo.get("type")).isEqualTo("string");
        assertThat(cardNo.get("required")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> query = (Map<String, Object>) properties.get("query");
        // systemFields: raw type(不归一),description 透传
        assertThat(query.get("type")).isEqualTo("string");
        assertThat(query.get("description")).isEqualTo("user input");
    }

    @Test
    void derivesWithoutStartNodeYieldsEmptyProperties() {
        // Java 容忍(偏差登记于 javadoc):oracle 抛 WorkflowParseException;合成 IR/单测场景大量存在
        Map<String, Object> params = ContextManager.deriveWorkflowParameters(
                new LinkedHashMap<>(Map.of("workflowId", "wf-a", "workflowName", "a")));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>)
                ((Map<String, Object>) params.get("parameters")).get("properties");
        assertThat(properties).isEmpty();
    }

    @Test
    void contextCreationUsesDerivedParamsNotWholeIr() {
        WorkflowConfig wf = new WorkflowConfig();
        wf.setConfigName("a");
        wf.setWorkflowIr(StartNodeIrFixtures.startNodeIr("card_no"));
        ControllerConfig config = new ControllerConfig();
        config.getWorkflows().add(wf);
        ContextManager cm = new ContextManager(config);
        Map<String, Object> workflowParameters = cm.getWorkflowContextByNameAndType("查订单").orElseThrow()
                .getWorkflowParameters();
        assertThat(workflowParameters).containsKeys("name", "description", "parameters", "arguments");
        assertThat(workflowParameters).doesNotContainKey("components"); // 不再塞整份 IR
    }

    @Test
    void systemFieldsSkipSysIdAndKeepRawType() {
        Map<String, Object> sysField = new LinkedHashMap<>();
        sysField.put("id", "sys");
        sysField.put("type", "String");
        sysField.put("required", true);
        Map<String, Object> rawTyped = new LinkedHashMap<>();
        rawTyped.put("id", "channel");
        rawTyped.put("type", "String"); // systemFields 不归一(utils.py:448-457)
        rawTyped.put("required", true);
        Map<String, Object> sys = new LinkedHashMap<>();
        sys.put("inputs", List.of(sysField, rawTyped));
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("systemFields", sys);
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", "jiuwen.start");
        node.put("inputs", Map.of("systemFields", sys));
        node.put("configs", configs);
        Map<String, Object> params = ContextManager.deriveWorkflowParameters(
                new LinkedHashMap<>(Map.of("workflowId", "wf-1", "workflowName", "n",
                        "components", List.of(node))));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>)
                ((Map<String, Object>) params.get("parameters")).get("properties");
        assertThat(properties).containsOnlyKeys("channel");
        @SuppressWarnings("unchecked")
        Map<String, Object> channel = (Map<String, Object>) properties.get("channel");
        assertThat(channel.get("type")).isEqualTo("String");
        assertThat(channel.get("required")).isEqualTo(true);
    }

    @Test
    void objectFieldSchemaRecursesToProperties() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("id", "role");
        inner.put("type", "String");
        Map<String, Object> objectField = new LinkedHashMap<>();
        objectField.put("id", "actor");
        objectField.put("type", "object");
        objectField.put("schema", List.of(inner));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("inputs", List.of(objectField));
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("userFields", user);
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", "jiuwen.start");
        node.put("inputs", Map.of("userFields", user));
        node.put("configs", configs);
        Map<String, Object> params = ContextManager.deriveWorkflowParameters(
                new LinkedHashMap<>(Map.of("workflowId", "wf-1", "workflowName", "n",
                        "components", List.of(node))));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>)
                ((Map<String, Object>) params.get("parameters")).get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> actor = (Map<String, Object>) properties.get("actor");
        assertThat(actor.get("type")).isEqualTo("object");
        @SuppressWarnings("unchecked")
        Map<String, Object> actorProperties = (Map<String, Object>) actor.get("properties");
        assertThat(actorProperties).containsKey("role");
        assertThat(((Map<String, Object>) actorProperties.get("role")).get("type")).isEqualTo("string");
    }
}
