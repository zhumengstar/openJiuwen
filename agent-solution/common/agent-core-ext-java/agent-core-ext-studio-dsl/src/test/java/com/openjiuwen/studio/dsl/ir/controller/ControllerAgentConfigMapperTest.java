/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationMethod;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ControllerAgentConfigMapper 单元测试（FEAT-031 §7）：元数据 / 计划字段投影、父级覆盖、
 * Workflow 槽位挂载、runtime 投影与输入 IR 不变性。
 *
 * @since 0.1.2
 */
class ControllerAgentConfigMapperTest {
    private static ControllerAgentConfigMapper mapper() {
        return new ControllerAgentConfigMapper();
    }

    /**
     * 测试用 glm-4 占位模型映射（#423 起声明模型须在装配期可解析，用例/fixture 声明的 glm-4 由它覆盖）。
     *
     * @return glm-4 的占位模型映射
     */
    private static IrModelMapping glmMapping() {
        return IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://test-endpoint", "test-key");
    }

    private static ControllerIrAssembleContext context() {
        return ControllerIrAssembleContext.builder()
                .modelMapping(glmMapping())
                .build();
    }

    // —— helper：读取 fixture + 装配测试上下文 ——

    private static Map<String, Object> readFixture(String name) throws java.io.IOException {
        try (var in = ControllerAgentConfigMapperTest.class.getClassLoader()
                .getResourceAsStream("controller_ir_fixtures/" + name)) {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(in, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        }
    }

    private static Map<String, Map<String, Object>> noModelWorkflowSource(String path) throws java.io.IOException {
        Map<String, Object> wf = readFixture("workflow_ir_no_model.json");
        return Map.of(path, wf);
    }

    private static ControllerIrAssembleContext contextWithSource(
            Map<String, Map<String, Object>> irByPath) {
        return ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(irByPath))
                .modelMapping(glmMapping())
                .build();
    }

