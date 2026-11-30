/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * AgentEnvExplorer 前端契约的 custom_rest 适配层：
 * 请求侧 input:{query} 对象解包为纯文本 + conversation_id 路径绑定 contextId；
 * 流侧把 A2A artifact（DataPart 携带的 rail custom 事件）解包为扁平 {event, content, data}
 * 经过可见性过滤后统一交给 FrontendResponseFormatter 封装；默认生成七字段 envelope{custom_rsp_data}。
 * 业务交互由 MOA 在输入与输出点记录，本适配器只负责协议转换。
 *
 * <p>入站 artifact 另有两类非 rail 形态（下游使用 versatile-adapter 封装）：
 * 运行时 {@code RemoteInvocationBatchCoordinator} 投影的远端 status/delegation 纯文本
 * （按 agentEvent 元数据分流，status 映射 task_* 事件）；远端透传的 env-explorer
 * {event,data} 报文原样透传进 custom_rsp_data（Shape4 仅裸主机行补 message 外层）。
 *
 * @since 0.1.0
 */
public final class MoaCustomRestAdapter implements CustomRestProtocolAdapter {
    private static final Logger LOGGER = LoggerFactory.getLogger(MoaCustomRestAdapter.class);

    private static final Map<TaskState, String> STATUS_EVENT_MAP = Map.of(
            TaskState.TASK_STATE_SUBMITTED, "task_submitted",
            TaskState.TASK_STATE_WORKING, "task_working",
            TaskState.TASK_STATE_COMPLETED, "task_completed",
            TaskState.TASK_STATE_INPUT_REQUIRED, "task_input_required",
            TaskState.TASK_STATE_AUTH_REQUIRED, "task_auth_required",
            TaskState.TASK_STATE_FAILED, "task_failed",
            TaskState.TASK_STATE_CANCELED, "task_canceled",
            TaskState.TASK_STATE_REJECTED, "task_rejected");
    // TASK_STATE_UNRECOGNIZED 不在表内：落兜底名（mapStatusToFlat="task_status"/
    // unwrapTaskToFlat="task_result"），前端 EventParser 只认 7 前端事件线名会忽略

    private final ObjectMapper objectMapper;
    private final MoaFrontendEventVisibilityPolicy visibilityPolicy;
    private final FrontendResponseFormatter formatter;
    private final Map<Context, java.util.Set<String>> localStreamTasks = Collections.synchronizedMap(new java.util
            .WeakHashMap<>());

    public MoaCustomRestAdapter(ObjectMapper objectMapper) {
        this(objectMapper, new DefaultFrontendResponseFormatter());
    }

    public MoaCustomRestAdapter(ObjectMapper objectMapper,
            FrontendResponseFormatter formatter) {
        this.objectMapper = objectMapper;
        this.formatter = java.util.Objects.requireNonNull(formatter);
        this.visibilityPolicy = new MoaFrontendEventVisibilityPolicy();
        LOGGER.info("[MOA-CUSTOM-REST] MoaCustomRestAdapter initialized");
    }

    @Override
    public A2ASendCommand toA2ARequest(Context context) {
        localStreamTasks.put(context, java.util.concurrent.ConcurrentHashMap.newKeySet());
        String conversationId = resolveConversationId(context);
        String inputText = resolveMessageText(context);

        Message message = Message.builder()
                .role(Message.Role.ROLE_USER)
                .parts(new TextPart(inputText))
                .messageId(UUID.randomUUID().toString())
                .contextId(conversationId)
                .build();

        // 保留 body/headers/query/path_variables 四类入口字段。
        // 下游 versatile 侧 VersatileRequestExtractor 从 ServeRequest.metadata 的
        // body/headers/query 抽取远端请求（query 参数 type/workspace_id 等），
        // 缺 query 时下游出站 422（detail loc=["query",...]）。
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("body", context.body());
        metadata.put("headers", flatten(context.headers()));
        metadata.put("query", flatten(context.queryParams()));
        metadata.put("path_variables", context.pathVariables());

        MessageSendParams params = MessageSendParams.builder()
                .message(message)
                .metadata(metadata)
                .build();

        boolean streaming = resolveStream(context);
        LOGGER.debug("[MOA-CUSTOM-REST] Mapped request to A2A: streaming={}", streaming);
        return new A2ASendCommand(params, streaming);
    }

