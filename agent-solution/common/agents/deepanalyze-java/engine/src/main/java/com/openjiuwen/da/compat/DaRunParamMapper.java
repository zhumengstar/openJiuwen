/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * DA 运行参数映射器：DA run-stream 入体 -&gt; runtime ServeRequest。
 *
 * <p>映射契约见 L2 §2.11：sessionId-&gt;conversationId；input/mediaIds-&gt;用户消息
 * （媒体信封 JSON 形态，元数据 enrichment 待共享 PG Repo 前置）；agentType/maxTurns/
 * scopeKbIds/mediaIds/toolsOverride 经 metadata（da.run.* 键）透传至任务上下文。
 * 校验语义与 DA 同源：sessionId 缺失或 input 与 mediaIds 均空即 400。</p>
 *
 * @since 0.1.1
 */
public class DaRunParamMapper {
    /** metadata 键：DA 任务 id。 */
    public static final String META_TASK_ID = "da.run.task_id";

    /** metadata 键：agentType。 */
    public static final String META_AGENT_TYPE = "da.run.agent_type";

    /** metadata 键：每请求轮次上限。 */
    public static final String META_MAX_TURNS = "da.run.max_turns";

    /** metadata 键：知识库范围 id 列表。 */
    public static final String META_SCOPE_KB_IDS = "da.run.scope_kb_ids";

    /** metadata 键：联网开关（scope.webSearch，只在请求显式给出布尔值时写入）。 */
    public static final String META_SCOPE_WEB_SEARCH = "da.run.scope_web_search";

    /** metadata 键：请求租户 id（X-Da-Tenant-Id，缺省 default-user）。 */
    public static final String META_TENANT_ID = "da.run.tenant_id";

    /** metadata 键：媒体 id 列表。 */
    public static final String META_MEDIA_IDS = "da.run.media_ids";

    /** metadata 键：工具清单覆盖。 */
    public static final String META_TOOLS_OVERRIDE = "da.run.tools_override";

    /** FEAT-069 R1：团队标识（装配解析唯一键）。 */
    public static final String META_TEAM_ID = "da.run.team_id";

    /** FEAT-069 R1：settings 引用标识（一期透传占位）。 */
    public static final String META_SETTINGS_REF = "da.run.settings_ref";

    /** 运行时配置快照（Remote 缺口定案：MCP/hooks 用户动态配置随载荷传入）。 */
    public static final String META_RUNTIME_CONFIG = "da.run.runtime_config";

    /** FEAT-069 R1：会话记忆引用标识（一期透传占位）。 */
    public static final String META_SESSION_MEMORY_REF = "da.run.session_memory_ref";

    /** metadata 键：会话记忆文本（共享 PG session_memory 读入，DA 同源非关键路径）。 */
    public static final String META_SESSION_MEMORY = "da.run.session_memory";

    /** metadata 键：中断回答续跑标记。 */
    public static final String META_CONTINUATION = "da.run.continuation";

    /** metadata 键：取消后清理挂起中断的续跑（不对外推事件，模型调用前直接收尾）。 */
    public static final String META_CANCEL_DRAIN = "da.run.cancel_drain";

    /** 缺省 agentType（DA 同源）。 */
    public static final String DEFAULT_AGENT_TYPE = "general";

    /** 回答续跑沿用的请求级元数据键（工具上下文的租户、知识库范围、联网开关）。 */
    private static final List<String> CONTINUATION_CARRIED_KEYS =
            List.of(META_TENANT_ID, META_SCOPE_KB_IDS, META_SCOPE_WEB_SEARCH, META_RUNTIME_CONFIG);

    private static final String VALIDATION_MESSAGE = "sessionId and input (or mediaIds) are required";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private boolean isSessionContextNoteEnabled = true;

    private java.time.Clock clock = java.time.Clock.systemDefaultZone();

    /**
     * 设置是否在用户消息末尾附会话信息（缺省开）。
     *
     * @param enabled true 为附加
     */
    public void setSessionContextNoteEnabled(boolean enabled) {
        this.isSessionContextNoteEnabled = enabled;
    }

    // 测试固定时间用
    void setClock(java.time.Clock clock) {
        this.clock = clock;
    }

    /**
     * 从首轮请求元数据中取出续跑要沿用的键。
     *
     * @param metadata 首轮 ServeRequest 元数据
     * @return 沿用子集
     */
    public static Map<String, Object> carriedForContinuation(Map<String, Object> metadata) {
        Map<String, Object> carried = new LinkedHashMap<>();
        for (String key : CONTINUATION_CARRIED_KEYS) {
            if (metadata != null && metadata.get(key) != null) {
                carried.put(key, metadata.get(key));
            }
        }
        return carried;
    }