    private static Map<String, Object> baseIr() {
        // M-6：maxIteration / sysPromptTemplate 为 oracle 必填项（types.py:197-220），最小合法 IR 亦须声明
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "root",
                "agentVersion", "0.6.0",
                "agentName", "根",
                "description", "根描述",
                "ir_path", "workflow/ir/root_1726123456789",
                "is_published", true,
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));
    }

    /**
     * 在 baseIr 基础上删除 configs 中指定键（M-6 必填项缺失用例）。
     *
     * @param keys 要从 configs 中删除的键
     * @return 删除指定键后的 IR
     */
    private static Map<String, Object> irWithout(String... keys) {
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = new java.util.HashMap<>((Map<String, Object>) ir.get("configs"));
        for (String key : keys) {
            configs.remove(key);
        }
        ir.put("configs", configs);
        return ir;
    }

    /**
     * 构造仅声明 configs.plugins 的最小 IR（其余字段取 baseIr；M-9 用例）。
     *
     * @param plugin 唯一的插件声明
     * @return 仅声明 configs.plugins 的 IR
     */
    private static Map<String, Object> agentIrWithPlugins(Map<String, Object> plugin) {
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = new java.util.HashMap<>((Map<String, Object>) baseIr().get("configs"));
        configs.put("plugins", List.of(plugin));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", configs);
        return ir;
    }

    // 取 workflow 槽位元素并断言类型（强转前 instanceof 守卫，失败即测试断言失败）
    private static WorkflowConfig workflowConfig(Object o) {
        if (!(o instanceof WorkflowConfig wc)) {
            throw new AssertionError("expected WorkflowConfig, actual: " + o);
        }
        return wc;
    }

    @Test
    void mapsMetadataAndPlanFields() {
        Map<String, Object> ir = baseIr();
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        Map<String, Object> withPlan = new java.util.HashMap<>(configs);
        withPlan.putAll(Map.of(
                "maxIteration", 30,
                "chatHistoryMaxTurn", 40,
                "specify_workflow_order", true,
                "modelConfig", Map.of("modelName", "glm-4", "modelType", "OpenAI",
                        "hyperParameters", Map.of("temperature", 0.1))));
        Map<String, Object> full = new java.util.HashMap<>(ir);
        full.put("configs", withPlan);
        full.put("inputs", List.of(Map.of("name", "orderId", "type", "string", "required", true)));
        withPlan.put("global_variables", List.of(Map.of("name", "gv", "type", "string", "default", "x")));

        AgentConfig config = mapper().map(full, ControllerAgentOverrides.none(), context());

        assertThat(config.getId()).isEqualTo("root");
        assertThat(config.getIrPath()).isEqualTo("workflow/ir/root_1726123456789");
        assertThat(config.isPublished()).isTrue();
        assertThat(config.getControllerConfig()).isNotNull();
        ControllerConfig cc = config.getControllerConfig();
        assertThat(cc.getPlanMode()).isEqualTo("Controller");
        assertThat(cc.getMaxIterations()).isEqualTo(30);
        assertThat(cc.getChatHistoryMaxTurn()).isEqualTo(40);
        assertThat(cc.isSpecifyWorkflowOrder()).isTrue();
        assertThat(cc.getModel()).isEqualTo(Map.of("modelName", "glm-4", "modelType", "OpenAI",
                "hyperParameters", Map.of("temperature", 0.1)));
        assertThat(cc.getMetadata().getId()).isEqualTo("root");
        assertThat(cc.getMetadata().getName()).isEqualTo("根");
        assertThat(cc.getMetadata().getDescription()).isEqualTo("根描述");
        assertThat(cc.getMetadata().getIrPath()).isEqualTo("workflow/ir/root_1726123456789");
        assertThat(cc.getMetadata().getMode()).isEqualTo("Controller");
        assertThat(cc.getInputVariables()).hasSize(1);
        assertThat(cc.getGlobalVariables()).hasSize(1);
        // runtime 投影自 Task 12 起恒非空（agentVersion 取自顶层 IR；本 IR 未声明其余字段）
        assertThat(config.getAgentRuntimeConfig()).isNotNull();
        assertThat(config.getAgentRuntimeConfig().agentVersion()).isEqualTo("0.6.0");
    }

    @Test
    void defaultsApplied() {
        // M-6：maxIteration / sysPromptTemplate 由 baseIr 显式声明（必填）；
        // chatHistoryMaxTurn / specify_workflow_order 仍按缺省语义回填
        AgentConfig config = mapper().map(baseIr(), ControllerAgentOverrides.none(), context());
        ControllerConfig cc = config.getControllerConfig();
        assertThat(cc.getMaxIterations()).isEqualTo(20);
        assertThat(cc.getChatHistoryMaxTurn()).isEqualTo(20);
        assertThat(cc.isSpecifyWorkflowOrder()).isFalse();
        assertThat(cc.getModel()).isNull();
        assertThat(config.isPublished()).isTrue();
    }

    @Test
    void missingMaxIterationFailsAssembly() {
        // M-6：oracle types.py:213-220 要求 maxIteration 必须为 0..100 整数，缺失即校验失败
        Map<String, Object> ir = irWithout("maxIteration");

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID);
                            assertThat(ex).hasMessageContaining("maxIteration");
                        });
    }

    @Test
    void missingSysPromptTemplateFailsAssembly() {
        // M-6：oracle types.py:197-204 要求 sysPromptTemplate 必须为 str（<=10000），缺失即校验失败
        Map<String, Object> ir = irWithout("sysPromptTemplate");

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID);
                            assertThat(ex).hasMessageContaining("sysPromptTemplate");
                        });
    }

    @Test
    void mapGeneratesTaskIdForAgentAndControllerConfig() {
        // M-2：oracle secrets.token_hex(24) parity——装配期每个 Agent 配置各生成 48 位 hex task_id
        AgentConfig agent = mapper().map(baseIr(), ControllerAgentOverrides.none(), context());
        assertThat(agent.getTaskId()).isNotBlank().hasSize(48).matches("[0-9a-f]{48}");
        assertThat(agent.getControllerConfig().getTaskId()).isEqualTo(agent.getTaskId());
        // 每次装配独立生成
        AgentConfig another = mapper().map(baseIr(), ControllerAgentOverrides.none(), context());
        assertThat(another.getTaskId()).isNotEqualTo(agent.getTaskId());
    }

    @Test
    void parentOverridesDescriptionAndIntentWithoutMutatingInput() {
        Map<String, Object> ir = baseIr();
        ControllerAgentConfigMapper m = mapper();
        AgentConfig overridden = m.map(ir, ControllerAgentOverrides.of("父级描述", "intent-1", "意图1", null), context());
        AgentConfig plain = m.map(ir, ControllerAgentOverrides.none(), context());

        assertThat(overridden.getControllerConfig().getMetadata().getDescription()).isEqualTo("父级描述");
        assertThat(overridden.getControllerConfig().getMetadata().getIntentName()).isEqualTo("intent-1");
        assertThat(overridden.getControllerConfig().getMetadata().getIntentDescription()).isEqualTo("意图1");
        // 输入 IR 未被修改（父级覆盖不回写）
        assertThat(ir.get("description")).isEqualTo("根描述");
        assertThat(ir.get("configs")).isInstanceOf(Map.class);
        // 无覆盖时用子 IR 默认
        assertThat(plain.getControllerConfig().getMetadata().getDescription()).isEqualTo("根描述");
    }

    @Test
    void blankDescriptionOverrideKeepsIrValue() {
        AgentConfig config = mapper().map(baseIr(),
                ControllerAgentOverrides.of("", null, null, null), context());
        assertThat(config.getControllerConfig().getMetadata().getDescription()).isEqualTo("根描述");
    }

    @Test
    void modeOverrideWritesChildMetadataModeOnly() {
        // oracle ir_converter.py:1266：父引用 mode 只覆盖 AgentMetadata.mode
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", Map.of("mode", "ReAct", "maxIteration", 20, "sysPromptTemplate", ""));

        AgentConfig config = mapper().map(ir,
                ControllerAgentOverrides.of(null, null, null, "Controller"), context());

        assertThat(config.getControllerConfig().getMetadata().getMode()).isEqualTo("Controller");
        // oracle utils.py get_task_model：plan_mode 恒取子 IR 自身 configs.mode，不受父引用覆盖
        assertThat(config.getControllerConfig().getPlanMode()).isEqualTo("ReAct");
        // 输入 IR 未被修改（mode 覆盖不回写）
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        assertThat(configs.get("mode")).isEqualTo("ReAct");
    }

    @Test
    void blankModeOverrideKeepsIrMode() {
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", Map.of("mode", "ReAct", "maxIteration", 20, "sysPromptTemplate", ""));

        AgentConfig config = mapper().map(ir,
                ControllerAgentOverrides.of(null, null, null, ""), context());

        assertThat(config.getControllerConfig().getMetadata().getMode()).isEqualTo("ReAct");
    }

    @Test
    void missingModelConfigYieldsNullModel() {
        // 裁决 #2：IR 未声明 modelConfig 不失败
        assertThat(mapper().map(baseIr(), ControllerAgentOverrides.none(), context())
                .getControllerConfig().getModel()).isNull();
    }

    @Test
    void declaredModelWithoutMappingFails() {
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> withModel = new java.util.HashMap<>(configs);
        withModel.put("modelConfig", Map.of("hyperParameters", Map.of()));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", withModel);

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_MODEL_MAPPING_MISSING));
    }

    @Test
    void declaredModelMissingMappingFails() {
        // issue #423：声明模型但 context.modelMapping() 中无该映射 → 装配期失败且定位 agentId / 模型名，
        // 不回退默认模型（与 Workflow 挂载校验同机制）
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> withModel = new java.util.HashMap<>(configs);
        withModel.put("modelConfig", Map.of("modelName", "missing-model"));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", withModel);
        ControllerIrAssembleContext emptyMapping = ControllerIrAssembleContext.builder().build();

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), emptyMapping))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(
                                    ControllerIrAssembleException.CONTROLLER_MODEL_MAPPING_MISSING);
                            assertThat(ex).hasMessageContaining("missing-model")
                                    .hasMessageContaining("root");
                        });
    }

    @Test
    void modelConfigSanitizedToWhitelist() {
        // issue #424：§6.3 modelConfig 白名单投影——apiKey / endpoint 等凭据不得进入 ControllerConfig.model
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> withModel = new java.util.HashMap<>(configs);
        withModel.put("modelConfig", Map.of(
                "modelName", "glm-4", "modelType", "OpenAI",
                "hyperParameters", Map.of("temperature", 0.1),
                "apiKey", "SENTRY", "endpoint", "SENTRY"));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", withModel);

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(), context());

        assertThat(config.getControllerConfig().getModel())
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsOnlyKeys("modelName", "modelType", "hyperParameters")
                .doesNotContainValue("SENTRY");
    }

    @Test
    void mapsIntentIdentificationAndGlobalIntents() {
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("intent_identification", Map.of("type", "WORKFLOW", "id", "ii-1"));
        full.put("global_intents", List.of(Map.of(
                "id", "gi-1", "name", "全局意图1", "description", "d",
                "handler_type", "Text", "handler", Map.of("text", "hi"),
                "action", "Continue")));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(), context());
        ControllerConfig cc = config.getControllerConfig();
        IntentIdentificationConfig ii = cc.getIntentIdentification();
        assertThat(ii.getMethod()).isEqualTo(IntentIdentificationMethod.WORKFLOW);
        assertThat(ii.getId()).isEqualTo("ii-1");
        // multi-layer 原始配置经 extraFields 保留（controller.config 无持有者）
        assertThat(config.getExtraFields()).containsKey("intent_identification");
        assertThat(cc.getGlobalIntents()).hasSize(1);
        GlobalIntentConfig gi = cc.getGlobalIntents().get(0);
        assertThat(gi.getName()).isEqualTo("全局意图1");
        assertThat(gi.getHandlerType()).isEqualTo(com.openjiuwen.studio.dsl.controller.common.HandlerType.TEXT);
        assertThat(gi.getActionAfterCompletion()).isEqualTo(
                com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType.CONTINUE);
    }

    @Test
    void unknownHandlerTypeFailsInsteadOfSilentTextDegrade() {
        // review S2：未知 handler_type 静默降级 TEXT 会悄悄改变调度语义，改为 fail-fast
        assertThatThrownBy(() -> mapWithGlobalIntentHandlerType("workflow"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void nonStringHandlerTypeFails() {
        assertThatThrownBy(() -> mapWithGlobalIntentHandlerType(5))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void missingHandlerTypeKeepsTextSemantics() {
        // oracle 语义保留：handler_type 缺失走 TEXT（parse_global_intents_from_ir 同）
        AgentConfig config = mapWithGlobalIntentHandlerType(null);

        assertThat(config.getControllerConfig().getGlobalIntents()).hasSize(1);
        assertThat(config.getControllerConfig().getGlobalIntents().get(0).getHandlerType())
                .isEqualTo(com.openjiuwen.studio.dsl.controller.common.HandlerType.TEXT);
    }

    private AgentConfig mapWithGlobalIntentHandlerType(Object handlerType) {
        Map<String, Object> intent = new java.util.HashMap<>();
        intent.put("id", "gi-1");
        intent.put("name", "n");
        intent.put("description", "d");
        if (handlerType != null) {
            intent.put("handler_type", handlerType);
        }
        intent.put("handler", Map.of("text", "hi"));
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("global_intents", List.of(intent));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);
        return mapper().map(ir, ControllerAgentOverrides.none(), context());
    }

    @Test
    void unknownIntentIdentificationTypeFails() {
        // review S2：intent_identification.type 未知值静默降级 DEFAULT 会悄悄改变意图识别方式
        assertThatThrownBy(() -> mapWithIntentIdentificationType("llm"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void missingIntentIdentificationTypeKeepsDefault() {
        // oracle 语义保留：type 缺失回退 DEFAULT（from_string("")）
        AgentConfig config = mapWithIntentIdentificationType(null);

        assertThat(config.getControllerConfig().getIntentIdentification().getMethod())
                .isEqualTo(IntentIdentificationMethod.DEFAULT);
    }

    @Test
    void multiLayerIntentConfigCarriedThrough() {
        // issue #434 / S23：enable_multi_layer_detection 与 multi_layer_id_cfg 保真保留
        // （L2 §5.3；oracle config.py:183-184），不再静默丢失
        Map<String, Object> multiCfg = Map.of("candidate_layer", "semantic");
        Map<String, Object> ii = Map.of(
                "type", "API", "id", "ii-2",
                "enable_multi_layer_detection", true,
                "multi_layer_id_cfg", multiCfg);
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("intent_identification", ii);
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(), context());
        IntentIdentificationConfig parsed = config.getControllerConfig().getIntentIdentification();
        assertThat(parsed.getMethod()).isEqualTo(IntentIdentificationMethod.API);
        assertThat(parsed.getId()).isEqualTo("ii-2");
        assertThat(parsed.isEnableMultiLayerDetection()).isTrue();
        assertThat(parsed.getMultiLayerIdCfg()).isEqualTo(multiCfg);
    }

    @Test
    void multiLayerIntentConfigDefaultsOff() {
        // 字段缺失：enableMultiLayerDetection 缺省 false、multiLayerIdCfg 为 null
        Map<String, Object> ii = Map.of("type", "WORKFLOW", "id", "ii-3");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("intent_identification", ii);
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(), context());
        IntentIdentificationConfig parsed = config.getControllerConfig().getIntentIdentification();
        assertThat(parsed.isEnableMultiLayerDetection()).isFalse();
        assertThat(parsed.getMultiLayerIdCfg()).isNull();
    }

    private AgentConfig mapWithIntentIdentificationType(Object type) {
        Map<String, Object> ii = new java.util.HashMap<>();
        if (type != null) {
            ii.put("type", type);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("intent_identification", ii);
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);
        return mapper().map(ir, ControllerAgentOverrides.none(), context());
    }

    // —— Workflow 槽位 ——

    @Test
    void mountsWorkflowsIntoSlots() throws java.io.IOException {
        Map<String, Object> ir = readFixture("controller_root_ir.json");
        Map<String, Map<String, Object>> source = new java.util.HashMap<>();
        source.put("workflow/ir/start_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/end_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/main_1726123456789", readFixture("workflow_ir_no_model.json"));

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source));
        ControllerConfig cc = config.getControllerConfig();

        assertThat(cc.getStartWorkflow()).isNotNull();
        assertThat(cc.getEndWorkflow()).isNotNull();
        assertThat(cc.getWorkflows()).hasSize(1);
        // 普通工作流缺省 action_after_completion 显式填充 Continue（§3.3）
        WorkflowConfig general = workflowConfig(cc.getWorkflows().get(0));
        assertThat(general.getActionAfterCompletion()).isEqualTo(ActionAfterCompletionType.CONTINUE);
        assertThat(general.getIntentName()).isEqualTo("intent-main");
        assertThat(general.getInputParameters()).containsEntry("k", "v");
        // 终止槽：fixture wf-end 的 action_after_completion 为 "Terminal"
        assertThat(workflowConfig(cc.getEndWorkflow()).getActionAfterCompletion()).isEqualTo(
                ActionAfterCompletionType.TERMINATE);
    }

    @Test
    void mountsIntentIdentificationWorkflowWithIdAsConfigName() throws java.io.IOException {
        Map<String, Object> ir = readFixture("controller_multi_agent_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        // 追加 IntentIdentification / Default 槽（§3.3：IntentIdentification 以该条 id 为 config_name）
        configs.put("workflows", List.of(
                Map.of("id", "wf-n", "name", "普通", "ir_path", "workflow/ir/normal_1726123456789",
                        "action_after_completion", "WaitUserInput"),
                Map.of("id", "wf-ii", "name", "意图识别", "ir_path", "workflow/ir/normal_1726123456789",
                        "workflow_type", "IntentIdentification"),
                Map.of("id", "wf-default", "name", "默认", "ir_path", "workflow/ir/global_1726123456789",
                        "workflow_type", "Default")));
        Map<String, Map<String, Object>> source = new java.util.HashMap<>();
        source.put("workflow/ir/normal_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/global_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/child-1_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/child-2_1726123456789", readFixture("workflow_ir_no_model.json"));

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source));
        ControllerConfig cc = config.getControllerConfig();

        assertThat(cc.getWorkflows()).hasSize(1);
        assertThat(workflowConfig(cc.getWorkflows().get(0)).getActionAfterCompletion()).isEqualTo(
                ActionAfterCompletionType.WAITING_USER_INPUT);
        // 槽位分类：IntentIdentification 槽（configName=该条 id）、Default 槽
        assertThat(cc.getIntentWorkflows()).hasSize(1);
        assertThat(workflowConfig(cc.getIntentWorkflows().get(0)).getConfigName()).isEqualTo("wf-ii");
        assertThat(cc.getDefaultWorkflow()).isNotNull();
        // global_intents 的 Workflow handler → globalWorkflows（configName=handler.name）
        assertThat(cc.getGlobalWorkflows()).hasSize(1);
        assertThat(workflowConfig(cc.getGlobalWorkflows().get(0)).getConfigName()).isEqualTo("global-wf");
    }

    @Test
    void duplicateStartWorkflowFails() throws java.io.IOException {
        Map<String, Object> ir = readFixture("controller_root_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        List<Map<String, Object>> workflows = new java.util.ArrayList<>();
        workflows.add(Map.of("id", "wf-start-2", "name", "start2", "ir_path", "workflow/ir/start_1726123456789",
                "workflow_type", "Start"));
        workflows.add(Map.of("id", "wf-start-1", "name", "start1", "ir_path", "workflow/ir/start_1726123456789",
                "workflow_type", "Start"));
        configs.put("workflows", workflows);
        Map<String, Map<String, Object>> source = noModelWorkflowSource("workflow/ir/start_1726123456789");

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source)))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void nonStringWorkflowTypeFailsInsteadOfSilentNormalSlot() throws java.io.IOException {
        // issue #435 / N41：workflow_type=42 非字符串 → CONTROLLER_IR_SCHEMA_INVALID，
        // 不得静默当作普通工作流挂载（L2 §4.2"存在时必须为字符串"）
        Map<String, Object> ir = readFixture("controller_root_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        configs.put("workflows", List.of(Map.of("id", "wf-n", "name", "普通",
                "ir_path", "workflow/ir/normal_1726123456789",
                "workflow_type", Integer.valueOf(42))));
        Map<String, Map<String, Object>> source = noModelWorkflowSource("workflow/ir/normal_1726123456789");

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source)))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));

        // 布尔同反例
        Map<String, Object> boolIr = readFixture("controller_root_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> boolConfigs = (Map<String, Object>) boolIr.get("configs");
        boolConfigs.put("workflows", List.of(Map.of("id", "wf-n", "name", "普通",
                "ir_path", "workflow/ir/normal_1726123456789",
                "workflow_type", Boolean.TRUE)));
        assertThatThrownBy(() -> mapper().map(boolIr, ControllerAgentOverrides.none(),
                contextWithSource(source)))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    @Test
    void unrecognizedStringWorkflowTypeStaysGeneralSlot() throws java.io.IOException {
        // L2 §6.2 回归保护：未识别的字符串值仍按普通工作流处理（不因 #435 收紧而失败）
        Map<String, Object> ir = readFixture("controller_root_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        configs.put("workflows", List.of(Map.of("id", "wf-n", "name", "未知类型",
                "ir_path", "workflow/ir/normal_1726123456789",
                "workflow_type", "Whatever")));
        Map<String, Map<String, Object>> source = noModelWorkflowSource("workflow/ir/normal_1726123456789");

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source));

        assertThat(config.getControllerConfig().getWorkflows()).hasSize(1);
        assertThat(config.getControllerConfig().getStartWorkflow()).isNull();
        assertThat(config.getControllerConfig().getEndWorkflow()).isNull();
        assertThat(config.getControllerConfig().getDefaultWorkflow()).isNull();
    }

    @Test
    void mountedWorkflowRequiresModelMapping() throws java.io.IOException {
        // §7 §3.3：挂载 Workflow 委托 §4 校验（含模型映射强校验）——与 oracle 执行期才失败为有意差异
        Map<String, Object> ir = readFixture("controller_root_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        // #423 起根 Agent 声明的模型同样装配期强校验：根模型改用测试映射中的名字，
        // workflow 的 glm-4 仍不在映射中 → 失败点保持在工作流挂载校验
        configs.put("modelConfig", Map.of("modelName", "root-model"));
        configs.put("workflows", List.of(Map.of("id", "wf-m", "name", "带模型", "ir_path",
                "workflow/ir/model_1726123456789")));
        Map<String, Map<String, Object>> source = Map.of("workflow/ir/model_1726123456789",
                readFixture("workflow_ir.json"));
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(source))
                .modelMapping(IrModelMapping.filledPlaceholders(
                        Set.of("root-model"), "http://test-endpoint", "test-key"))
                .build();

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo(
                                ControllerIrAssembleException.CONTROLLER_WORKFLOW_ASSEMBLE_FAILED));
    }

    @Test
    void mountsGlobalWorkflowsWithoutConfigsWorkflows() throws java.io.IOException {
        // review Important #1：globalWorkflows 挂载不依赖 configs.workflows 存在（§3.3）
        Map<String, Object> ir = readFixture("controller_multi_agent_ir.json");
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) ir.get("configs");
        configs.remove("workflows");
        Map<String, Map<String, Object>> source = new java.util.HashMap<>();
        source.put("workflow/ir/global_1726123456789", readFixture("workflow_ir_no_model.json"));

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source));
        ControllerConfig cc = config.getControllerConfig();

        assertThat(cc.getGlobalWorkflows()).hasSize(1);
        assertThat(workflowConfig(cc.getGlobalWorkflows().get(0)).getConfigName()).isEqualTo("global-wf");
        // workflows 未被设置（维持现状语义；字段默认为空列表）
        assertThat(cc.getWorkflows()).isEmpty();
    }

    @Test
    void workflowsWithoutIrSourceFailsWithReferenceMissing() {
        // §2.2：IR 含 Workflow 引用但未提供 irSource → CONTROLLER_IR_REFERENCE_MISSING（不 NPE）
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("workflows", List.of(Map.of("id", "wf-1", "ir_path", "ir/wf.json")));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    // —— runtime 投影 ——

    @Test
    void mapsRuntimeProjection() throws java.io.IOException {
        Map<String, Object> ir = readFixture("controller_multi_agent_ir.json");
        Map<String, Map<String, Object>> source = new java.util.HashMap<>();
        source.put("workflow/ir/normal_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/global_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/child-1_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/child-2_1726123456789", readFixture("workflow_ir_no_model.json"));

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(),
                contextWithSource(source));
        var runtime = config.getAgentRuntimeConfig();

        assertThat(runtime).isNotNull();
        assertThat(runtime.agentVersion()).isEqualTo("0.6.0");
        assertThat(runtime.systemPromptTemplate()).isEqualTo("你是多 Agent 控制器");
        assertThat(runtime.context()).isEqualTo(java.util.Map.of("enabled", true, "extra", 1));
        assertThat(runtime.memory()).isEqualTo(java.util.Map.of("store", "local", "extra", java.util.Map.of("k", "v")));
        assertThat(runtime.plugins()).hasSize(1);
        assertThat(runtime.mcps()).hasSize(1);
        assertThat(runtime.skillDir()).isEqualTo("/opt/skills");
        assertThat(runtime.skillInfos()).hasSize(1);
    }

    @Test
    void mapDoesNotMutateInputIr() throws java.io.IOException {
        Map<String, Object> ir = readFixture("controller_multi_agent_ir.json");
        Map<String, Object> before = new com.fasterxml.jackson.databind.ObjectMapper()
                .convertValue(ir, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        // fixture 的 workflow / global_intents 挂载需要可解析的引用路径（空 source 会先抛 REFERENCE_MISSING）
        Map<String, Map<String, Object>> source = new java.util.HashMap<>();
        source.put("workflow/ir/normal_1726123456789", readFixture("workflow_ir_no_model.json"));
        source.put("workflow/ir/global_1726123456789", readFixture("workflow_ir_no_model.json"));

        mapper().map(ir, ControllerAgentOverrides.none(), contextWithSource(source));

        assertThat(ir).isEqualTo(before);
    }

    @Test
    void rejectsOversizedSystemPrompt() {
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("sysPromptTemplate", "x".repeat(10001));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        assertThatThrownBy(() -> mapper().map(ir, ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID));
    }

    // —— M-9 插件/MCP name←id 兜底 ——

    @Test
    void pluginWithoutNameFallsBackToId() {
        // M-9：oracle 兜底链 name → id（ir_converter.py:1179 plugin_ir.get("name", plugin_ir.get("id", ...))）
        // #424 起 url 等敏感键在装配期清洗，这里以非敏感字段验证条目其余字段随注册项保留
        AgentConfig config = mapper().map(agentIrWithPlugins(Map.of("id", "p1", "description", "天气插件")),
                ControllerAgentOverrides.none(), context());

        assertThat(config.getAgentRuntimeConfig().plugins())
                .singleElement()
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("name", "p1")
                .containsEntry("description", "天气插件");
    }

    @Test
    void pluginMcpSensitiveKeysStripped() {
        // issue #424：§6.3 plugins/mcps 条目敏感键递归清洗，name/id 等注册字段保留；
        // 入参用不可变 Map.of，清洗若回写输入将直接抛异常
        @SuppressWarnings("unchecked")
        Map<String, Object> configs = (Map<String, Object>) baseIr().get("configs");
        Map<String, Object> full = new java.util.HashMap<>(configs);
        full.put("plugins", List.of(Map.of(
                "name", "weather", "id", "p1",
                "headers", Map.of("Authorization", "SENTRY"), "url", "SENTRY",
                // review r1：嵌套数组 List<List<Map>> 内的敏感键同样须递归剔除，tags 字段本身保留
                "tags", List.of(List.of(Map.of("apiKey", "SENTRY"))))));
        full.put("mcps", List.of(Map.of("name", "search", "token", "SENTRY")));
        Map<String, Object> ir = new java.util.HashMap<>(baseIr());
        ir.put("configs", full);

        AgentConfig config = mapper().map(ir, ControllerAgentOverrides.none(), context());
        var runtime = config.getAgentRuntimeConfig();

        assertThat(runtime.plugins())
                .singleElement()
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("name", "weather")
                .containsEntry("id", "p1")
                .doesNotContainKeys("headers", "url")
                .containsKey("tags")
                .doesNotContainValue("SENTRY");
        // doesNotContainValue 只查一层值；嵌套结构须深扫（tags 清洗后应为 [[{}]]）
        assertThat(String.valueOf(runtime.plugins().get(0))).doesNotContain("SENTRY");
        assertThat(runtime.mcps())
                .singleElement()
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("name", "search")
                .doesNotContainKey("token")
                .doesNotContainValue("SENTRY");
    }

    @Test
    void pluginWithoutNameAndIdStillFailsFast() {
        // M-9：name/id 双缺仍 fail-fast（已登记语义；兜底不扩展到 oracle 的 index_N 兜底）
        assertThatThrownBy(() -> mapper().map(agentIrWithPlugins(Map.of("url", "http://x")),
                ControllerAgentOverrides.none(), context()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(
                            ControllerIrAssembleException.CONTROLLER_PLUGIN_ASSEMBLE_FAILED);
                    // 外层消息列 id/name/agentId；「name/id」提示在 cause（IllegalArgumentException）上
                    assertThat(ex.getCause()).hasMessageContaining("name/id");
                });
    }
}
