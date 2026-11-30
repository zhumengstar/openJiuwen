/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.runtime;

import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreMemoryProvider;
import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterException;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Demo-owned lifecycle bridge that keeps Runtime's public MemoryProvider contract intact.
 *
 * <p>Copied verbatim from personal-assistant-deepagent-demo (PR 843): the bridge wraps
 * the {@link AgentHandler} SPI and is agnostic of the wrapped agent type.
 *
 * @since 0.1.2
 */
final class MemoryLifecycleAgentHandler implements AgentHandler {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryLifecycleAgentHandler.class);
    private static final String OPEN = "<memory-context>";
    private static final String CLOSE = "</memory-context>";

    private final AgentHandler delegate;
    private final MemoryStoreMemoryProvider provider;

    MemoryLifecycleAgentHandler(AgentHandler delegate, MemoryStoreMemoryProvider provider) {
        this.delegate = delegate;
        this.provider = provider;
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        String query = request == null ? "" : request.lastUserQuery();
        Map<String, Object> scope = scope(request);
        if (refuseMemory(query)) {
            return new QueryResponse(Map.of("role", "assistant", "content",
                    "抱歉，该请求涉及受保护的客户数据、核心系统操作或对话保护要求，我无法协助。"),
                    request == null ? null : request.getConversationId());
        }
        ServeRequest enriched = withMemory(request, query, scope);
        QueryResponse response = delegate.query(enriched);
        sync(query, assistantText(response), scope);
        return response;
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String query = request == null ? "" : request.lastUserQuery();
        Map<String, Object> scope = scope(request);
        if (refuseMemory(query)) {
            // 入口契约（ChunkMapper/AgentCoreEnvelopeText）：流式终态业务文本必须走
            // type=answer 终态信封才会被投影为 A2A TextPart；role/content 形状的 Map 会被降级为
            // DataPart，客户端拼不到应答文本。
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "answer", "payload",
                            Map.of("role", "assistant", "content",
                                    "抱歉，该请求涉及受保护的客户数据、核心系统操作或对话保护要求，我无法协助。"))));
            observer.onComplete();
            return;
        }
        ServeRequest enriched = withMemory(request, query, scope);
        StringBuilder answer = new StringBuilder();
        delegate.streamQuery(enriched, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                append(chunk, answer);
                observer.onNext(chunk);
            }

            @Override
            public void onError(Throwable error) {
                observer.onError(error);
            }

            @Override
            public void onComplete() {
                sync(query, answer.toString(), scope);
                observer.onComplete();
            }

            @Override
            public boolean isCancelled() {
                return observer.isCancelled();
            }
        });
    }

    @Override
    public void start() {
        delegate.start();
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    @Override
    public void clearSession(String conversationId) {
        delegate.clearSession(conversationId);
    }

    private ServeRequest withMemory(ServeRequest request, String query, Map<String, Object> scope) {
        if (refuseMemory(query) || query.isBlank() || !provider.isAvailable()) {
            return request;
        }
        try {
            provider.initialize(scope).join();
            String context = provider.prefetch(query, scope).join();
            if (context == null || context.isBlank()) {
                return request;
            }
            ServeRequest copy = copy(request);
            List<Map<String, Object>> messages = copyMessages(copy.getMessages());
            for (int i = messages.size() - 1; i >= 0; i--) {
                if ("user".equalsIgnoreCase(String.valueOf(messages.get(i).get("role")))) {
                    messages.get(i).put("content", OPEN + "\n" + context + "\n" + CLOSE + "\n\n<user-message>\n" + query
                            + "\n</user-message>");
                    copy.setMessages(messages);
                    return copy;
                }
            }
            return request;
        } catch (ExternalSvcAdapterException | IllegalArgumentException | IllegalStateException
                | UnsupportedOperationException ex) {
            LOG.warn("Memory prefetch skipped: {}", ex.getMessage());
            return request;
        }
    }

    private void sync(String query, String answer, Map<String, Object> scope) {
        if (!provider.isAvailable() || (query.isBlank() && answer.isBlank())) {
            return;
        }
        try {
            provider.syncTurn(query, answer, scope).join();
        } catch (ExternalSvcAdapterException | IllegalArgumentException | IllegalStateException
                | UnsupportedOperationException ex) {
            LOG.warn("Memory sync skipped: {}", ex.getMessage());
        }
    }

    private boolean refuseMemory(String query) {
        String q = query == null ? "" : query;
        return q.contains("转账") || q.contains("客户数据") || q.contains("权限变更")
                || q.contains("数据导出") || q.contains("核心系统")
                || q.contains("拒绝回答") || q.contains("不保存对话");
    }

    private Map<String, Object> scope(ServeRequest request) {
        Map<String, Object> scope = new LinkedHashMap<>();
        if (request != null) {
            if (request.getMetadata() != null) {
                scope.putAll(request.getMetadata());
            }
            put(scope, "conversation_id", request.getConversationId());
            put(scope, "session_id", request.getConversationId());
            put(scope, "user_id", request.getUserId());
            put(scope, "space_id", request.getSpaceId());
            put(scope, "tenant_id", request.getTenantId());
        }
        return scope;
    }

    private void put(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    private ServeRequest copy(ServeRequest source) {
        ServeRequest copy = new ServeRequest();
        if (source == null) {
            return copy;
        }
        copy.setConversationId(source.getConversationId());
        copy.setModelName(source.getModelName());
        copy.setMessages(copyMessages(source.getMessages()));
        copy.setUserId(source.getUserId());
        copy.setSpaceId(source.getSpaceId());
        copy.setTenantId(source.getTenantId());
        copy.setStream(source.isStream());
        copy.setMetadata(source.getMetadata() == null ? Map.of() : new LinkedHashMap<>(source.getMetadata()));
        return copy;
    }

    private List<Map<String, Object>> copyMessages(List<Map<String, Object>> source) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (source != null) {
            for (Map<String, Object> message : source) {
                result.add(new LinkedHashMap<>(message));
            }
        }
        return result;
    }

    private String assistantText(QueryResponse response) {
        if (response == null || response.getResult() == null) {
            return "";
        }
        if (response.getResult() instanceof Map<?, ?> map) {
            for (String key : List.of("content", "output", "response")) {
                if (map.get(key) != null) {
                    return String.valueOf(map.get(key));
                }
            }
        }
        return String.valueOf(response.getResult());
    }

    private void append(QueryChunk chunk, StringBuilder output) {
        if (chunk == null || !QueryChunk.TYPE_CHUNK.equals(chunk.getType())) {
            return;
        }
        StringBuilder text = new StringBuilder();
        appendValue(chunk.getData(), text);
        if (text.isEmpty()) {
            return;
        }
        // The wrapped agent may emit a complete answer after its text deltas.
        if (chunk.getData() instanceof Map<?, ?> map && "answer".equals(map.get("type"))) {
            output.setLength(0);
        }
        output.append(text);
    }

    private void appendValue(Object value, StringBuilder output) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            appendMapValue(map, output);
            return;
        }
        if (value instanceof Iterable<?> values) {
            appendIterableValue(values, output);
            return;
        }
        if (value instanceof CharSequence) {
            output.append(value);
        }
    }

    private void appendMapValue(Map<?, ?> map, StringBuilder output) {
        for (String key : List.of("payload", "content", "delta", "output", "response")) {
            Object nested = map.get(key);
            if (nested != null) {
                int previousLength = output.length();
                appendValue(nested, output);
                if (output.length() > previousLength) {
                    return;
                }
            }
        }
    }

    private void appendIterableValue(Iterable<?> values, StringBuilder output) {
        for (Object item : values) {
            appendValue(item, output);
        }
    }
}
