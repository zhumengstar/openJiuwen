/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用户在护栏确认处取消后，本轮结束时向 runtime 发出取消信号，让 Task 迁到取消终态。
 *
 * <p>取消本身在 agent 内完成：护栏拒绝这次调用并请求强制结束，循环停下，给出一句收尾回答。但这个
 * 结局到不了 handler——强制结束的结果在 agent-core 的输出归一里只保留回答文本，DeepAgent 还会把
 * 结果类型改写成普通回答，流式和非流式两条路都看不出这一轮是被取消的。能确定"这是一次取消"的
 * 只有入口：确认载荷已经过来路校验并被受理为取消。所以由入口记住这个结论，本轮跑完再补发信号。</p>
 *
 * <p>只在本轮正常收尾时补发。本轮又挂起了确认（例如同一轮还有其他待确认调用）或以错误结束时不发：
 * 那时 Task 的去向已经由那个信号决定，取消不能覆盖它。</p>
 *
 * <p>信号是 runtime 预埋的那一对：流式为 {@link QueryChunk#TYPE_CANCEL} 分片，非流式为结果里的
 * {@code _cancel} 键。runtime 收到后迁移 Task 状态，不解析载荷结构，原因只用于日志。</p>
 *
 * @since 0.1.2
 */
public final class GuardrailCancelSignal {
    /** 非流式结果中取消信号的键，与 runtime 的约定一致。 */
    static final String CANCEL_KEY = "_cancel";

    /** 非流式结果中挂起信号的键。 */
    private static final String INTERRUPT_KEY = "_interrupt";

    private static final Map<String, Object> PAYLOAD = Map.of("reason", "cancelled at a guardrail confirmation");

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailCancelSignal.class);

    private GuardrailCancelSignal() {
    }

    /**
     * 包装流式观察者：本轮正常收尾时，在完成之前补发取消分片。
     *
     * @param delegate runtime 的观察者
     * @return 包装后的观察者
     */
    public static QueryStreamObserver onStream(QueryStreamObserver delegate) {
        return new CancelOnComplete(delegate);
    }

    /**
     * 非流式：本轮正常收尾时，在结果里加上取消信号。
     *
     * @param response agent 本轮的结果
     * @return 带取消信号的结果；本轮挂起或结果不是映射时原样返回
     */
    public static QueryResponse onQuery(QueryResponse response) {
        if (response == null || !(response.getResult() instanceof Map<?, ?> result)
                || result.containsKey(INTERRUPT_KEY)) {
            return response;
        }
        Map<String, Object> signalled = new LinkedHashMap<>();
        result.forEach((key, value) -> signalled.put(String.valueOf(key), value));
        signalled.put(CANCEL_KEY, PAYLOAD);
        response.setResult(signalled);
        LOGGER.info("Guardrail cancel signalled to the runtime conversationId={}", response.getConversationId());
        return response;
    }

    /** 转发一切，只在正常完成前插入取消分片。 */
    private static final class CancelOnComplete implements QueryStreamObserver {
        private final QueryStreamObserver delegate;

        private boolean hasOtherVerdict;

        private CancelOnComplete(QueryStreamObserver delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onNext(QueryChunk chunk) {
            if (chunk != null && (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                    || QueryChunk.TYPE_ERROR.equals(chunk.getType())
                    || QueryChunk.TYPE_CANCEL.equals(chunk.getType()))) {
                hasOtherVerdict = true;
            }
            delegate.onNext(chunk);
        }

        @Override
        public void onError(Throwable error) {
            delegate.onError(error);
        }

        @Override
        public void onComplete() {
            if (!hasOtherVerdict && !delegate.isCancelled()) {
                delegate.onNext(new QueryChunk(QueryChunk.TYPE_CANCEL, PAYLOAD));
                LOGGER.info("Guardrail cancel signalled to the runtime stream");
            }
            delegate.onComplete();
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }
    }
}
