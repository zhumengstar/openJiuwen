/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.enforcing;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.kvcache.AgentHint;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 单次模型请求的超时装饰器：未显式指定 timeout 时统一使用 1200 秒。
 *
 * <p>Core develop 的标准 OpenAI 客户端已会回落到客户端配置的 timeout；本装饰器
 * 保留 Solution 对其他 provider 的统一请求参数规则，显式调用方值原样保留。
 * timeout 的执行由底层客户端负责，不代表包含多次重试的整体任务预算。
 *
 * <p>invoke/stream 通过 delegate 虚分发，保留被包装模型（例如
 * {@link ToolCallingEnforcingModel}）的探针与 thinking 参数处理；KV affinity 能力
 * 和资源释放同样委托给原模型。
 *
 * <p>Drop-in usage:
 * <pre>{@code
 *   agent.setLlm(new CallTimeoutModel(new ToolCallingEnforcingModel(cliCfg, reqCfg)));
 * }</pre>
 *
 * @since 2026-09
 */
public class CallTimeoutModel extends Model {
    /**
     * 默认 per-call 超时（秒）——与 client 级 timeout(1200) 对齐。
     */
    public static final float DEFAULT_CALL_TIMEOUT_SECONDS = 1200.0f;

    private final Model delegate;

    /**
     * 包裹给定模型，null 的 callTimeout 被替换为 {@link #DEFAULT_CALL_TIMEOUT_SECONDS}。
     *
     * @param delegate 被包裹的模型（通常已含其他装饰器）
     */
    public CallTimeoutModel(final Model delegate) {
        super(delegate);
        this.delegate = delegate;
    }

    @Override
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
        ModelInvokeOptions effective = options == null ? ModelInvokeOptions.builder().build() : options;
        return delegate.invoke(messages,
                effective.toBuilder().timeout(resolve(effective.getTimeout(), DEFAULT_CALL_TIMEOUT_SECONDS)).build());
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
        ModelInvokeOptions effective = options == null ? ModelInvokeOptions.builder().build() : options;
        return delegate.stream(messages,
                effective.toBuilder().timeout(resolve(effective.getTimeout(), DEFAULT_CALL_TIMEOUT_SECONDS)).build());
    }

    /**
     * 替换规则（纯函数，供 mutation-lock）：null → 兜底值；显式值保留。
     *
     * @param given 调用方传入的超时（可 null）
     * @param fallback 兜底值
     * @return 生效超时
     */
    public static Float resolve(final Float given, final float fallback) {
        return given != null ? given : Float.valueOf(fallback);
    }

    @Override
    public boolean supportsKvCacheAffinity() {
        return delegate.supportsKvCacheAffinity();
    }

    @Override
    public Map<String, Object> buildKvCacheAffinityInvokeKwargs(String sessionId, String parentSessionId) {
        return delegate.buildKvCacheAffinityInvokeKwargs(sessionId, parentSessionId);
    }

    @Override
    public CompletableFuture<Boolean> evictKvc(String sessionId, String parentSessionId, AgentHint.KvCacheRange range) {
        return delegate.evictKvc(sessionId, parentSessionId, range);
    }

    @Override
    public CompletableFuture<Boolean> offloadKvc(String sessionId, String parentSessionId) {
        return delegate.offloadKvc(sessionId, parentSessionId);
    }

    @Override
    public CompletableFuture<Boolean> prefetchKvc(String sessionId, String parentSessionId) {
        return delegate.prefetchKvc(sessionId, parentSessionId);
    }
}