/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.transport.a2a;

import com.openjiuwen.client.api.ErrorCodes;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.TaskState;
import com.openjiuwen.client.api.ToolConfirmation;
import com.openjiuwen.client.transport.spi.ToolWireSpec;
import com.openjiuwen.client.transport.spi.TransportProvider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A2A JSON-RPC 2.0 报文的编解码（仅在 transport 内部使用 Jackson）。
 *
 * <p>请求侧：把中立指令映射为 {@code SendStreamingMessage}（创建/流式续跑）与 {@code SendMessage}（unary 创建/续跑）；
 * wire method 由首轮 mode 决定并沿续跑继承。unary 返回时机由 {@code params.configuration.returnImmediately} 表达。
 * 业务标识到 wire 字段的映射：{@code conversationId → message.contextId}、
 * {@code invocationId/idempotencyKey → message.messageId}、ToolView → {@code params.metadata.clientTools}、
 * 非空 {@code agentId → params.metadata.agentId}；是否必填由 EndpointPolicy/目标端点契约决定。
 *
 * <p>响应侧：把 Task / TaskStatusUpdateEvent / TaskArtifactUpdateEvent 解析为中立 {@link Frame}，
 * 其中 client 工具调用意图与护栏确认来自 {@code metadata._interrupt}（对齐 runtime Feat-Func-009、FEAT-041）。
 */
final class A2aJsonCodec {
    private static final String KIND_CLIENT_TOOL = "client_tool";
    private static final String KIND_USER_INPUT = "user_input";
    private static final String KIND_TOOL_PERMISSION_ASK = "tool_permission_ask";
    private static final String GUARDRAIL_ASK = "guardrail_ask";
    private static final String GUARDRAIL_CONFIRM = "guardrail_confirm";

    private final ObjectMapper mapper;

    A2aJsonCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * ObjectMapper。
     *
     * @return ObjectMapper
     */

    ObjectMapper mapper() {
        return mapper;
    }

    // ---------- 请求构建 ----------

    /**
     * 新请求 ObjectNode。
     *
     * @param method String
     * @return 新请求 ObjectNode
     */

    ObjectNode newRequest(String method) {
        ObjectNode root = mapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", method);
        return root;
    }

    /**
     * create 请求。
     *
     * @param cmd TransportProvider.CreateCommand
     * @return create 请求
     */

    ObjectNode buildCreate(TransportProvider.CreateCommand cmd) {
        // STREAMING 用方法名表达；BLOCKING / ASYNC 共用 SendMessage，由 configuration 区分返回时机。
        String method = (cmd.mode() == InvocationMode.STREAMING)
                ? "SendStreamingMessage" : "SendMessage";
        ObjectNode root = newRequest(method);
        ObjectNode params = root.putObject("params");
        if (cmd.mode() != InvocationMode.STREAMING) {
            fillReturnImmediately(params, cmd.mode());
        }
        ObjectNode message = params.putObject("message");
        message.put("role", "ROLE_USER");
        // invocationId / idempotencyKey → message.messageId（网关据此去重，Feat-Func-011 §4.9 AC-4）。
        message.put("messageId", cmd.idempotencyKey() != null ? cmd.idempotencyKey() : cmd.invocationId());
        message.put("contextId", cmd.conversationId());
        if (cmd.relatedTaskRef() != null) {
            message.put("taskId", cmd.relatedTaskRef());
        }
        ArrayNode parts = message.putArray("parts");
        ObjectNode textPart = parts.addObject();
        // 标准 A2A Part 按字段名联合区分（TextPart = {text}），不写 kind 字段（对齐 agent-runtime-java）。
        textPart.put("text", cmd.input());
        fillMetadata(params, cmd.agentId(), cmd.clientTools(), cmd.attributes());
        return root;
    }

    /**
     * resume 请求。
     *
     * @param cmd TransportProvider.ResumeCommand
     * @return resume 请求
     */

