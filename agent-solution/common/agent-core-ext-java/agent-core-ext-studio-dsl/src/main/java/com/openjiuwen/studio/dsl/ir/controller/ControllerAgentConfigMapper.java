/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationMethod;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleException;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.ControllerAgentRuntimeConfig;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Agent IR → AgentConfig 配置投影（§7 §4.5 / §5.3）。
 * 保证输入 IR 不被修改；父级覆盖只写入新建 Java 对象。
 * Task 10 覆盖基础字段；Task 11 完成 Workflow 挂载（槽位分类 + 挂载校验）；Task 12 完成 runtime 投影（§5.2 / §5.3）。
 * 输入不变性：map() 全流程不改 agentIr（深拷贝在 loader；mapper 只读）。
 * §6.3 敏感信息：modelConfig 白名单投影（仅 modelName / modelType / type / hyperParameters），
 * plugins / mcps 条目敏感键递归清洗，endpoint / apiKey / token / header 值不进入装配结果。
 *
 * @since 0.1.2
 */
public final class ControllerAgentConfigMapper {
    /**
     * 插件 / MCP 条目敏感键黑名单（§6.3；键名归一后匹配，尽力而为，不覆盖 X-Auth-Header 类复合名）。
     */
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "authorization", "auth", "token", "api_token", "access_token", "apikey", "api_key",
            "secret", "password", "credential", "credentials", "endpoint", "url", "base_url",
            "baseurl", "headers", "header", "cookies", "cookie");

    /**
     * 工作流挂载声明 schema 校验（#435：挂载路径必经 {@code validateWorkflowMount}，
     * workflow_type 非字符串等不得静默落入 Normal 槽）。无状态，可共享。
     */
    private final ControllerIrSchemaValidator validator = new ControllerIrSchemaValidator();

    /**
     * 投影单个 Agent IR 为 AgentConfig：基础字段、Workflow 槽位与 runtime 配置；
     * 父级覆盖只写入新建对象，输入 IR 不被修改。
     *
     * @param agentIr Agent IR 映射（只读）
     * @param overrides 父级覆盖（描述 / 意图名 / 意图描述 / mode）
     * @param context 装配上下文（irSource 解析 Workflow 引用，modelMapping 供校验）
     * @return 投影后的 AgentConfig（含 controllerConfig 与 agentRuntimeConfig）
     * @throws ControllerIrAssembleException IR schema 非法、引用缺失或 Workflow 装配失败
     */
    public AgentConfig map(Map<String, Object> agentIr, ControllerAgentOverrides overrides,
                           ControllerIrAssembleContext context) {
        String agentId = asStringOrNull(agentIr.get("agentId")).orElse(null);
        Map<String, Object> configs = asMap(agentIr.get("configs"), agentId);

        AgentMetadata metadata = buildMetadata(agentIr, overrides);

        ControllerConfig cc = new ControllerConfig();
        String taskId = newTaskId();
        cc.setTaskId(taskId);
        cc.setPlanMode(asStringOrNull(configs.get("mode")).orElse(null));
        // Python ir_converter.py:1208 — ControllerConfig.user_prompt = sysPromptTemplate.
        // The L2 (agent/workflow selection) prompt embeds this text verbatim.
        cc.setUserPrompt(parseSystemPrompt(configs, agentId));
        cc.setMaxIterations(parseMaxIteration(configs, agentId));
        cc.setChatHistoryMaxTurn(parseChatHistoryMaxTurn(configs, agentId));
        cc.setSpecifyWorkflowOrder(parseSpecifyWorkflowOrder(configs, agentId));
        cc.setMetadata(metadata);
        cc.setModel(resolveModel(configs, agentId, context).orElse(null));
        cc.setInputVariables(parseInputs(agentIr, agentId));
        cc.setGlobalVariables(parseGlobalVariables(configs, agentId));
        cc.setIntentIdentification(parseIntentIdentification(configs, agentId).orElse(null));
        cc.setGlobalIntents(parseGlobalIntents(configs, agentId));
        mountWorkflows(configs, cc, agentId, context);
        cc.setChildIrLoader(childIrLoader(context));

        AgentConfig.Builder builder = AgentConfig.builder()
                .id(agentId)
                .taskId(taskId)
                .irPath(metadata.getIrPath())
                .published(Boolean.TRUE.equals(agentIr.get("is_published")))
                .controllerConfig(cc);
        Object intentIdentification = configs.get("intent_identification");
        if (intentIdentification != null) {
            builder.extraFields(Map.of("intent_identification", intentIdentification));
        }
        ControllerAgentRuntimeConfig runtime = buildRuntimeConfig(agentIr, configs, agentId);
        return builder.agentRuntimeConfig(runtime).build();
    }

    // —— 元数据解析 ——

    /**
     * 构造 AgentMetadata（父级覆盖优先；不回写输入）。装配器递归时也用它生成父元数据（oracle 语义）。
     * mode 覆盖仅落 {@code AgentMetadata.mode}（oracle {@code ir_converter.py} 递归装配后
     * {@code child_config.metadata.mode = child.get("mode", ...)}）；{@code planMode} 不受覆盖影响。
     *
     * @param agentIr Agent IR 映射（只读）
     * @param overrides 父级覆盖（描述 / 意图名 / 意图描述 / mode）
     * @return 投影后的 AgentMetadata
     */
    static AgentMetadata buildMetadata(Map<String, Object> agentIr, ControllerAgentOverrides overrides) {
        AgentMetadata metadata = new AgentMetadata();
        String agentId = asStringOrNull(agentIr.get("agentId")).orElse(null);
        metadata.setId(agentId);
        metadata.setName(asStringOrNull(agentIr.get("agentName")).orElse(null));
        metadata.setDescription(resolveDescription(agentIr, overrides));
        metadata.setIntentName(resolveIntentName(agentIr, overrides));
        metadata.setIntentDescription(resolveIntentDescription(agentIr, overrides));
        metadata.setIrPath(asStringOrNull(agentIr.get("ir_path")).orElse(null));
        Map<String, Object> configs = asMap(agentIr.get("configs"), agentId);
        metadata.setMode(resolveMode(configs, overrides));
        return metadata;
    }

    private static String resolveDescription(Map<String, Object> agentIr, ControllerAgentOverrides overrides) {
        if (overrides.description() != null && !overrides.description().isBlank()) {
            return overrides.description();
        }
        return asStringOrNull(agentIr.get("description")).orElse(null);
    }

    private static String resolveIntentName(Map<String, Object> agentIr, ControllerAgentOverrides overrides) {
        if (overrides.intentName() != null && !overrides.intentName().isBlank()) {
            return overrides.intentName();
        }
        return asStringOrNull(agentIr.get("intent_name")).orElse(null);
    }

    private static String resolveIntentDescription(Map<String, Object> agentIr, ControllerAgentOverrides overrides) {
        if (overrides.intentDescription() != null && !overrides.intentDescription().isBlank()) {
            return overrides.intentDescription();
        }
        return asStringOrNull(agentIr.get("intent_description")).orElse(null);
    }

    private static String resolveMode(Map<String, Object> configs, ControllerAgentOverrides overrides) {
        if (overrides.mode() != null && !overrides.mode().isBlank()) {
            return overrides.mode();
        }
        return asStringOrNull(configs.get("mode")).orElse(null);
    }

    // —— 计划配置 ——

    // M-6：oracle types.py:213-220 要求 maxIteration 必须存在且为 0..100 整数，缺失即校验失败
    private static int parseMaxIteration(Map<String, Object> configs, String agentId) {
        Object v = configs.get("maxIteration");
        if (v == null) {
            throw schemaInvalid("configs.maxIteration 必填且为 0..100 整数，实际: 缺失 @ agentId=" + agentId);
        }
        if (!(v instanceof Integer i) || i < 0 || i > 100) {
            throw schemaInvalid("configs.maxIteration 必须为 0..100 的整数，实际: " + v + " @ agentId=" + agentId);
        }
        return i;
    }

    private static int parseChatHistoryMaxTurn(Map<String, Object> configs, String agentId) {
        Object v = configs.get("chatHistoryMaxTurn");
        if (v == null) {
            return 20;
        }
        if (!(v instanceof Integer i) || i < 0) {
            throw schemaInvalid("configs.chatHistoryMaxTurn 必须为非负整数，实际: " + v + " @ agentId=" + agentId);
        }
        return i;
    }

    private static boolean parseSpecifyWorkflowOrder(Map<String, Object> configs, String agentId) {
        Object v = configs.get("specify_workflow_order");
        if (v == null) {
            return false;
        }
        if (!(v instanceof Boolean b)) {
            throw schemaInvalid("configs.specify_workflow_order 必须为布尔，实际: " + v + " @ agentId=" + agentId);
        }
        return b;
    }

    private static ControllerIrAssembleException schemaInvalid(String message) {
        return ControllerIrAssembleException.of(
                ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID, message);
    }

    // —— 模型（裁决 #2） ——

    /**
     * modelConfig 结构校验（对象 + 非空 modelName）后按 {@code context.modelMapping()} 执行装配期
     * 强校验（{@link IrModelMapping#requireResolved}，与 Workflow 挂载校验同机制）：条目缺失或
     * endpoint / apiKey 空白 → {@code CONTROLLER_MODEL_MAPPING_MISSING}，不回退默认模型。
     * 通过后按 {@link #sanitizeModelConfig} 白名单投影（§6.3），凭据不进入配置闭包；运行期仍由
     * StudioModelConfigs 从会话 model_map 按 modelName 解析客户端。未声明 → 空结果不失败（对齐 oracle）。
     *
     * @param configs 控制器 configs 映射
     * @param agentId 当前 agent id（错误信息用）
     * @param context 装配上下文（modelMapping 供模型映射强校验）
     * @return 白名单投影后的 modelConfig 映射；未声明时为 {@link Optional#empty()}
     */
    private static Optional<Map<String, Object>> resolveModel(Map<String, Object> configs, String agentId,
                                                              ControllerIrAssembleContext context) {
        Object mc = configs.get("modelConfig");
        if (mc == null) {
            return Optional.empty();
        }
        if (!(mc instanceof Map<?, ?> modelConfig)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_MODEL_MAPPING_MISSING,
                    "modelConfig 必须是对象: agentId=" + agentId);
        }
        Object mn = modelConfig.get("modelName");
        if (!(mn instanceof String modelName) || modelName.isBlank()) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_MODEL_MAPPING_MISSING,
                    "modelConfig 缺非空 modelName: agentId=" + agentId);
        }
        IrModelMapping mapping = context.modelMapping() == null
                ? IrModelMapping.empty() : context.modelMapping();
        try {
            mapping.requireResolved(Set.of(modelName));
        } catch (IrAssembleException e) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_MODEL_MAPPING_MISSING,
                    "模型映射缺失或无效: modelName='" + modelName + "', agentId=" + agentId, e);
        }
        return Optional.of(sanitizeModelConfig(modelConfig));
    }

    /**
     * modelConfig 白名单投影（§6.3）：仅保留 modelName / modelType / type / hyperParameters（存在才拷入），
     * 其余键（含 endpoint / apiKey / token / header）丢弃；返回新 LinkedHashMap，不改写入参。
     *
     * @param modelConfig 原始 modelConfig 映射
     * @return 白名单投影后的新映射
     */
    private static Map<String, Object> sanitizeModelConfig(Map<?, ?> modelConfig) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("modelName", "modelType", "type", "hyperParameters")) {
            if (modelConfig.containsKey(key)) {
                out.put(key, modelConfig.get(key));
            }
        }
        return out;
    }

    // —— inputs / global_variables / intent_identification / global_intents ——

    private static List<Map<String, Object>> parseInputs(Map<String, Object> agentIr, String agentId) {
        Object inputs = agentIr.get("inputs");
        if (inputs == null) {
            return List.of();
        }
        if (!(inputs instanceof List<?> list)) {
            throw schemaInvalid("inputs 必须是数组: agentId=" + agentId);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : list) {
            Map<?, ?> item = asMap(o, agentId);
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : List.of("name", "type", "description", "required")) {
                if (item.containsKey(key)) {
                    out.put(key, item.get(key));
                }
            }
            result.add(out);
        }
        return result;
    }

    private static List<Map<String, Object>> parseGlobalVariables(Map<String, Object> configs, String agentId) {
        Object gv = configs.get("global_variables");
        if (gv == null) {
            return List.of();
        }
        if (!(gv instanceof List<?> list)) {
            throw schemaInvalid("configs.global_variables 必须是数组: agentId=" + agentId);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : list) {
            Map<?, ?> item = asMap(o, agentId);
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : List.of("name", "type", "default")) {
                if (item.containsKey(key)) {
                    out.put(key, item.get(key));
                }
            }
            result.add(out);
        }
        return result;
    }

    private static Optional<IntentIdentificationConfig> parseIntentIdentification(
            Map<String, Object> configs, String agentId) {
        Object ii = configs.get("intent_identification");
        if (ii == null) {
            return Optional.empty();
        }
        Map<?, ?> m = asMap(ii, agentId);
        IntentIdentificationConfig cfg = new IntentIdentificationConfig();
        cfg.setMethod(parseIntentMethod(m.get("type"), agentId));
        cfg.setId(asStringOrNull(m.get("id")).orElse(null));
        if (m.get("threshold") instanceof Number n) {
            cfg.setThreshold(n.doubleValue());
        }
        // #434 / L2 §5.3：multi-layer 意图识别字段保真保留（oracle config.py:183-184）
        if (m.get("enable_multi_layer_detection") instanceof Boolean b) {
            cfg.setEnableMultiLayerDetection(b);
        }
        if (m.get("multi_layer_id_cfg") instanceof Map<?, ?> multiCfg) {
            cfg.setMultiLayerIdCfg(asMap(multiCfg, agentId));
        }
        return Optional.of(cfg);
    }

    /**
     * intent_identification.type 解析：缺失按 DEFAULT（oracle {@code from_string("")} 缺省回退）；
     * 显式声明须为 WORKFLOW / API / DEFAULT——未知值静默降级 DEFAULT 会悄悄改变意图识别方式，
     * Java 侧按 fail-fast 强校验（与 oracle 的有意差异，见 README）。
     *
     * @param type 原始 type 值（可能为 null）
     * @param agentId 当前 agent id（错误信息用）
     * @return 对应的意图识别方法枚举
     */
    private static IntentIdentificationMethod parseIntentMethod(Object type, String agentId) {
        if (type == null) {
            return IntentIdentificationMethod.DEFAULT;
        }
        if (type instanceof String s) {
            for (IntentIdentificationMethod method : IntentIdentificationMethod.values()) {
                if (method.getValue().equals(s)) {
                    return method;
                }
            }
        }
        throw schemaInvalid("configs.intent_identification.type 必须为 WORKFLOW / API / DEFAULT，实际: "
                + type + " @ agentId=" + agentId);
    }

    private static List<GlobalIntentConfig> parseGlobalIntents(Map<String, Object> configs, String agentId) {
        Object gi = configs.get("global_intents");
        if (gi == null) {
            return List.of();
        }
        if (!(gi instanceof List<?> list)) {
            throw schemaInvalid("configs.global_intents 必须是数组: agentId=" + agentId);
        }
        List<GlobalIntentConfig> result = new ArrayList<>();
        for (Object o : list) {
            Map<?, ?> item = asMap(o, agentId);
            HandlerType handlerType = parseHandlerType(item, agentId);
            String actionStr = asStringOrNull(item.get("action")).orElse(null);
            ActionAfterCompletionType action = actionStr == null
                    ? ActionAfterCompletionType.WAITING_USER_INPUT
                    : ActionAfterCompletionType.fromString(actionStr).orElseThrow(() ->
                    ControllerIrAssembleException.of(
                            ControllerIrAssembleException.CONTROLLER_WORKFLOW_ACTION_INVALID,
                            "global_intents.action 非法: " + actionStr + " @ agentId=" + agentId));
            boolean termination = handlerType != HandlerType.WORKFLOW
                    && action == ActionAfterCompletionType.TERMINATE;
            result.add(new GlobalIntentConfig(
                    asStringOrNull(item.get("name")).orElse(null),
                    asStringOrNull(item.get("id")).orElse(null),
                    asStringOrNull(item.get("description")).orElse(null),
                    handlerType,
                    item.get("handler"),
                    termination,
                    action));
        }
        return result;
    }

    /**
     * global_intents.handler_type 解析：缺失 / null 走 TEXT（oracle
     * {@code parse_global_intents_from_ir} 对缺失同走 TEXT 分支）；显式声明须为 Workflow / Text——
     * 未知值静默降级 TEXT 会悄悄改变调度语义（Workflow handler 意图被按文本处理），
     * Java 侧按 fail-fast 强校验（与 oracle 的有意差异，见 README）。
     *
     * @param item global_intents 条目
     * @param agentId 当前 agent id（错误信息用）
     * @return 对应的 handler 类型枚举
     */
    private static HandlerType parseHandlerType(Map<?, ?> item, String agentId) {
        Object raw = item.get("handler_type");
        if (raw == null) {
            return HandlerType.TEXT;
        }
        if (raw instanceof String s) {
            if ("Workflow".equals(s)) {
                return HandlerType.WORKFLOW;
            }
            if ("Text".equals(s)) {
                return HandlerType.TEXT;
            }
        }
        throw schemaInvalid("global_intents.handler_type 必须为 Workflow / Text，实际: "
                + raw + " @ agentId=" + agentId);
    }

    // —— Workflow 挂载（§3.3） ——

    private void mountWorkflows(Map<String, Object> configs, ControllerConfig cc,
                                String agentId, ControllerIrAssembleContext context) {
        Object wf = configs.get("workflows");
        if (wf != null) {
            if (!(wf instanceof List<?> list)) {
                throw schemaInvalid("configs.workflows 必须是数组: agentId=" + agentId);
            }
            mountWorkflowList(list, cc, agentId, context);
        }
        // globalWorkflows 挂载不依赖 configs.workflows 存在（§3.3；review Important #1）
        mountGlobalWorkflows(cc, agentId, context);
    }

    /**
     * 按 workflow_type 把 workflows 数组挂载到 Start / End / Default / IntentIdentification / 普通槽位；
     * 槽位重复声明按 schema 错误失败。每条挂载声明先经 {@link ControllerIrSchemaValidator}
     * 校验（#435：非字符串 workflow_type 不得静默落入 Normal 槽）。
     *
     * @param list workflows 数组
     * @param cc 目标控制器配置
     * @param agentId 当前 agent id（错误信息用）
     * @param context 装配上下文（irSource 解析引用）
     */
    private void mountWorkflowList(List<?> list, ControllerConfig cc, String agentId,
                                   ControllerIrAssembleContext context) {
        boolean startSeen = false;
        boolean endSeen = false;
        boolean defaultSeen = false;
        List<Object> general = new ArrayList<>();
        List<Object> intentWorkflows = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> item = asMap(o, agentId);
            validator.validateWorkflowMount(item,
                    new ControllerIrSchemaValidator.ControllerIrPath(agentId, null));
            WorkflowConfig wc = loadWorkflowForMount(item, agentId, context);
            String type = item.get("workflow_type") instanceof String s ? s : "Normal";
            switch (type) {
                case "Start" -> {
                    if (startSeen) {
                        throw schemaInvalid("startWorkflow 重复声明: agentId=" + agentId);
                    }
                    cc.setStartWorkflow(wc);
                    startSeen = true;
                }
                case "End" -> {
                    if (endSeen) {
                        throw schemaInvalid("endWorkflow 重复声明: agentId=" + agentId);
                    }
                    cc.setEndWorkflow(wc);
                    endSeen = true;
                }
                case "Default" -> {
                    if (defaultSeen) {
                        throw schemaInvalid("defaultWorkflow 重复声明: agentId=" + agentId);
                    }
                    cc.setDefaultWorkflow(wc);
                    defaultSeen = true;
                }
                case "IntentIdentification" -> {
                    // oracle 以该条 id 为 config_name（§3.3）
                    Object id = item.get("id");
                    wc.setConfigName(id instanceof String s ? s : null);
                    intentWorkflows.add(wc);
                }
                default -> general.add(wc);
            }
        }
        cc.setWorkflows(general);
        cc.setIntentWorkflows(intentWorkflows);
    }

    /**
     * 解析单条 workflows 条目：校验 ir_path、加载引用并做装配期校验，构建 WorkflowConfig。
     *
     * @param item workflows 条目
     * @param agentId 当前 agent id（错误信息用）
     * @param context 装配上下文（irSource 解析引用）
     * @return 已构建的工作流配置
     */
    private static WorkflowConfig loadWorkflowForMount(Map<?, ?> item, String agentId,
                                                       ControllerIrAssembleContext context) {
        String irPath = item.get("ir_path") instanceof String s ? s : null;
        if (irPath == null || irPath.isBlank()) {
            throw schemaInvalid("configs.workflows[].ir_path 必须为非空字符串: agentId=" + agentId);
        }
        if (context.irSource() == null) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                    "IR 含 Workflow 引用但未提供 irSource: agentId=" + agentId);
        }
        Map<String, Object> workflowIr = context.irSource().load(irPath);
        validateWorkflowIr(workflowIr, irPath, context);
        return buildWorkflowConfig(item, workflowIr, agentId);
    }

    private static WorkflowConfig buildWorkflowConfig(Map<?, ?> item, Map<String, Object> workflowIr,
                                                      String agentId) {
        WorkflowConfig wc = new WorkflowConfig();
        wc.setWorkflowIr(workflowIr);
        // §3.3：action_after_completion 缺省 Continue，显式填充（不沿用字段默认 WaitUserInput）
        Object action = item.get("action_after_completion");
        if (action == null) {
            wc.setActionAfterCompletion(ActionAfterCompletionType.CONTINUE);
        } else if (action instanceof String actionStr) {
            wc.setActionAfterCompletion(ActionAfterCompletionType.fromString(actionStr)
                    .orElseThrow(() -> ControllerIrAssembleException.of(
                            ControllerIrAssembleException.CONTROLLER_WORKFLOW_ACTION_INVALID,
                            "action_after_completion 非法: " + actionStr + " @ agentId=" + agentId)));
        } else {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_WORKFLOW_ACTION_INVALID,
                    "action_after_completion 必须是字符串: agentId=" + agentId);
        }
        String name = item.get("name") instanceof String s ? s : null;
        String id = item.get("id") instanceof String s ? s : null;
        wc.setConfigName(name != null && !name.isBlank() ? name : id);
        wc.setConfigDescription(item.get("description") instanceof String s ? s : null);
        if (item.get("intent") instanceof Map<?, ?> intent) {
            wc.setIntentName(intent.get("name") instanceof String s ? s : null);
            wc.setIntentDescription(intent.get("description") instanceof String s ? s : null);
        }
        wc.setArguments(item.get("arguments") instanceof List<?> args ? new ArrayList<>(args) : null);
        // 裁决 #2：显式 String key 拷贝（新 LinkedHashMap<>(Map<?,?>) 推断 Object 键编译不过）
        wc.setInputParameters(item.get("inputParameters") instanceof Map<?, ?> params
                ? asMap(params, agentId) : null);
        return wc;
    }

    private void mountGlobalWorkflows(ControllerConfig cc, String agentId,
                                      ControllerIrAssembleContext context) {
        List<Object> global = new ArrayList<>();
        for (GlobalIntentConfig g : cc.getGlobalIntents()) {
            if (g.getHandlerType() != HandlerType.WORKFLOW
                    || !(g.getHandler() instanceof Map<?, ?> handler)) {
                continue;
            }
            Object p = handler.get("ir_path");
            if (!(p instanceof String irPath) || irPath.isBlank()) {
                continue;
            }
            Map<String, Object> workflowIr;
            if (context.irSource() == null) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                        "IR 含 Workflow 引用但未提供 irSource: agentId=" + agentId);
            }
            workflowIr = context.irSource().load(irPath);
            validateWorkflowIr(workflowIr, irPath, context);
            WorkflowConfig wc = new WorkflowConfig();
            wc.setWorkflowIr(workflowIr);
            wc.setConfigName(handler.get("name") instanceof String s ? s : null);
            wc.setActionAfterCompletion(g.getActionAfterCompletion());
            global.add(wc);
        }
        cc.setGlobalWorkflows(global);
    }

    /**
     * 运行时子工作流 IR 加载器：挂载期由 {@code context.irSource()} 派生，随
     * {@code ControllerConfig} 传到运行时（{@code ContextManager} → {@code WorkflowContext}
     * → {@code IrWorkflowGraphAssembler}），供挂载工作流里的 {@code workflowComposite}
     * 子流在运行时装配（与 §4 bundle 路径 childIrLoader 同语义）。
     *
     * <p>缺失语义对齐 §4 {@code StudioIrSdk} 的 loader：引用缺失
     * （{@code CONTROLLER_IR_REFERENCE_MISSING}）→ 返回空映射，装配器 WARN + skip 占位，
     * 不 fail 父装配；IR 不可读 / 逃逸 bundle 等其他失败原样上抛。</p>
     *
     * @param context 装配上下文（irSource 解析子流引用）
     * @return 加载器；未提供 irSource 时返回恒空加载器（装配期与「返回空 Map」同路径
     *         WARN + skip 占位，子流节点保持 skip 行为）
     */
    private static Function<String, Map<String, Object>> childIrLoader(ControllerIrAssembleContext context) {
        ControllerIrSource source = context.irSource();
        if (source == null) {
            return irPath -> Map.of();
        }
        return irPath -> {
            try {
                Map<String, Object> ir = source.load(irPath);
                return ir == null ? Map.of() : ir;
            } catch (ControllerIrAssembleException e) {
                if (ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING.equals(e.code())) {
                    return Map.of();
                }
                throw e;
            }
        };
    }

    /**
     * 挂载前委托 §4 StudioIrSdk.validateIr 做装配期校验（§3.3；schema + 模型映射强校验，
     * 不构建 Workflow 图；与 oracle 执行期才失败为有意差异，见 Global Constraint #8）。
     * 失败包装为控制器错误码并带引用路径。
     *
     * @param workflowIr 待校验的 workflow IR
     * @param referencePath 引用路径（诊断用）
     * @param context 装配上下文（modelMapping 供校验）
     */
    private static void validateWorkflowIr(Map<String, Object> workflowIr, String referencePath,
                                           ControllerIrAssembleContext context) {
        IrAssembleContext ctx = IrAssembleContext.builder()
                .workflowId(String.valueOf(workflowIr.getOrDefault("workflowId", "controller-mount")))
                .modelMapping(context.modelMapping() == null ? IrModelMapping.empty() : context.modelMapping())
                .build();
        try {
            StudioIrSdk.validateIr(workflowIr, ctx);
        } catch (IrAssembleException e) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_WORKFLOW_ASSEMBLE_FAILED,
                    "workflow IR 装配失败: " + referencePath + " (" + e.code() + ")", e);
        }
    }

    // —— runtime 投影（§5.2 / §5.3） ——

    private static ControllerAgentRuntimeConfig buildRuntimeConfig(Map<String, Object> agentIr,
                                                                   Map<String, Object> configs,
                                                                   String agentId) {
        ControllerAgentRuntimeConfig.Builder rb = ControllerAgentRuntimeConfig.builder()
                .agentVersion(asStringOrNull(agentIr.get("agentVersion")).orElse(null))
                .systemPromptTemplate(parseSystemPrompt(configs, agentId))
                .context(configs.get("context"))
                .memory(configs.get("memory"))
                .plugins(convertAll(configs.get("plugins"), agentId,
                        ControllerIrAssembleException.CONTROLLER_PLUGIN_ASSEMBLE_FAILED, "插件"))
                .mcps(convertAll(configs.get("mcps"), agentId,
                        ControllerIrAssembleException.CONTROLLER_MCP_ASSEMBLE_FAILED, "mcp"))
                .skillDir(parseSkillDir(configs, agentId).orElse(null))
                .skillInfos(parseSkillInfos(configs, agentId));
        return rb.build();
    }

    // M-6：oracle types.py:197-204 要求 sysPromptTemplate 必须存在且为 str（长度 <= 10000），缺失即校验失败
    private static String parseSystemPrompt(Map<String, Object> configs, String agentId) {
        Object p = configs.get("sysPromptTemplate");
        if (p == null) {
            throw schemaInvalid("configs.sysPromptTemplate 必填（字符串，长度 <= 10000） @ agentId=" + agentId);
        }
        if (!(p instanceof String s) || s.length() > 10000) {
            throw schemaInvalid("configs.sysPromptTemplate 必须为字符串且长度 <= 10000: agentId=" + agentId);
        }
        return s;
    }

    private static List<Object> convertAll(Object raw, String agentId,
                                           String failCode, String kind) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw schemaInvalid("期望数组: " + kind + " @ agentId=" + agentId);
        }
        List<Object> result = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> item = asMap(o, agentId);
            try {
                result.add(requireNamed(sanitizeEntry(item), agentId, kind));
            } catch (IllegalArgumentException e) {
                throw ControllerIrAssembleException.of(failCode,
                        kind + "转换失败: id=" + item.get("id") + ", name=" + item.get("name")
                                + ", agentId=" + agentId, e);
            }
        }
        return result;
    }

    /**
     * 插件 / MCP 条目敏感键黑名单递归清洗（§6.3）：键名归一（trim + 小写 + '-'→'_'）后命中
     * {@link #SENSITIVE_KEYS} 的键值成对剔除；未命中键的 value 为 Map / List 时递归清洗，其余原样保留。
     * 恒返回新 LinkedHashMap，不改写入参；name / id 等注册字段天然保留。
     *
     * @param item 原始条目
     * @return 清洗后的新条目
     */
    private static Map<String, Object> sanitizeEntry(Map<String, Object> item) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : item.entrySet()) {
            if (SENSITIVE_KEYS.contains(normalizeKey(e.getKey()))) {
                continue;
            }
            out.put(e.getKey(), sanitizeValue(e.getValue()));
        }
        return out;
    }

    /**
     * 递归清洗条目值：Map 逐键按黑名单剔除，List 逐元素递归清洗（元素可为任意嵌套的 Map / List，
     * 标量元素经递归原样返回），其他类型原样返回。
     *
     * @param value 原始值
     * @return 清洗后的值（Map / List 为新对象，其他类型原引用）
     */
    private static Object sanitizeValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (SENSITIVE_KEYS.contains(normalizeKey(key))) {
                    continue;
                }
                out.put(key, sanitizeValue(e.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object element : list) {
                out.add(sanitizeValue(element));
            }
            return out;
        }
        return value;
    }

    /**
     * 敏感键匹配用归一：trim + 小写（{@link Locale#ROOT}）+ '-'→'_'（apiKey→apikey、api-key→api_key）。
     *
     * @param key 原始键
     * @return 归一后的键
     */
    private static String normalizeKey(String key) {
        return key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /**
     * 插件/MCP 注册项最小结构校验：name 非空字符串，清洗后保留（更细 schema 由宿主执行期决定）；
     * name 缺失/空白时按 oracle 兜底链回落 id（有 id 无 name 不误杀）。
     *
     * @param item 清洗后的插件 / MCP 条目
     * @param agentId 当前 agent id（错误信息用）
     * @param kind 条目类别（"插件" / "mcp"，错误信息用）
     * @return 清洗后条目；name 由 id 兜底时为补齐 name 后的副本（不改写入参）
     */
    private static Map<String, Object> requireNamed(Map<String, Object> item, String agentId, String kind) {
        Object name = item.get("name");
        if (!(name instanceof String s) || s.isBlank()) {
            // oracle 兜底链 name → id（ir_converter.py:1179 plugin_ir.get("name", plugin_ir.get("id", ...))）：
            // 有 id 无 name 不误杀；id 亦缺仍 fail-fast（已登记偏差，不扩展到 oracle 的 index_N 兜底）
            Object id = item.get("id");
            if (id instanceof String idStr && !idStr.isBlank()) {
                Map<String, Object> copy = new LinkedHashMap<>(item);
                copy.put("name", idStr);
                return copy;
            }
            throw new IllegalArgumentException(kind + " 缺少非空 name/id: agentId=" + agentId);
        }
        return item;
    }

    private static Optional<String> parseSkillDir(Map<String, Object> configs, String agentId) {
        Object skills = configs.get("skills");
        if (skills == null) {
            return Optional.empty();
        }
        Map<String, Object> m = asMap(skills, agentId);
        return asStringOrNull(m.get("skill_dir"));
    }

    private static List<Map<String, Object>> parseSkillInfos(Map<String, Object> configs, String agentId) {
        Object skills = configs.get("skills");
        if (skills == null) {
            return List.of();
        }
        Map<String, Object> m = asMap(skills, agentId);
        Object infos = m.get("skill_info");
        if (infos == null) {
            return List.of();
        }
        if (!(infos instanceof List<?> list)) {
            throw schemaInvalid("skills.skill_info 必须是数组: agentId=" + agentId);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : list) {
            result.add(asMap(o, agentId));
        }
        return result;
    }

    // —— 工具 ——

    private static Map<String, Object> asMap(Object o, String agentId) {
        if (!(o instanceof Map<?, ?> map)) {
            throw schemaInvalid("期望对象，实际: " + (o == null ? "null" : o.getClass().getSimpleName())
                    + " @ agentId=" + agentId);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    /**
     * 读取可空字符串字段。
     *
     * @param o 原始值（可能为 null 或非字符串）
     * @return 字符串值；缺失或非字符串时为 {@link Optional#empty()}
     */
    private static Optional<String> asStringOrNull(Object o) {
        return Optional.ofNullable(o instanceof String s ? s : null);
    }

    /**
     * Python {@code secrets.token_hex(24)} parity — 48-char hex id generated per agent config
     * at assembly time ({@code ir_converter.py:1271}); carried on every controller frame as
     * {@code execution_id}.
     *
     * @return 48 位十六进制 task id
     */
    private static String newTaskId() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(48);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
