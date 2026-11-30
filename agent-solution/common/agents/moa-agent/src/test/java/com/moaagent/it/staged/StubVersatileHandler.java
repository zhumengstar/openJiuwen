/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 可编程 stub versatile adapter：按调用顺序出队固定应答，缺省回显；
 * 记录每次调用的 conversationId 与 query（验 remoteInput 内容）。
 *
 * @since 0.1.0
 */
final class StubVersatileHandler implements AgentHandler {
    private final Queue<Behavior> script = new ArrayDeque<>();

    private final Queue<String> seenConversationIds = new ConcurrentLinkedQueue<>();

    private final Queue<String> seenQueries = new ConcurrentLinkedQueue<>();

    StubVersatileHandler(List<Behavior> behaviors) {
        script.addAll(behaviors);
    }

    static StubVersatileHandler of(Behavior... behaviors) {
        return new StubVersatileHandler(List.of(behaviors));
    }

    List<String> seenConversationIds() {
        return List.of(seenConversationIds.toArray(new String[0]));
    }

    List<String> seenQueries() {
        return List.of(seenQueries.toArray(new String[0]));
    }

    void reset(Behavior... behaviors) {
        script.clear();
        script.addAll(List.of(behaviors));
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        seenConversationIds.add(request.getConversationId());
        seenQueries.add(String.valueOf(request.lastUserQuery()));
        Behavior behavior = script.poll();
        String content = behavior == null
                ? "stub 默认回显：" + request.lastUserQuery()
                : behavior.resultText();
        if (behavior != null && behavior.interrupt()) {
            return new QueryResponse(Map.of("_interrupt", Map.of("type", "__interaction__",
                    "toolCallId", "l2-card", "message", content, "context", Map.of("_interrupt_kind", "ask_user"))),
                    request.getConversationId());
        }
        return new QueryResponse(Map.of("role", "assistant", "content", content),
                request.getConversationId());
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        QueryResponse response = query(request);
        if (response.getResult() instanceof Map<?, ?> result && result.containsKey("_interrupt")) {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, result.get("_interrupt")));
            observer.onComplete();
            return;
        }
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, response.getResult()));
        observer.onComplete();
    }

    record Behavior(String resultText, boolean interrupt) {
        Behavior(String resultText) {
            this(resultText, false);
        }
    }
}