    ObjectNode buildResume(TransportProvider.ResumeCommand cmd) {
        // 续跑 method 沿用首轮 mode（FEAT-006 §47）：STREAMING 走 SendStreamingMessage（SSE），
        // BLOCKING / ASYNC 走 unary SendMessage（由 configuration.returnImmediately 表达返回时机）。
        String method = (cmd.mode() == InvocationMode.STREAMING)
                ? "SendStreamingMessage" : "SendMessage";
        ObjectNode root = newRequest(method);
        ObjectNode params = root.putObject("params");
        // unary 才写 configuration.returnImmediately；流式 method 本身即流式返回，无此语义。
        if (cmd.mode() != InvocationMode.STREAMING) {
            fillReturnImmediately(params, cmd.mode());
        }
        ObjectNode message = params.putObject("message");
        message.put("role", "ROLE_USER");
        // 每次续跑用新的 messageId；taskId 关联既有 Task。toolCallId 在多并行工具场景下写入 part.metadata（见下）。
        message.put("messageId", cmd.messageId());
        message.put("taskId", cmd.taskRef());
        // 续跑稳定带 contextId（=原 conversationId，Feat-Func-006 §3.5 ③④ / feat-011 §4.9 AC-5 / §6.9 GW-S4-4）。
        if (cmd.conversationId() != null && !cmd.conversationId().isEmpty()) {
            message.put("contextId", cmd.conversationId());
        }
        ArrayNode parts = message.putArray("parts");
        ObjectNode textPart = parts.addObject();
        // 标准 A2A Part 按字段名联合区分（TextPart = {text}），不写 kind 字段（对齐 agent-runtime-java）。
        textPart.put("text", cmd.observationText());
        if (cmd.confirmation() != null) {
            // 护栏确认（FEAT-041）：确认内容放进数据分片，文本分片只是占位。确认由分片内的 tool_call_id
            // 定位，不写 part.metadata.toolCallId——那是端侧工具定向恢复的约定。
            parts.addObject().putObject("data").set(GUARDRAIL_CONFIRM, mapper.valueToTree(cmd.confirmation()));
            params.putObject("metadata");
            return root;
        }
        // 多并行工具定向恢复：业务层填充 toolCallId 时写入 part.metadata.toolCallId（agent-runtime-java
        // 要求多工具场景必须为每个 part 指定 toolCallId，否则返回 REMOTE_TOOL_INPUT_TARGET_REQUIRED）。
        // 单一 pending 场景 toolCallId 为 null，保持现状由 runtime 自动关联。
        if (cmd.toolCallId() != null && !cmd.toolCallId().isBlank()) {
            ObjectNode partMeta = textPart.putObject("metadata");
            partMeta.put("toolCallId", cmd.toolCallId());
        }
        // 续跑不重复声明 clientTools（仅创建时声明），metadata 保持空对象以对齐 A2A 结构。
        params.putObject("metadata");
        return root;
    }

    /**
     * 在 unary A2A 请求上表达服务端返回时机。ASYNC 在受理后立即返回，其他模式等待本轮结果。
     *
     * @param params 请求参数节点；configuration 子对象会被追加到此节点下
     * @param mode 调用模式；决定 returnImmediately 的取值
     */
    private static void fillReturnImmediately(ObjectNode params, InvocationMode mode) {
        params.putObject("configuration")
                .put("returnImmediately", mode == InvocationMode.ASYNC);
    }

    private void fillMetadata(ObjectNode params, String agentId, List<ToolWireSpec> clientTools,
                             Map<String, String> attributes) {
        ObjectNode metadata = params.putObject("metadata");
        // 仅编码非空 agentId。生产 Gateway 创建请求要求该字段；RuntimeEndpointPolicy 会剥离它。
        if (agentId != null && !agentId.isBlank()) {
            metadata.put("agentId", agentId);
        }
        // 业务附加属性（trace / correlation 等，FEAT-006「业务上下文与凭证传递」MUST）。
        // 收在单独的嵌套对象里，避免与 agentId / clientTools 等保留键冲突；
        // 为空则整段省略，使不用该能力的调用方报文与既有链路逐字节一致。
        if (attributes != null && !attributes.isEmpty()) {
            ObjectNode attrs = metadata.putObject("attributes");
            for (Map.Entry<String, String> e : attributes.entrySet()) {
                attrs.put(e.getKey(), e.getValue());
            }
        }
        // 006 §3.5 ① / 007 §3.1：未声明 exposure → ToolView 为空 → 不上报 clientTools（整段省略，不写空数组）。
        if (clientTools != null && !clientTools.isEmpty()) {
            ArrayNode tools = metadata.putArray("clientTools");
            for (ToolWireSpec spec : clientTools) {
                ObjectNode t = tools.addObject();
                t.put("name", spec.name());
                t.put("description", spec.description());
                try {
                    t.set("inputSchema", mapper.readTree(spec.inputSchema()));
                } catch (JsonProcessingException e) {
                    t.put("inputSchema", spec.inputSchema());
                }
            }
        }
    }