    @Override
    public Object fromA2ATask(Task task, Context context) {
        Map<String, Object> flatData = unwrapTaskToFlat(task);
        return present(context, flatData, new Presentation(task.metadata(), true, "", null)).body();
    }

    @Override
    public SseEvent fromA2AStreamEvent(StreamingEventKind event, Context context) {
        String sseType = detectEventType(event);
        Map<String, Object> flatData = visibilityPolicy.filter(event, unwrapToFlat(event),
                localStreamTasks.computeIfAbsent(context, ignored -> java.util.concurrent.ConcurrentHashMap
                        .newKeySet()));
        LOGGER.debug("[MOA-CUSTOM-REST] Stream event: type={}, sseType={}",
                event.getClass().getSimpleName(), sseType);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (event instanceof TaskArtifactUpdateEvent update) {
            if (update.artifact() != null && update.artifact().metadata() != null) {
                metadata.putAll(update.artifact().metadata());
            }
            metadata.put("append", update.append());
            metadata.put("lastChunk", update.lastChunk());
        } else if (event instanceof TaskStatusUpdateEvent update) {
            if (update.metadata() != null) {
                metadata.putAll(update.metadata());
            }
        } else if (event instanceof Task task) {
            if (task.metadata() != null) {
                metadata.putAll(task.metadata());
            }
        } else {
            LOGGER.debug("[MOA-CUSTOM-REST] Stream event has no task metadata: {}", sseType);
        }
        var response = present(context, flatData, new Presentation(metadata, true, "", sseType));
        return new SseEvent(response.sseType(), response.body());
    }

    @Override
    public Object fromError(CustomRestError error, Context context) {
        LOGGER.error("[MOA-CUSTOM-REST] Non-stream error: httpStatus={}", error.httpStatus());
        return present(context, errorFlat(error), new Presentation(Map.of(), false, error.message(), null)).body();
    }

    @Override
    public SseEvent fromStreamError(CustomRestError error, Context context) {
        LOGGER.error("[MOA-CUSTOM-REST] Stream error: httpStatus={}", error.httpStatus());
        var response = present(context, errorFlat(error),
                new Presentation(Map.of(), false, error.message(), "error"));
        return new SseEvent(response.sseType(), response.body());
    }

    private static Map<String, Object> errorFlat(CustomRestError error) {
        Map<String, Object> flatData = new LinkedHashMap<>();
        flatData.put("event", "error");
        flatData.put("content", error.message());
        flatData.put("data", Map.of("httpStatus", error.httpStatus(), "code", error.code()));
        return flatData;
    }

    private record Presentation(Map<String, Object> metadata, boolean success,
            String error, String sseType) { }

    private FrontendResponseFormatter.Response present(Context context, Map<String, Object> flat,
            Presentation presentation) {
        Map<String, Object> metadata = presentation.metadata();
        var output = com.moaagent.agent.interaction.OutputEvent.fromPayload(flat);
        var response = java.util.Objects.requireNonNull(formatter.format(new FrontendResponseFormatter.Request(
                output, presentation.success(), presentation.error(), presentation.sseType(), metadata, context)),
                "Missing formatted response");
        return response;
    }

