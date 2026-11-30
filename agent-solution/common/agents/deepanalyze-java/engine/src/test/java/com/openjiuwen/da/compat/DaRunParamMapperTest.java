/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * DaRunParamMapper 单测：DA 同源校验、消息信封、metadata 透传、scope 双形态解析。
 *
 * @since 0.1.1
 */
class DaRunParamMapperTest {
    private final DaRunParamMapper mapper = plainMapper();

    private static DaRunParamMapper plainMapper() {
        DaRunParamMapper plain = new DaRunParamMapper();
        plain.setSessionContextNoteEnabled(false);
        return plain;
    }

    @Test
    void toServeRequest_scopeWebSearchFalse_carriedInMetadata() {
        // Given
        DaRunRequest body = new DaRunRequest("s1", "hi", null, null, null,
                Map.of("kbIds", List.of("kb-1"), "webSearch", false), null);
        // When
        ServeRequest request = mapper.toServeRequest(body, "t1");
        // Then
        assertThat(request.getMetadata()).containsEntry(DaRunParamMapper.META_SCOPE_WEB_SEARCH, false)
                .containsEntry(DaRunParamMapper.META_SCOPE_KB_IDS, List.of("kb-1"));
    }

    @Test
    void toServeRequest_scopeWithoutWebSearch_keyAbsent() {
        // Given：未显式给出时不写键（下游按 DA 口径缺省打开）
        DaRunRequest body = new DaRunRequest("s1", "hi", null, null, null, Map.of("kbIds", List.of("kb-1")), null);
        // When / Then
        assertThat(mapper.toServeRequest(body, "t1").getMetadata())
                .doesNotContainKey(DaRunParamMapper.META_SCOPE_WEB_SEARCH);
    }

    @Test
    void carriedForContinuation_keepsTenantScopeAndWebSwitchOnly() {
        // Given
        Map<String, Object> first = Map.of(DaRunParamMapper.META_TENANT_ID, "tenant-a",
                DaRunParamMapper.META_SCOPE_KB_IDS, List.of("kb-1"), DaRunParamMapper.META_SCOPE_WEB_SEARCH, false,
                DaRunParamMapper.META_TASK_ID, "t1");
        // When / Then
        assertThat(DaRunParamMapper.carriedForContinuation(first)).containsOnlyKeys(
                DaRunParamMapper.META_TENANT_ID, DaRunParamMapper.META_SCOPE_KB_IDS,
                DaRunParamMapper.META_SCOPE_WEB_SEARCH);
    }

    // 用户消息末尾附会话信息：模型不知道会话 ID、已选知识库与本地时区
    @Test
    void note_listsSessionKbWebAndLocalTime() {
        DaRunParamMapper noted = new DaRunParamMapper();
        noted.setClock(Clock.fixed(Instant.parse("2026-10-20T02:45:00Z"), ZoneId.of("Asia/Shanghai")));
        DaRunRequest body = new DaRunRequest("sess-1", "问题", null, null, null,
                Map.of("knowledgeBases", List.of(Map.of("kbId", "kb-1")), "webSearch", false), null);
        String content = String.valueOf(noted.toServeRequest(body, "t1").getMessages().get(0).get("content"));
        assertThat(content).startsWith("问题\n\n[会话信息").contains("会话 ID：sess-1").contains("kbId：kb-1")
                .contains("联网：已关闭").contains("2026-10-20 10:45").contains("Asia/Shanghai");
    }

    @Test
    void note_withoutKbScope_saysKbToolsUnavailable() {
        DaRunRequest body = new DaRunRequest("sess-2", "问题", null, null, null, null, null);
        assertThat(new DaRunParamMapper().sessionContextNote(body)).contains("未选知识库").doesNotContain("联网");
    }

    @Test
    void note_disabled_keepsInputAsIs() {
        DaRunRequest body = new DaRunRequest("sess-3", "问题", null, null, null, null, null);
        assertThat(mapper.toServeRequest(body, "t1").getMessages().get(0).get("content")).isEqualTo("问题");
    }

    @Test
    void note_withoutDocStats_preservesLegacyOutput() {
        DaRunParamMapper noted = new DaRunParamMapper();
        noted.setClock(Clock.fixed(Instant.parse("2026-10-20T02:45:00Z"), ZoneId.of("Asia/Shanghai")));
        Map<String, Object> scope = Map.of("knowledgeBases",
                List.of(Map.of("kbId", "kb-1", "mode", "all")), "webSearch", false);
        DaRunRequest body = new DaRunRequest("sess-legacy", "问题", null, null, null, scope, null);
        assertThat(noted.sessionContextNote(body)).isEqualTo("\n\n[会话信息（系统附加，调用工具时使用，不必向用户复述）]\n"
                + "- 会话 ID：sess-legacy\n"
                + "- 本会话已选知识库 kbId：kb-1（需要 kbId 参数时直接用这些）\n"
                + "- 联网：已关闭\n"
                + "- 当前时间：2026-10-20 10:45 星期二（Asia/Shanghai；定时任务的 schedule 按这个时区写）");
    }

