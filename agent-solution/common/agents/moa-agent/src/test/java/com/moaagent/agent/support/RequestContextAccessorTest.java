/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSession;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 验证当前请求原文和元数据的只读访问。
 *
 * @since 0.1.0
 */
class RequestContextAccessorTest {
    @Test
    void readsLatestUserMessageOnEveryAccessWithoutCaching() {
        var session = mock(AgentSession.class);
        when(session.getEnv("runtime.request_context")).thenReturn(
                Json.write(Map.of("messages", List.of(
                        Map.of("role", "user", "content", "old"),
                        Map.of("role", "USER", "content", "latest"),
                        Map.of("role", "assistant", "content", "assistant")))),
                Map.of("messages", List.of(Map.of("role", "user", "content", "next"))));
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEqualTo("latest");
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEqualTo("next");
    }

    @Test
    void toleratesAbsentOrMalformedSnapshotsAndUsesLastMessageFallback() {
        assertThat(RequestContextAccessor.latestUserQuery(null)).isEmpty();
        assertThat(RequestContextAccessor.metadata(new Object())).isEmpty();
        var session = mock(AgentSession.class);
        when(session.getEnv("runtime.request_context")).thenReturn(null, "invalid", Map.of("messages", "bad"),
                Map.of("messages", List.of(Map.of("role", "assistant", "content", "fallback"))));
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEmpty();
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEmpty();
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEmpty();
        assertThat(RequestContextAccessor.latestUserQuery(session)).isEqualTo("fallback");
    }

    @Test
    void normalizesMetadataWithoutMutatingRuntimeSnapshot() {
        var session = mock(AgentSession.class);
        var original = Map.of("body", "{\"marker\":\"secret\"}", "runtime.private", "hidden");
        when(session.getEnv("runtime.request_context")).thenReturn(Map.of("metadata", original));
        Map<String, Object> metadata = RequestContextAccessor.metadata(session);
        assertThat(metadata).containsEntry("body", Map.of("marker", "secret")).doesNotContainKey("runtime.private");
        assertThatThrownBy(() -> metadata.put("other", "value")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(original).containsEntry("body", "{\"marker\":\"secret\"}")
                .containsEntry("runtime.private", "hidden");
    }
}
