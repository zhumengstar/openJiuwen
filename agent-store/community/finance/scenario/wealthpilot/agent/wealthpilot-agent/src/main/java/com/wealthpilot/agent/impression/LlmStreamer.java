/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.wealthpilot.agent.registry.ModelRegistry;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.List;

/**
 * 初印象专用 LLM 流式入口（计划 Phase 4：接口化便于单测注入假流）。
 *
 * <p>对应 Python backend/app/api/customers.py customer_first_impression_stream 的 gen() 中
 * {@code request.app.state.runtime.impression_model.stream([...])}：直连初印象模型
 * （低思考档）one-shot，不走 DeepAgent/ReAct，模型实例含管理页热更新
 * （ModelRegistry.impression() 每次调用取最新快照）。</p>
 *
 * @since 0.1.0
 */
public interface LlmStreamer {
    /**
     * 发起一次流式请求。
     *
     * <p>返回阻塞式迭代器（javap 实证 SDK 0.1.15 签名：10 参
     * {@code Model.stream(messages, systemPrompt, temperature, topP, stop, maxTokens, user,
     * outputParser, timeout, extraFields) → Iterator<AssistantMessageChunk>}，
     * null 项回落 requestConfig/clientConfig），
     * 调用方必须在专用线程池上消费，且 hasNext() 可能长时间阻塞
     * （网关整流停滞由 ImpressionService 的守卫链兜底）。</p>
     */
    Iterator<AssistantMessageChunk> stream(String systemPrompt, String userPrompt);

    /**
     * 默认实现：system + user 两条消息 one-shot（Python customers.py gen()：
     * {@code model.stream([{"role":"system",...},{"role":"user",...}])}）。
     */
    @Component("defaultLlmStreamer")
    class DefaultLlmStreamer implements LlmStreamer {
        private final ModelRegistry modelRegistry;

        /**
         * DefaultLlmStreamer.
         *
         * @param modelRegistry modelRegistry
         */
        public DefaultLlmStreamer(ModelRegistry modelRegistry) {
            this.modelRegistry = modelRegistry;
        }

        /**
         * stream.
         *
         * @param systemPrompt systemPrompt
         * @param userPrompt userPrompt
         * @return result
         */
        @Override
        public Iterator<AssistantMessageChunk> stream(String systemPrompt, String userPrompt) {
            List<BaseMessage> messages = List.of(new SystemMessage(systemPrompt), new UserMessage(userPrompt));

            // 0.1.15 十参 stream：末参 extraFields 为原 ModelInvokeOptions 通道（null 回落配置）；
            // 声明 throws Exception，连接期失败转运行时异常（ImpressionService 守卫链统一兜底）
            try {
                return modelRegistry.impression().stream(
                        messages, null, null, null, null, null, null, null, null, null);
            } catch (Exception e) {
                throw new IllegalStateException("impression stream 发起失败", e);
            }
        }
    }
}