    @Test
    void note_withDocStats_appendsKnowledgeBaseStatus() {
        Map<String, Object> change = Map.of("previousCapturedAt", "2026-10-29T06:20:00.000Z", "changed", false,
                "selectionChanged", false, "updatedCount", 0, "netCountDelta", 0,
                "updatedDocuments", List.of(), "truncated", false);
        Map<String, Object> stats = Map.of("version", 1, "total", 1, "ready", 1, "notReady", 0, "error", 0,
                "maxUpdatedAt", "2026-10-29T06:39:00.000Z", "capturedAt", "2026-10-29T06:40:00.000Z",
                "change", change);
        Map<String, Object> scope = Map.of("knowledgeBases",
                List.of(Map.of("kbId", "kb-1", "mode", "all", "docStats", stats)));
        DaRunRequest body = new DaRunRequest("sess-stats", "问题", null, null, null, scope, null);
        assertThat(new DaRunParamMapper().sessionContextNote(body))
                .contains("- 知识库 kb-1（全部文档）：共 1 篇，就绪 1，未就绪 0，失败 0")
                .doesNotContain("此前的知识库查询结果可能已过期");
    }

    @Test
    void note_malformedDocStats_keepsRunAndLegacyNote() {
        Map<String, Object> scope = Map.of("knowledgeBases", List.of(
                Map.of("kbId", "kb-1", "mode", "all", "docStats", Map.of("version", 1, "total", "bad"))));
        DaRunRequest body = new DaRunRequest("sess-invalid", "问题", null, null, null, scope, null);
        assertThat(new DaRunParamMapper().sessionContextNote(body))
                .contains("- 会话 ID：sess-invalid", "本会话已选知识库 kbId：kb-1", "当前时间：")
                .doesNotContain("共 bad 篇");
    }

    @Test
    void toServeRequest_missingSessionId_throwsValidation() {
        // Given / When / Then
        DaRunRequest body = new DaRunRequest(null, "hi", null, null, null, null, null);
        assertThatThrownBy(() -> mapper.toServeRequest(body, "t1"))
                .isInstanceOf(DaCompatValidationException.class)
                .hasMessageContaining("sessionId and input (or mediaIds) are required");
    }

    @Test
    void toServeRequest_blankInputAndNoMedia_throwsValidation() {
        // Given / When / Then
        DaRunRequest body = new DaRunRequest("s1", "  ", List.of(), null, null, null, null);
        assertThatThrownBy(() -> mapper.toServeRequest(body, "t1"))
                .isInstanceOf(DaCompatValidationException.class);
    }

    @Test
    void toServeRequest_plainInput_mapsConversationAndMessage() {
        // Given
        DaRunRequest body = new DaRunRequest("s1", "分析一下", null, null, null, null, null);
        // When
        ServeRequest request = mapper.toServeRequest(body, "t1");
        // Then
        assertThat(request.getConversationId()).isEqualTo("s1");
        assertThat(request.getMessages()).hasSize(1);
        assertThat(request.getMessages().get(0).get("role")).isEqualTo("user");
        assertThat(request.getMessages().get(0).get("content")).isEqualTo("分析一下");
        assertThat(request.getMetadata()).containsEntry(DaRunParamMapper.META_TASK_ID, "t1")
                .containsEntry(DaRunParamMapper.META_AGENT_TYPE, "general");
    }

    @Test
    void toServeRequest_withMediaIds_buildsEnvelopeJson() {
        // Given
        DaRunRequest body = new DaRunRequest("s1", "看图", List.of("m1", "m2"), null, null, null, null);
        // When
        ServeRequest request = mapper.toServeRequest(body, "t1");
        // Then：DA 信封形态 {text, media:[{mediaId}]}
        Object content = request.getMessages().get(0).get("content");
        assertThat(content).isInstanceOf(String.class);
        if (content instanceof String contentText) {
            assertThat(contentText)
                    .isEqualTo("{\"text\":\"看图\",\"media\":[{\"mediaId\":\"m1\"},{\"mediaId\":\"m2\"}]}");
        }
        assertThat(request.getMetadata()).containsEntry(DaRunParamMapper.META_MEDIA_IDS, List.of("m1", "m2"));
    }