    /**
     * 状态查询请求。
     *
     * <p>方法名与参数位置须与网关契约严格一致：PascalCase 的 {@code GetTask} + {@code params.id}
     * （标准 A2A {@code TaskQueryParams.id}）。agent-runtime-java 的
     * {@code A2aJsonRpcParamsParser.parseTaskQueryParams} 显式校验 {@code params.id} 非空，
     * 缺失会返回 {@code INVALID_PARAMS}。
     *
     * @param taskRef 任务引用
     * @return get 请求
     */
    ObjectNode buildGet(String taskRef) {
        ObjectNode root = newRequest("GetTask");
        root.putObject("params").put("id", taskRef);
        return root;
    }

    /**
     * SubscribeToTask 请求。Runtime 只接受 Task id，不携带 cursor。
     *
     * @param taskRef 任务引用
     * @return 订阅请求
     */
    ObjectNode buildSubscribe(String taskRef) {
        ObjectNode root = newRequest("SubscribeToTask");
        root.putObject("params").put("id", taskRef);
        return root;
    }

    /**
     * JSON 文本。
     *
     * @param node ObjectNode
     * @return JSON 文本
     */

    String write(ObjectNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new A2aTransportException("failed to serialize JSON-RPC request", e);
        }
    }

    /**
     * 解析后的 JsonNode。
     *
     * @param body String
     * @return 解析后的 JsonNode
     */

    JsonNode readTree(String body) {
        try {
            return mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new A2aTransportException("failed to parse JSON-RPC response: " + body, e);
        }
    }

    // ---------- 响应解析 ----------

    /**
     * 中立解析结果。{@code state} 为空表示该帧仅承载内容增量（artifact-update）。
     *
     * @param taskId 任务标识
     * @param contextId 上下文标识
     * @param state 任务状态
     * @param interrupt 中断信息
     * @param text 文本内容
     * @param errorCode 错误码
     * @param errorMessage 错误信息
     */
    record Frame(String taskId, String contextId, TaskState state, List<Interrupt> interrupts,
            String text, String errorCode, String errorMessage, ProtocolArtifact artifact,
            List<ProtocolArtifact> taskArtifacts, boolean taskSnapshot) {
        Frame {
            interrupts = (interrupts == null) ? List.of() : List.copyOf(interrupts);
        }

        /**
         * 首条中断。端侧工具与追问用户仍按单条等待点处理。
         *
         * @return 首条中断；没有中断时为空
         */
        Optional<Interrupt> firstInterrupt() {
            return interrupts.stream().findFirst();
        }

        /**
         * 本帧解析出的护栏确认，按下发顺序。
         *
         * @return 护栏确认列表
         */
        List<ToolConfirmation> confirmations() {
            List<ToolConfirmation> out = new ArrayList<>();
            for (Interrupt it : interrupts) {
                if (it.confirmation() != null) {
                    out.add(it.confirmation());
                }
            }
            return List.copyOf(out);
        }
    }

    /**
     * 中断种类。
     */
    enum Kind {
        /** 端侧工具调用，SDK 自动执行并续跑。 */
        CLIENT_TOOL,
        /** 追问用户，业务经 continueInput 回答。 */
        USER_INPUT,
        /** 护栏确认，业务经 respondToConfirmation 回答。 */
        TOOL_PERMISSION_ASK,
        /** SDK 不认识的种类，不做任何自动处理。 */
        UNSUPPORTED
    }

    /**
     * 一条中断。
     *
     * @param kind 中断种类
     * @param toolCallId 工具调用标识
     * @param toolName 工具名
     * @param arguments 工具参数
     * @param prompt 服务端描述
     * @param deadlineMs 端侧工具截止时长
     * @param validResumeTarget 是否带齐续跑目标（工具调用标识与工具名）
     * @param confirmation 护栏确认内容；仅 {@link Kind#TOOL_PERMISSION_ASK} 且载荷合法时非空
     * @param diagnostics 解析过程中的诊断（错误码与说明）
     */
    record Interrupt(Kind kind, String toolCallId, String toolName,
            Map<String, Object> arguments, String prompt, Long deadlineMs, boolean validResumeTarget,
            ToolConfirmation confirmation, List<Diagnostic> diagnostics) {
        Interrupt {
            diagnostics = (diagnostics == null) ? List.of() : List.copyOf(diagnostics);
        }

        boolean userInput() {
            return kind == Kind.USER_INPUT;
        }
    }

    /**
     * 编解码诊断。
     *
     * @param code 稳定诊断码
     * @param message 说明
     */
    record Diagnostic(String code, String message) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 帧 Optional。
     *
     * @param result JsonNode
     * @return 帧 Optional
     */

    Optional<Frame> parseFrame(JsonNode result) {
        if (result == null || result.isNull()) {
            return Optional.empty();
        }
        String legacyKind = result.path("kind").asText("");

        if (result.has("artifactUpdate") || "artifact-update".equals(legacyKind)) {
            return parseArtifactUpdate(result);
        }

        return parseStatusResult(result);
    }

    private Optional<Frame> parseArtifactUpdate(JsonNode result) {
        JsonNode update = result.has("artifactUpdate") ? result.path("artifactUpdate") : result;
        JsonNode art = result.has("artifactUpdate")
                ? update.path("artifact")
                : result.path("artifact");
        ProtocolArtifact protocolArtifact = parseArtifact(art,
                update.path("append").asBoolean(false), update.path("lastChunk").asBoolean(false));
        String text = !protocolArtifact.agentEventDeclared() && !protocolArtifact.controllerOutput()
                ? collectArtifactText(art).orElse(null) : null;
        String taskId = result.has("artifactUpdate")
                ? result.path("artifactUpdate").path("taskId").asText(null)
                : firstText(result, "id", "taskId").orElse(null);
        String contextId = result.has("artifactUpdate")
                ? result.path("artifactUpdate").path("contextId").asText(null)
                : result.path("contextId").asText(null);
        return Optional.of(new Frame(taskId, contextId, null, null, text, null, null,
                protocolArtifact, List.of(), false));
    }

    private Optional<Frame> parseStatusResult(JsonNode result) {
        JsonNode statusUpdate = result.path("statusUpdate");
        JsonNode wrappedTask = result.path("task");
        boolean isStatusUpdate = !statusUpdate.isMissingNode() && !statusUpdate.isNull();
        boolean isWrappedTask = !wrappedTask.isMissingNode() && !wrappedTask.isNull();
        boolean isDirectTask = !isStatusUpdate && !isWrappedTask
                && result.hasNonNull("id") && result.path("status").isObject();
        boolean isTask = isWrappedTask || isDirectTask;
        JsonNode taskNode = isWrappedTask ? wrappedTask : (isDirectTask ? result : wrappedTask);

        JsonNode status;
        String taskId;
        String contextId;
        if (isStatusUpdate) {
            status = statusUpdate.path("status");
            taskId = statusUpdate.path("taskId").asText(null);
            contextId = statusUpdate.path("contextId").asText(null);
        } else if (isTask) {
            status = taskNode.path("status");
            taskId = taskNode.path("id").asText(null);
            contextId = taskNode.path("contextId").asText(null);
        } else {
            status = result.path("status");
            taskId = firstText(result, "id", "taskId").orElse(null);
            contextId = result.path("contextId").asText(null);
        }

        String stateStr = status.path("state").asText(null);
        TaskState state = mapState(stateStr).orElse(null);
        String text = collectMessageText(status.path("message")).orElse(null);
        if (isTask && state == TaskState.COMPLETED) {
            text = collectTaskArtifactText(taskNode).orElse(text);
        }
        List<Interrupt> interrupts = parseInterrupts(result, status);
        String errorCode = result.path("metadata").path("errorCode").asText(null);
        if (errorCode == null && isTask) {
            errorCode = taskNode.path("metadata").path("errorCode").asText(null);
        }
        List<ProtocolArtifact> taskArtifacts = isTask ? parseTaskArtifacts(taskNode) : List.of();
        return Optional.of(new Frame(taskId, contextId, state, interrupts, text, errorCode, text,
                null, taskArtifacts, isTask));
    }

    private List<ProtocolArtifact> parseTaskArtifacts(JsonNode task) {
        JsonNode artifacts = task.path("artifacts");
        if (!artifacts.isArray()) {
            return List.of();
        }
        List<ProtocolArtifact> result = new java.util.ArrayList<>();
        for (JsonNode artifact : artifacts) {
            result.add(parseArtifact(artifact, false, true));
        }
        return List.copyOf(result);
    }

    private ProtocolArtifact parseArtifact(JsonNode artifact, boolean append, boolean lastChunk) {
        String artifactId = artifact.path("artifactId").asText(null);
        if (artifactId == null || artifactId.isBlank()) {
            artifactId = "anonymous-" + Integer.toHexString(artifact.toString().hashCode());
        }
        List<ProtocolPart> parts = new java.util.ArrayList<>();
        boolean controllerOutput = false;
        JsonNode partNodes = artifact.path("parts");
        if (partNodes.isArray()) {
            for (JsonNode part : partNodes) {
                if (part.has("text")) {
                    parts.add(new ProtocolPart.Text(part.path("text").asText("")));
                } else if (part.has("data")) {
                    Object data = mapper.convertValue(part.path("data"), Object.class);
                    parts.add(new ProtocolPart.Data(data));
                    controllerOutput |= "controller_output".equals(part.path("data").path("type").asText());
                } else {
                    continue;
                }
            }
        }
        JsonNode agentEventNode = artifact.path("metadata").path("agentEvent");
        boolean agentEventDeclared = !agentEventNode.isMissingNode() && !agentEventNode.isNull();
        return new ProtocolArtifact(artifactId, parts, append, lastChunk,
                parseAgentEvent(agentEventNode).orElse(null), agentEventDeclared, controllerOutput);
    }

    private static Optional<AgentEvent> parseAgentEvent(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Optional.empty();
        }
        AgentEvent event = new AgentEvent(node.path("type").asText(null),
                parseAgentRef(node.path("source")).orElse(null), parseAgentRef(node.path("target")).orElse(null),
                node.path("state").asText(null));
        return event.valid() ? Optional.of(event) : Optional.empty();
    }

    private static Optional<AgentEvent.AgentRef> parseAgentRef(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Optional.empty();
        }
        return Optional.of(new AgentEvent.AgentRef(
                node.path("agentId").asText(null), node.path("taskId").asText(null)));
    }

    /**
     * 解析 {@code _interrupt}：顶层单条与 {@code items[]} 批量两种形态统一返回列表。
     *
     * @param result 响应 result 节点
     * @param status 状态节点
     * @return 中断列表；没有中断时为空
     */
    private List<Interrupt> parseInterrupts(JsonNode result, JsonNode status) {
        // 权威路径：status.message.metadata._interrupt（对齐 Feat-Func-009 §6.3 / 006 §3.5 ② / 007 §3.5 ②）。
        // 兼容回退：部分旧形态可能置于 status.metadata 或 result.metadata。
        JsonNode node = status.path("message").path("metadata").path("_interrupt");
        if (node.isMissingNode() || node.isNull()) {
            node = status.path("metadata").path("_interrupt");
        }
        if (node.isMissingNode() || node.isNull()) {
            node = result.path("metadata").path("_interrupt");
        }
        if (node.isMissingNode() || node.isNull()) {
            return List.of();
        }
        JsonNode items = node.path("items");
        if (!items.isArray() || items.isEmpty()) {
            return List.of(parseInterrupt(node));
        }
        List<Interrupt> out = new ArrayList<>();
        for (JsonNode item : items) {
            if (item.isObject()) {
                out.add(parseInterrupt(item));
            }
        }
        return List.copyOf(out);
    }

    private Interrupt parseInterrupt(JsonNode node) {
        // 部分上游只在 core 交互原形 payload.value 下携带字段；顶层扁平字段优先。
        JsonNode value = node.path("payload").path("value");
        JsonNode source = (node.has("toolCallId") || !value.isObject()) ? node : value;
        // _interrupt_kind 与 arguments 嵌套在 context 下（权威）；兼容回退到顶层扁平形态。
        JsonNode context = source.path("context");
        JsonNode kindNode = context.has("_interrupt_kind") ? context.path("_interrupt_kind") : source.path("kind");
        // 未声明种类沿用旧形态，按端侧工具处理。
        Kind kind = kindOf(kindNode.asText(KIND_CLIENT_TOOL));
        JsonNode argsNode = context.has("arguments") ? context.path("arguments") : source.path("arguments");
        String toolCallId = source.path("toolCallId").asText(null);
        String toolName = source.path("toolName").asText(null);
        String prompt = source.path("message").asText(null);
        if (prompt == null) {
            prompt = source.path("prompt").asText(null);
        }
        // 只认数值：缺失、JSON null 与不可解析取值统一当作"无截止时间"，不能被宽松解析成 0（立即到期）。
        JsonNode deadlineNode = source.path("deadlineMs");
        Long deadlineMs = deadlineNode.isNumber() ? deadlineNode.asLong() : null;
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (argsNode.isObject()) {
            arguments = mapper.convertValue(argsNode, Map.class);
        }
        boolean hasTarget = toolCallId != null && !toolCallId.isBlank() && toolName != null && !toolName.isBlank();
        boolean validTarget = kind == Kind.USER_INPUT || kind == Kind.UNSUPPORTED || hasTarget;
        List<Diagnostic> diagnostics = new ArrayList<>();
        ToolConfirmation confirmation = null;
        if (kind == Kind.TOOL_PERMISSION_ASK && hasTarget) {
            confirmation = parseConfirmation(toolCallId, toolName, context.path(GUARDRAIL_ASK), diagnostics)
                    .orElse(null);
        } else if (kind == Kind.UNSUPPORTED) {
            diagnostics.add(new Diagnostic(ErrorCodes.INTERRUPT_KIND_UNSUPPORTED,
                    "unsupported interrupt kind: " + kindNode.asText()));
        } else {
            // 端侧工具与追问用户无解析诊断；缺续跑目标由调用方统一报 INPUT_RESUME_TARGET_MISSING。
            return new Interrupt(kind, toolCallId, toolName, arguments, prompt, deadlineMs, validTarget,
                    null, List.of());
        }
        return new Interrupt(kind, toolCallId, toolName, arguments, prompt, deadlineMs, validTarget,
                confirmation, diagnostics);
    }

    private static Kind kindOf(String kind) {
        return switch (kind) {
            case KIND_CLIENT_TOOL -> Kind.CLIENT_TOOL;
            case KIND_USER_INPUT -> Kind.USER_INPUT;
            case KIND_TOOL_PERMISSION_ASK -> Kind.TOOL_PERMISSION_ASK;
            default -> Kind.UNSUPPORTED;
        };
    }

    /**
     * {@code guardrail_ask} → {@link ToolConfirmation}（L2 Feat-Func-041 §5.3）。
     *
     * <p>六个字段都必需；数组允许为空，{@code actions} 必须至少有一个认识的动作。
     * 缺字段或类型不对时返回空并追加 {@link ErrorCodes#CONFIRMATION_PAYLOAD_INVALID}；
     * 未知风险等级与未知动作只追加诊断，不判失败。
     *
     * @param toolCallId 工具调用标识
     * @param toolName 工具名
     * @param ask guardrail_ask 节点
     * @param diagnostics 诊断收集器
     * @return 确认内容；载荷不合法时为空
     */
    private Optional<ToolConfirmation> parseConfirmation(String toolCallId, String toolName, JsonNode ask,
            List<Diagnostic> diagnostics) {
        List<String> missing = missingFields(ask);
        if (!missing.isEmpty()) {
            diagnostics.add(invalidPayload(toolCallId, "missing or mistyped fields " + missing));
            return Optional.empty();
        }
        if (!allObjects(ask.path("matched_rules")) || !allObjects(ask.path("file_guard_hits"))) {
            diagnostics.add(invalidPayload(toolCallId, "matched_rules or file_guard_hits item is not an object"));
            return Optional.empty();
        }
        List<ToolConfirmation.RuleHit> rules = mapItems(ask.path("matched_rules"),
                rule -> new ToolConfirmation.RuleHit(text(rule, "id"), text(rule, "source"), text(rule, "raw")));
        List<ToolConfirmation.FileGuardHit> hits = mapItems(ask.path("file_guard_hits"),
                hit -> new ToolConfirmation.FileGuardHit(text(hit, "path"), text(hit, "match"), text(hit, "raw")));
        List<ToolConfirmation.ConfirmAction> actions = parseActions(toolCallId, ask.path("actions"), diagnostics);
        if (actions.isEmpty()) {
            diagnostics.add(invalidPayload(toolCallId, "actions has no recognised action"));
            return Optional.empty();
        }
        return Optional.of(new ToolConfirmation(toolCallId, toolName, ask.path("command_summary").asText(),
                rules, hits, ask.path("decision").asText(),
                riskLevelOf(toolCallId, ask.path("risk_hint").asText(), diagnostics), actions, Instant.now(),
                Optional.empty()));
    }

    private static List<String> missingFields(JsonNode ask) {
        List<String> missing = new ArrayList<>();
        if (!ask.isObject()) {
            missing.add(GUARDRAIL_ASK);
            return missing;
        }
        requireType(ask, "command_summary", JsonNode::isTextual, missing);
        requireType(ask, "matched_rules", JsonNode::isArray, missing);
        requireType(ask, "file_guard_hits", JsonNode::isArray, missing);
        requireType(ask, "decision", JsonNode::isTextual, missing);
        requireType(ask, "risk_hint", JsonNode::isTextual, missing);
        requireType(ask, "actions", JsonNode::isArray, missing);
        return missing;
    }

    /**
     * 数组里每一项是否都是对象。
     *
     * @param items 数组节点
     * @return 都是对象返回 true
     */
    private static boolean allObjects(JsonNode items) {
        for (JsonNode item : items) {
            if (!item.isObject()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把数组逐项映射。调用前先用 {@link #allObjects} 确认形态。
     *
     * @param items 数组节点
     * @param mapper 单项映射
     * @param <T> 目标类型
     * @return 映射结果
     */
    private static <T> List<T> mapItems(JsonNode items, java.util.function.Function<JsonNode, T> mapper) {
        List<T> out = new ArrayList<>();
        for (JsonNode item : items) {
            out.add(mapper.apply(item));
        }
        return List.copyOf(out);
    }

    private static List<ToolConfirmation.ConfirmAction> parseActions(String toolCallId, JsonNode wireActions,
            List<Diagnostic> diagnostics) {
        List<ToolConfirmation.ConfirmAction> actions = new ArrayList<>();
        for (JsonNode action : wireActions) {
            Optional<ToolConfirmation.ConfirmAction> mapped = actionOf(action.asText(""));
            if (mapped.isPresent()) {
                actions.add(mapped.get());
            } else {
                diagnostics.add(new Diagnostic(ErrorCodes.CONFIRMATION_PAYLOAD_INVALID,
                        "ignored unknown confirmation action '" + action.asText() + "' for toolCallId "
                                + toolCallId));
            }
        }
        return actions;
    }

    private static ToolConfirmation.RiskLevel riskLevelOf(String toolCallId, String risk,
            List<Diagnostic> diagnostics) {
        ToolConfirmation.RiskLevel riskLevel = switch (risk) {
            case "high" -> ToolConfirmation.RiskLevel.HIGH;
            case "medium" -> ToolConfirmation.RiskLevel.MEDIUM;
            default -> ToolConfirmation.RiskLevel.UNKNOWN;
        };
        if (riskLevel == ToolConfirmation.RiskLevel.UNKNOWN) {
            diagnostics.add(new Diagnostic(ErrorCodes.CONFIRMATION_PAYLOAD_INVALID,
                    "unknown risk_hint '" + risk + "' for toolCallId " + toolCallId + ", mapped to UNKNOWN"));
        }
        return riskLevel;
    }

    private static void requireType(JsonNode node, String field, java.util.function.Predicate<JsonNode> type,
            List<String> missing) {
        if (!type.test(node.path(field))) {
            missing.add(field);
        }
    }

    private static Diagnostic invalidPayload(String toolCallId, String reason) {
        return new Diagnostic(ErrorCodes.CONFIRMATION_PAYLOAD_INVALID,
                "invalid guardrail_ask for toolCallId " + toolCallId + ": " + reason);
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    /**
     * wire 动作名 → SDK 动作。
     *
     * @param wire wire 动作名
     * @return SDK 动作；不认识时为空
     */
    static Optional<ToolConfirmation.ConfirmAction> actionOf(String wire) {
        return switch (wire) {
            case "allow" -> Optional.of(ToolConfirmation.ConfirmAction.RESUME);
            case "reject" -> Optional.of(ToolConfirmation.ConfirmAction.REJECT);
            case "cancel" -> Optional.of(ToolConfirmation.ConfirmAction.CANCEL);
            default -> Optional.empty();
        };
    }

    /**
     * collectMessageText。
     *
     * @param message JsonNode
     * @return collectMessageText
     */

    private Optional<String> collectMessageText(JsonNode message) {
        if (message == null || message.isMissingNode() || message.isNull()) {
            return Optional.empty();
        }
        return collectPartsText(message.path("parts"));
    }

    /**
     * collectArtifactText。
     *
     * @param artifact JsonNode
     * @return collectArtifactText
     */

    private Optional<String> collectArtifactText(JsonNode artifact) {
        if (artifact == null || artifact.isMissingNode()) {
            return Optional.empty();
        }
        return collectPartsText(artifact.path("parts"));
    }

    /**
     * Collects the final output carried by a complete Task's artifacts.
     *
     * @param task complete A2A Task node
     * @return concatenated artifact text, or empty when the Task has no textual artifact
     */
    private Optional<String> collectTaskArtifactText(JsonNode task) {
        JsonNode artifacts = task.path("artifacts");
        if (!artifacts.isArray()) {
            return Optional.empty();
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode artifact : artifacts) {
            if (artifact.path("metadata").has("agentEvent") || isControllerOutput(artifact)) {
                continue;
            }
            collectArtifactText(artifact).ifPresent(text::append);
        }
        return text.length() > 0 ? Optional.of(text.toString()) : Optional.empty();
    }

    private static boolean isControllerOutput(JsonNode artifact) {
        JsonNode parts = artifact.path("parts");
        if (!parts.isArray()) {
            return false;
        }
        for (JsonNode part : parts) {
            if ("controller_output".equals(part.path("data").path("type").asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * collectPartsText。
     *
     * @param parts JsonNode
     * @return collectPartsText
     */

    private Optional<String> collectPartsText(JsonNode parts) {
        if (parts == null || !parts.isArray()) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : parts) {
            // 标准 A2A Part 按字段名联合区分：TextPart = {text}，DataPart = {data}，FilePart = {file}。
            // 兼容旧 mock 形态：{kind:"text", text:"..."}。
            if (p.has("text")) {
                sb.append(p.path("text").asText(""));
            } else if (p.has("data")) {
                // Runtime ChunkMapper maps a structured QueryResponse result to DataPart. The confirmed
                // text contract is data.content; arbitrary data.text/data.message fields remain structured
                // business data and must not be guessed as InvocationSnapshot.outputText.
                JsonNode data = p.path("data");
                String text = data.path("content").asText("");
                if (!text.isEmpty()) {
                    sb.append(text);
                }
            } else {
                // 其他 Part 类型（如 FilePart）当前不参与文本提取，跳过。
                continue;
            }
        }
        return sb.length() > 0 ? Optional.of(sb.toString()) : Optional.empty();
    }

    /**
     * firstText。
     *
     * @param node JsonNode
     * @param fields String...
     * @return firstText
     */

    private static Optional<String> firstText(JsonNode node, String... fields) {
        for (String f : fields) {
            String v = node.path(f).asText(null);
            if (v != null && !v.isEmpty()) {
                return Optional.of(v);
            }
        }
        return Optional.empty();
    }

    /**
     * mapState。
     *
     * @param s String
     * @return mapState
     */

    private static Optional<TaskState> mapState(String s) {
        if (s == null) {
            return Optional.empty();
        }
        // 权威值为 TASK_STATE_* 大写带前缀（Feat-Func-009 §6.3 / 006 §3.3）；兼容小写过渡期形态。
        return Optional.of(switch (s) {
            case "TASK_STATE_SUBMITTED", "submitted" -> TaskState.SUBMITTED;
            case "TASK_STATE_WORKING", "working" -> TaskState.WORKING;
            case "TASK_STATE_INPUT_REQUIRED", "input-required" -> TaskState.INPUT_REQUIRED;
            case "TASK_STATE_COMPLETED", "completed" -> TaskState.COMPLETED;
            case "TASK_STATE_FAILED", "failed" -> TaskState.FAILED;
            case "TASK_STATE_CANCELED", "TASK_STATE_CANCELLED",
                    "canceled", "cancelled" -> TaskState.CANCELED;
            case "TASK_STATE_REJECTED", "rejected" -> TaskState.REJECTED;
            default -> TaskState.UNKNOWN;
        });
    }
}