    /**
     * 校验并映射为 ServeRequest（无媒体元数据解析器：媒体信封只带 mediaId）。
     *
     * @param body DA run-stream 入体
     * @param taskId 宿主生成的任务 id
     * @return ServeRequest（conversationId/messages/metadata 就绪）
     */
    public ServeRequest toServeRequest(DaRunRequest body, String taskId) {
        return toServeRequest(body, taskId, mediaId -> Optional.empty());
    }

    /**
     * 校验并映射为 ServeRequest。
     *
     * <p>媒体信封形态与 DA 同源：resolver 命中时条目为
     * {mediaId, mimeType, fileName, size}；resolver 未命中（返回空）时条目退化
     * 为 {mediaId}（媒体数据面未配置口径，见 L2）；resolver 抛
     * DaCompatValidationException 即 DA 同源 400 "Media file not found"。</p>
     *
     * @param body DA run-stream 入体
     * @param taskId 宿主生成的任务 id
     * @param mediaResolver 媒体元数据解析器（mediaId 到 meta）
     * @return ServeRequest（conversationId/messages/metadata 就绪）
     */
    public ServeRequest toServeRequest(DaRunRequest body, String taskId,
            Function<String, Optional<DaMediaStore.DaMediaMeta>> mediaResolver) {
        validate(body);
        ServeRequest request = new ServeRequest();
        request.setConversationId(body.sessionId());
        Map<String, Object> userMessage = new LinkedHashMap<>();
        userMessage.put("role", "user");
        userMessage.put("content", buildMessageContent(body, mediaResolver));
        request.setMessages(List.of(userMessage));
        request.setMetadata(buildMetadata(body, taskId));
        return request;
    }

    /**
     * 入体校验（DA 同源：sessionId 缺失或 input 与 mediaIds 均空即 400）。
     *
     * @param body DA run-stream 入体
     */
    public void validate(DaRunRequest body) {
        if (body == null || body.sessionId() == null || body.sessionId().isBlank()) {
            throw new DaCompatValidationException(VALIDATION_MESSAGE);
        }
        boolean isInputBlank = body.input() == null || body.input().isBlank();
        boolean isMediaEmpty = body.mediaIds() == null || body.mediaIds().isEmpty();
        if (isInputBlank && isMediaEmpty) {
            throw new DaCompatValidationException(VALIDATION_MESSAGE);
        }
    }

    /**
     * 解析 DA scope 双形态为 kbId 列表（kbIds 优先，knowledgeBases[].kbId/id 兜底，DA 同源）。
     *
     * @param scope DA scope 对象（可为空）
     * @return kbId 列表（非空字符串）
     */
    public List<String> resolveScopeKbIds(Map<String, Object> scope) {
        if (scope == null) {
            return List.of();
        }
        if (scope.get("kbIds") instanceof List<?> kbIds) {
            return filterIds(kbIds);
        }
        if (scope.get("knowledgeBases") instanceof List<?> knowledgeBases) {
            return extractKbIds(knowledgeBases);
        }
        return List.of();
    }

    private List<String> extractKbIds(List<?> knowledgeBases) {
        List<String> ids = new ArrayList<>();
        for (Object item : knowledgeBases) {
            if (item instanceof Map<?, ?> map) {
                // DA 同源：kbId 为字符串时优先（含空串后过滤），否则回退 id
                if (map.get("kbId") instanceof String) {
                    addIfPresent(ids, map.get("kbId"));
                } else {
                    addIfPresent(ids, map.get("id"));
                }
            }
        }
        return ids;
    }

    private void addIfPresent(List<String> ids, Object id) {
        if (id instanceof String text && !text.isEmpty()) {
            ids.add(text);
        }
    }

    /**
     * 解析 agentType（空白回落 general）。
     *
     * @param body DA run-stream 入体
     * @return agentType
     */
    public String resolveAgentType(DaRunRequest body) {
        return body.agentType() == null || body.agentType().isBlank() ? DEFAULT_AGENT_TYPE : body.agentType();
    }