    @Test
    void toServeRequest_scopeKbIdsAndMaxTurns_passThroughMetadata() {
        // Given：knowledgeBases 双形态（kbId 与 id 混合）
        Map<String, Object> scope = Map.of("knowledgeBases",
                List.of(Map.of("kbId", "kb-1"), Map.of("id", "kb-2"), Map.of("kbId", "")));
        DaRunRequest body = new DaRunRequest("s1", "hi", null, "analysis", 30, scope, null);
        // When
        ServeRequest request = mapper.toServeRequest(body, "t1");
        // Then
        assertThat(request.getMetadata()).containsEntry(DaRunParamMapper.META_SCOPE_KB_IDS, List.of("kb-1", "kb-2"))
                .containsEntry(DaRunParamMapper.META_MAX_TURNS, 30)
                .containsEntry(DaRunParamMapper.META_AGENT_TYPE, "analysis");
    }

    @Test
    void resolveScopeKbIds_kbIdsFormPreferred() {
        // Given / When / Then：kbIds 形态优先于 knowledgeBases
        Map<String, Object> scope = Map.of("kbIds", List.of("a", "", 1, "b"));
        assertThat(mapper.resolveScopeKbIds(scope)).containsExactly("a", "b");
        assertThat(mapper.resolveScopeKbIds(null)).isEmpty();
    }

    @Test
    void toServeRequest_mediaResolverHit_enrichesEnvelopeWithMeta() {
        // Given：resolver 命中元数据（共享媒体库在场口径）
        DaMediaStore.DaMediaMeta meta = new DaMediaStore.DaMediaMeta("m1", "报告.pdf", "application/pdf", 2048L,
                null, null, "2026-09-18T00:00:00Z");
        DaRunRequest body = new DaRunRequest("s1", "读报告", List.of("m1"), null, null, null, null);
        // When
        ServeRequest request = mapper.toServeRequest(body, "t1", mediaId -> Optional.of(meta));
        // Then：DA 同源富化信封 {mediaId, mimeType, fileName, size}
        Object content = request.getMessages().get(0).get("content");
        if (content instanceof String contentText) {
            assertThat(contentText).contains("\"mimeType\":\"application/pdf\"")
                    .contains("\"fileName\":\"报告.pdf\"").contains("\"size\":2048");
        } else {
            throw new IllegalStateException("content should be envelope text");
        }
    }

    @Test
    void toServeRequest_mediaResolverRejects_propagatesValidation() {
        // Given：resolver 判媒体缺失（DA 同源 400）
        DaRunRequest body = new DaRunRequest("s1", "读报告", List.of("m-gone"), null, null, null, null);
        // When / Then
        assertThatThrownBy(() -> mapper.toServeRequest(body, "t1", mediaId -> {
            throw new DaCompatValidationException("Media file not found: " + mediaId);
        })).isInstanceOf(DaCompatValidationException.class)
                .hasMessageContaining("Media file not found: m-gone");
    }

    @Test
    void toServeRequest_runtimeConfigVersionOne_carriedInMetadata() {
        // Given：版本 1 的运行时配置快照
        DaRuntimeConfig snapshot = new DaRuntimeConfig(1, "tenant-a", "s1", "fp",
                List.of(Map.of("serverId", "search")), null);
        DaRunRequest body = new DaRunRequest("s1", "hi", null, null, null, null, null, null, null,
                null, snapshot);
        // When / Then：快照入 metadata 供续跑沿用与 rail 消费
        assertThat(mapper.toServeRequest(body, "t1").getMetadata())
                .containsEntry(DaRunParamMapper.META_RUNTIME_CONFIG, snapshot);
    }

    @Test
    void toServeRequest_runtimeConfigVersionUnsupported_rejected() {
        // Given：不识别的协议版本（null 与 2 同纪律）
        DaRuntimeConfig future = new DaRuntimeConfig(2, null, null, null, null, null);
        DaRunRequest body = new DaRunRequest("s1", "hi", null, null, null, null, null, null, null,
                null, future);
        // When / Then：按校验错误拒绝，不静默忽略
        assertThatThrownBy(() -> mapper.toServeRequest(body, "t1"))
                .isInstanceOf(DaCompatValidationException.class)
                .hasMessageContaining("runtimeConfig.version unsupported");
    }

    @Test
    void carriedForContinuation_includesRuntimeConfigKey() {
        // Given：首轮 metadata 携带快照
        DaRuntimeConfig snapshot = new DaRuntimeConfig(1, null, null, null, null, null);
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put(DaRunParamMapper.META_RUNTIME_CONFIG, snapshot);
        // When / Then：续跑沿用键组含快照（回答续跑不丢配置）
        assertThat(DaRunParamMapper.carriedForContinuation(metadata))
                .containsEntry(DaRunParamMapper.META_RUNTIME_CONFIG, snapshot);
    }
}
