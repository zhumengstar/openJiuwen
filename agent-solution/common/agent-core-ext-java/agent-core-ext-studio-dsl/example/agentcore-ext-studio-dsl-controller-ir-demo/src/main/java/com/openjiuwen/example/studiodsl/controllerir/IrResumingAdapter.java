/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.conversation.ConversationHistoryStore;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.bridge.ResumingGroupHandlerAdapter;

import java.util.Iterator;
import java.util.function.Function;

/**
 * {@link ResumingGroupHandlerAdapter} 扩展：每次请求前把合并后的模型映射写入 Agent 全局状态
 * （{@code llm_extra_configs.model_map}）——IR 装配的工作流 LLM 节点不内嵌 endpoint/apiKey，
 * 运行时靠 session model_map 解析客户端（§4 约定），写入时机必须是 Agent session 已存在、
 * 而 Workflow session 创建之前（Agent→Workflow 创建时拷贝全局状态）。
 *
 * @since 0.1.1
 */
public class IrResumingAdapter extends ResumingGroupHandlerAdapter {
    private final IrModelMapping modelMapping;

    /**
     * Create the resuming adapter with the per-request model-map injection.
     *
     * @param groupFactory group factory from the request session (fresh group per request,
     *                     session flows into {@code ControllerIrGroupFactory.newGroup})
     * @param store        conversation-scoped group state store
     * @param modelMapping merged model mapping (bundle + environment overlay)
     */
    public IrResumingAdapter(Function<AgentSessionApi, HierarchicalAgentGroup> groupFactory,
                             GroupStateStore store, IrModelMapping modelMapping) {
        this(groupFactory, store, modelMapping, null);
    }

    /**
     * Create the resuming adapter with model-map injection and conversation-history persistence.
     *
     * @param groupFactory group factory from the request session (fresh group per request,
     *                     session flows into {@code ControllerIrGroupFactory.newGroup})
     * @param store        conversation-scoped group state store
     * @param modelMapping merged model mapping (bundle + environment overlay)
     * @param historyStore conversation-history store, may be {@code null}
     * @since 0.1.3
     */
    public IrResumingAdapter(Function<AgentSessionApi, HierarchicalAgentGroup> groupFactory,
                             GroupStateStore store, IrModelMapping modelMapping,
                             ConversationHistoryStore historyStore) {
        super(groupFactory, store, historyStore);
        this.modelMapping = modelMapping;
    }

    @Override
    public Object invoke(Object inputs, AgentSessionApi session) {
        modelMapping.applyToAgentSession(session);
        return super.invoke(inputs, session);
    }

    @Override
    public Iterator<Object> stream(Object inputs, AgentSessionApi session) {
        modelMapping.applyToAgentSession(session);
        return super.stream(inputs, session);
    }

    @Override
    public Object invoke(Object inputs, AgentGroupSession session) {
        modelMapping.applyToAgentSession(session);
        return super.invoke(inputs, session);
    }

    @Override
    public Iterator<Object> stream(Object inputs, AgentGroupSession session) {
        modelMapping.applyToAgentSession(session);
        return super.stream(inputs, session);
    }
}