    private String buildMessageContent(DaRunRequest body,
            Function<String, Optional<DaMediaStore.DaMediaMeta>> mediaResolver) {
        String note = sessionContextNote(body);
        if (body.mediaIds() == null || body.mediaIds().isEmpty()) {
            return body.input() + note;
        }
        List<Map<String, Object>> media = new ArrayList<>();
        for (String mediaId : body.mediaIds()) {
            Optional<DaMediaStore.DaMediaMeta> meta = mediaResolver.apply(mediaId);
            if (meta.isPresent()) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("mediaId", meta.get().mediaId());
                ref.put("mimeType", meta.get().mimeType());
                ref.put("fileName", meta.get().fileName());
                ref.put("size", meta.get().size());
                media.add(ref);
            } else {
                media.add(Map.of("mediaId", mediaId));
            }
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("text", (body.input() == null ? "" : body.input()) + note);
        envelope.put("media", media);
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException failure) {
            throw new DaCompatValidationException("media envelope serialization failed: " + failure.getMessage());
        }
    }

    // 附在用户消息末尾的会话信息（会话 ID、已选知识库、联网、本地时间）。缺了它模型会编造 kbId、
    // cron“在当前会话继续”填不了 sessionId、附件拼不出 session-media 引用、定时任务按 UTC 写表达式
    String sessionContextNote(DaRunRequest body) {
        if (!isSessionContextNoteEnabled) {
            return "";
        }
        List<String> kbIds = resolveScopeKbIds(body.scope());
        Object web = body.scope() == null ? null : body.scope().get("webSearch");
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(clock);
        return "\n\n[会话信息（系统附加，调用工具时使用，不必向用户复述）]\n- 会话 ID：" + body.sessionId()
                + (kbIds.isEmpty() ? "\n- 本会话未选知识库（知识库类工具不可用）"
                        : "\n- 本会话已选知识库 kbId：" + String.join("、", kbIds) + "（需要 kbId 参数时直接用这些）")
                + (web instanceof Boolean on ? (on ? "\n- 联网：已开启" : "\n- 联网：已关闭") : "")
                + "\n- 当前时间：" + now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm EEEE",
                        java.util.Locale.CHINA)) + "（" + now.getZone().getId() + "；定时任务的 schedule 按这个时区写）"
                + (body.mediaIds() == null || body.mediaIds().isEmpty() ? "" : "\n- 本条消息的附件可写成 session-media://"
                        + body.sessionId() + "/<mediaId> 交给 image_analysis")
                + DaDocStatsRenderer.render(body.scope());
    }

    private Map<String, Object> buildMetadata(DaRunRequest body, String taskId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_TASK_ID, taskId);
        metadata.put(META_AGENT_TYPE, resolveAgentType(body));
        if (body.maxTurns() != null) {
            metadata.put(META_MAX_TURNS, body.maxTurns());
        }
        List<String> scopeKbIds = resolveScopeKbIds(body.scope());
        if (!scopeKbIds.isEmpty()) {
            metadata.put(META_SCOPE_KB_IDS, scopeKbIds);
        }
        if (body.scope() != null && body.scope().get("webSearch") instanceof Boolean webSearch) {
            metadata.put(META_SCOPE_WEB_SEARCH, webSearch);
        }
        if (body.mediaIds() != null && !body.mediaIds().isEmpty()) {
            metadata.put(META_MEDIA_IDS, body.mediaIds());
        }
        if (body.toolsOverride() != null && !body.toolsOverride().isEmpty()) {
            metadata.put(META_TOOLS_OVERRIDE, body.toolsOverride());
        }
        // FEAT-069 R1：teamId 装配解析；settingsRef/sessionMemoryRef 一期透传占位
        if (body.teamId() != null && !body.teamId().isBlank()) {
            metadata.put(META_TEAM_ID, body.teamId());
        }
        if (body.settingsRef() != null && !body.settingsRef().isBlank()) {
            metadata.put(META_SETTINGS_REF, body.settingsRef());
        }
        if (body.sessionMemoryRef() != null && !body.sessionMemoryRef().isBlank()) {
            metadata.put(META_SESSION_MEMORY_REF, body.sessionMemoryRef());
        }
        if (body.runtimeConfig() != null) {
            // 版本门禁:不识别的协议版本按校验错误拒绝,不静默忽略
            if (body.runtimeConfig().version() == null
                    || body.runtimeConfig().version() != DaRuntimeConfig.SUPPORTED_VERSION) {
                throw new DaCompatValidationException("runtimeConfig.version unsupported");
            }
            metadata.put(META_RUNTIME_CONFIG, body.runtimeConfig());
        }
        return metadata;
    }

    private List<String> filterIds(List<?> rawIds) {
        List<String> ids = new ArrayList<>();
        for (Object rawId : rawIds) {
            if (rawId instanceof String text && !text.isEmpty()) {
                ids.add(text);
            }
        }
        return ids;
    }
}