    private Map<String, Object> unwrapToFlat(StreamingEventKind event) {
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return unwrapArtifactToFlat(artifact);
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return mapStatusToFlat(status);
        }
        if (event instanceof Task task) {
            return unwrapTaskToFlat(task);
        }
        LOGGER.warn("[MOA-CUSTOM-REST] Unknown StreamingEventKind type: {}", event.getClass().getName());
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", "unknown");
        flat.put("content", "");
        return flat;
    }

    /**
     * artifact.parts 的 DataPart.data 序列化后按 Shape1（type=custom, payload={event,...}）解包。
     *
     * @param artifactEvent 待投影的运行时产物更新事件
     * @return 已规范化为前端事件字段的产物内容
     */
    private Map<String, Object> unwrapArtifactToFlat(TaskArtifactUpdateEvent artifactEvent) {
        Artifact artifact = artifactEvent.artifact();
        if (artifact == null || artifact.parts() == null || artifact.parts().isEmpty()) {
            return Map.of("event", "artifact_empty", "content", "");
        }

        // 远端投影 artifact 优先按 agentEvent 元数据分流（status/delegation 均为纯文本
        // TextPart，不能走 JSON 解析），output 内容型落通用解析
        Map<String, Object> projected = remoteProjectionToFlat(artifact);
        if (!projected.isEmpty()) {
            return projected;
        }

        String dataPartJson = extractDataPartJson(artifact);
        if (!dataPartJson.isEmpty()) {
            Map<String, Object> parsed = parseArtifactJsonEnvelope(dataPartJson);
            if (!parsed.isEmpty()) {
                return parsed;
            }
            Map<String, Object> flat = new LinkedHashMap<>();
            flat.put("event", "summary");
            flat.put("content", dataPartJson);
            return flat;
        }

        // 无 DataPart 时回落 TextPart 拼接（远端透传内容行 + 防御路径）
        String text = artifactText(artifact);
        if (text.isEmpty()) {
            return Map.of("event", "artifact_empty", "content", "");
        }
        Map<String, Object> parsed = parseArtifactJsonEnvelope(text);
        if (!parsed.isEmpty()) {
            return parsed;
        }
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", "summary");
        flat.put("content", text);
        return flat;
    }

    /**
     * RemoteInvocationBatchCoordinator 把远端 A2A 流投影为本地 artifact 时打上的
     * agentEvent 元数据（{@link RemoteAgentCaller#AGENT_EVENT_METADATA}）分流：
     * status=远端 TaskStatusUpdate 投影（TextPart 是状态名或中断消息纯文本——下游换
     * versatile-adapter 封装后的常态形态），直接映射 task_* 事件，不当 JSON 解析；
     * delegation=委派播报文本；output=远端内容，返回空映射后走通用 JSON/文本解析。
     *
     * @param artifact artifact
     * @return {@code Map<String,Object>}
     */
    private static Map<String, Object> remoteProjectionToFlat(Artifact artifact) {
        Object eventMeta = artifact.metadata() == null
                ? null
                : artifact.metadata().get(RemoteAgentCaller.AGENT_EVENT_METADATA);
        if (!(eventMeta instanceof Map<?, ?> projection)) {
            return Map.of();
        }
        if ("status".equals(projection.get("type"))) {
            return statusProjectionToFlat(projection, artifactText(artifact));
        }
        if ("delegation".equals(projection.get("type"))) {
            Map<String, Object> flat = new LinkedHashMap<>();
            flat.put("event", "summary");
            flat.put("content", artifactText(artifact));
            return flat;
        }
        return Map.of();
    }

    /**
     * 状态投影：agentEvent.state（submitted/working/input_required…）映射 task_* 事件；状态词本体不重复进 content。
     *
     * @param projection 运行时附加的远端状态投影元数据
     * @param text 待解析或展示的原始文本
     * @return 对应的任务状态事件；投影无效时为空映射
     */
    private static Map<String, Object> statusProjectionToFlat(Map<?, ?> projection, String text) {
        if (!(projection.get("state") instanceof String stateName)) {
            return Map.of();
        }
        TaskState taskState = null;
        for (TaskState candidate : TaskState.values()) {
            if (candidate.name().replaceFirst("^TASK_STATE_", "").equalsIgnoreCase(stateName)) {
                taskState = candidate;
                break;
            }
        }
        if (taskState == null) {
            return Map.of();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", taskState.name());
        if (projection.get("source") instanceof Map<?, ?> source && source.get("taskId") != null) {
            data.put("taskId", String.valueOf(source.get("taskId")));
        }
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", STATUS_EVENT_MAP.getOrDefault(taskState, "task_status"));
        flat.put("content", stateName.equalsIgnoreCase(text) ? "" : text);
        flat.put("data", data);
        return flat;
    }

    /**
     * artifact 内 TextPart 文本拼接（远端投影与透传内容行均为纯 TextPart 形态）。
     *
     * @param artifact 包含文本片段的运行时产物
     * @return 按片段顺序拼接的文本，无文本片段时为空字符串
     */
    private static String artifactText(Artifact artifact) {
        StringBuilder text = new StringBuilder();
        for (Part<?> part : artifact.parts()) {
            if (part instanceof TextPart textPart && textPart.text() != null) {
                text.append(textPart.text());
            }
        }
        return text.toString();
    }

    private String extractDataPartJson(Artifact artifact) {
        for (Part<?> part : artifact.parts()) {
            if (part instanceof DataPart dataPart && dataPart.data() != null) {
                try {
                    return objectMapper.writeValueAsString(dataPart.data());
                } catch (JsonProcessingException e) {
                    LOGGER.warn("[MOA-CUSTOM-REST] Failed to serialize DataPart data: errorType={}", e.getClass()
                            .getSimpleName());
                }
            }
        }
        return "";
    }

    private static Map<String, Object> customPayload(String type, Map<?, ?> payloadMap) {
        Map<String, Object> flat = new LinkedHashMap<>();
        Object eventVal = payloadMap.get("event");
        flat.put("event", eventVal != null ? String.valueOf(eventVal) : type);
        flat.put("content", payloadMap.get("content") == null ? "" : payloadMap.get("content"));
        if (payloadMap.get("data") != null) {
            flat.put("data", payloadMap.get("data"));
        }
        copyIfPresent(flat, payloadMap, "tool", "interrupt_id", "timestamp",
                "conversation_id", "index", "questions", "stage_kind", "phase", "revision", "formal",
                "skill_protocol", "execution_id", com.moaagent.agent.interaction.OutputEvent.SEMANTIC_TYPE_KEY);
        return flat;
    }

    /**
     * 三种 JSON shape：custom payload（type+payload）/ 已扁平（event 顶层）/ 其它 type 兜底。
     *
     * @param text 待解析或展示的原始文本
     * @return 已解包的事件字段；无法识别时为空映射
     */
    private Map<String, Object> parseArtifactJsonEnvelope(String text) {
        try {
            Map<String, Object> parsed = objectMapper.readValue(text,
                    new TypeReference<Map<String, Object>>() {
                    });

            Object type = parsed.get("type");
            Object payload = parsed.get("payload");

            // Shape 1: {type:"custom", payload:{event, content, data, ...}}——rail 事件正身
            if (type instanceof String typeName && payload instanceof Map<?, ?> payloadMap) {
                return customPayload(typeName, payloadMap);
            }

            // Shape 2: {event, data} 报文（远端内容行 event=message/end + data=主机行）——
            // 正是前端 custom_rsp_data 契约形态，原样透传（含 event=end data={}）
            if (parsed.containsKey("event")) {
                return new LinkedHashMap<>(parsed);
            }

            // Shape 4: env-explorer/versatile 主机 SSE 行（裸形态，无外层 event）——
            // 包装为 {event:"message", data:<主机行>} 对齐前端契约
            if (hasNodeMarker(parsed)) {
                return wrapVersatileLine(parsed);
            }

            // Shape 3: 框架内建事件（llm_output/llm_reasoning/answer…）——type 即事件名
            if (type instanceof String typeName && !typeName.isEmpty()) {
                Map<String, Object> flat = new LinkedHashMap<>();
                flat.put("event", typeName);
                flat.put("content", text);
                return flat;
            }
        } catch (JsonProcessingException ex) {
            // 纯文本 artifact 是运行时投影（状态名/委派播报）与部分远端透传的常态形态，
            // 落 summary 兜底即可，不再按错误信号刷 WARN
            LOGGER.debug("[MOA-CUSTOM-REST] Artifact text is not JSON, falling back to summary");
        }
        return Collections.emptyMap();
    }

    /**
     * env-explorer/versatile 主机 SSE 行（node_type/node_name + text/summary）的裸形态
     * 包装为前端契约的 {@code {event:"message", data:<主机行>}}——{event,data} 包装
     * 形态由 Shape2 原样透传，仅裸行需要补 event 外层。
     *
     * @param node node
     * @return {@code Map<String,Object>}
     */
    private static Map<String, Object> wrapVersatileLine(Map<String, Object> node) {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", "message");
        flat.put("data", node);
        return flat;
    }

    private static boolean hasNodeMarker(Map<?, ?> node) {
        return node.containsKey("node_type") || node.containsKey("node_name");
    }

    private Map<String, Object> mapStatusToFlat(TaskStatusUpdateEvent statusEvent) {
        String eventName = STATUS_EVENT_MAP.getOrDefault(statusEvent.status().state(), "task_status");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", statusEvent.status().state().name());
        data.put("taskId", statusEvent.taskId());

        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", eventName);
        flat.put("content", "");
        flat.put("data", data);
        return flat;
    }

    /**
     * 阻塞路径（stream:false，fromA2ATask）：终答文本按计划裁剪不回传（参考实现的
     * extractLastAgentText 未移植）——本 spike 前端契约只走 SSE 流式路径，所有已规划
     * 消费方（FE S1-S4 IT 与前端 SSETransport）均 stream:true。Task 8 README 已登记该裁剪。
     *
     * @param task task
     * @return {@code Map<String,Object>}
     */
    private Map<String, Object> unwrapTaskToFlat(Task task) {
        String eventName = task.status() != null && task.status().state() != null
                ? STATUS_EVENT_MAP.getOrDefault(task.status().state(), "task_result") : "task_result";

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", task.id());
        data.put("contextId", task.contextId());

        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("event", eventName);
        flat.put("content", "");
        flat.put("data", data);
        return flat;
    }

    private static String detectEventType(StreamingEventKind event) {
        if (event instanceof TaskStatusUpdateEvent status && status.isFinalOrInterrupted()) {
            return status.status().state().isInterrupted() ? "interrupt" : "final";
        }
        if (event instanceof Task task && task.status() != null && task.status().state() != null
                && (task.status().state().isFinal() || task.status().state().isInterrupted())) {
            return task.status().state().isInterrupted() ? "interrupt" : "final";
        }
        return "chunk";
    }


    private static String resolveConversationId(Context context) {
        String pathConvId = context.pathVariables().get("conversation_id");
        if (pathConvId != null && !pathConvId.isBlank()) {
            return pathConvId;
        }
        Object bodyConvId = context.body().get("conversation_id");
        if (bodyConvId instanceof String s && !s.isBlank()) {
            return s;
        }
        return pathConvId != null ? pathConvId : "";
    }

    /**
     * input/query/message 别名 → 纯文本；input 为 Map 时取 input.query（前端 buildRequest 发对象）。
     *
     * @param context 当前 HTTP 请求及会话上下文
     * @return 按输入别名优先级提取的用户文本
     */
    private String resolveMessageText(Context context) {
        Object input = context.body().get("input");
        Object query = context.body().get("query");
        Object msg = context.body().get("message");
        Object source = input != null ? input : query != null ? query : msg;
        if (source == null) {
            LOGGER.warn("[MOA-CUSTOM-REST] No input/query/message in body");
            return "";
        }
        if (source instanceof String text) {
            return text;
        }
        if (source instanceof Map<?, ?> map && map.get("query") != null && !map.containsKey("intent")) {
            return String.valueOf(map.get("query"));
        }
        try {
            return objectMapper.writeValueAsString(source);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("message serialization failed", ex);
        }
    }

    private static boolean resolveStream(Context context) {
        Object stream = context.body().get("stream");
        if (stream instanceof Boolean b) {
            return b;
        }
        if (stream instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s);
        }
        return true;
    }

    private static void copyIfPresent(Map<String, Object> target, Map<?, ?> source,
            String... keys) {
        for (String key : keys) {
            if (source.containsKey(key) && source.get(key) != null) {
                target.put(key, source.get(key));
            }
        }
    }

    /**
     * 多值 header/query 规范化（单值取首个，多值保留 List，空表归空串）。
     *
     * @param source 待规范化的多值请求头或查询参数
     * @return 规范化后的参数映射，单值为字符串，多值保留列表
     */
    private static Map<String, Object> flatten(Map<String, List<String>> source) {
        Map<String, Object> flattened = new LinkedHashMap<>();
        source.forEach((key, values) -> {
            if (values == null || values.isEmpty()) {
                flattened.put(key, "");
            } else if (values.size() == 1) {
                flattened.put(key, values.get(0));
            } else {
                flattened.put(key, values);
            }
        });
        return flattened;
    }
}
