/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import com.openjiuwen.da.compat.DaRunParamMapper;
import com.openjiuwen.da.compat.DaRuntimeConfig;
import com.openjiuwen.da.compat.DaSharedPgRepository;
import com.openjiuwen.da.estimation.ComplexityEstimate;
import com.openjiuwen.da.estimation.DaComplexityEstimator;
import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * DA Agent Handler：承接 ext Handler 链路（远程 A2A 工具与 SkillHub 技能执行前安装），
 * 并在任务入口挂接文件白名单校验与复杂度估算。
 *
 * <p>DFX-002 可重入前提：本 Handler 无 per-request 可变状态、按 conversationId 隔离会话
 * （父类天然可重入），不用 static 传递任务数据。</p>
 *
 * <p>复杂度估算的注入生效以 core 弹性轮次预算特性合入为前置；前置未满足时估算器
 * 照常产出事件（档位 + 建议轮次 + 因子摘要），不注入、不改变现状固定轮次行为。</p>
 *
 * <p>会话记忆消费通道（建档半段）：任务入口把 metadata 的 da.run.session_memory
 * 键（受理侧自 session_memory 表现读透传）按 conversationId 建档进
 * {@link DaSessionMemoryRegistry}；投递半段在执行 Agent 的 DaSessionMemoryRail
 * 上（per-Task 模式下 Handler 绑定的单例只是模板，注入必须落在执行实例）。</p>
 *
 * @since 0.1.1
 */
public class DaAgentHandler extends JiuwenCoreAgentExtHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaAgentHandler.class);

    private final com.openjiuwen.da.record.DaRecordingObserverFactory recordingFactory;

    private final DaComplexityEstimator complexityEstimator;
    private final DaFileWhitelistValidator fileWhitelistValidator;
    private final boolean isEstimationEnabled;
    private final boolean isToolContextEnabled;

    /**
     * 构造 Handler。
     *
     * @param agent DeepAgent 内部 Agent 实例
     * @param complexityEstimator 复杂度估算器
     * @param fileWhitelistValidator 文件白名单校验器
     * @param isEstimationEnabled 估算开关
     * @param isToolContextEnabled 请求级工具上下文开关（false 时建档跳过——
     *        唯一销档点在 DaToolContextRail（开关关闭不挂载），不门控必泄漏）
     */
    public DaAgentHandler(Object agent, DaComplexityEstimator complexityEstimator,
            DaFileWhitelistValidator fileWhitelistValidator, boolean isEstimationEnabled,
            boolean isToolContextEnabled) {
        this(agent, complexityEstimator, fileWhitelistValidator, isEstimationEnabled,
                isToolContextEnabled, null);
    }

    /**
     * 构造 Handler（带记录装饰工厂）。
     *
     * @param agent DeepAgent 内部 Agent 实例
     * @param complexityEstimator 复杂度估算器
     * @param fileWhitelistValidator 文件白名单校验器
     * @param isEstimationEnabled 估算开关
     * @param isToolContextEnabled 请求级工具上下文开关
     * @param recordingFactory 记录装饰工厂（null 则不装饰——record 未启用形态）
     */
    public DaAgentHandler(Object agent, DaComplexityEstimator complexityEstimator,
            DaFileWhitelistValidator fileWhitelistValidator, boolean isEstimationEnabled,
            boolean isToolContextEnabled,
            com.openjiuwen.da.record.DaRecordingObserverFactory recordingFactory) {
        super(agent);
        this.recordingFactory = recordingFactory;
        this.complexityEstimator = complexityEstimator;
        this.fileWhitelistValidator = fileWhitelistValidator;
        this.isEstimationEnabled = isEstimationEnabled;
        this.isToolContextEnabled = isToolContextEnabled;
    }

    /**
     * 同步查询入口：任务开始前先校验文件白名单，再做复杂度估算。
     *
     * @param request 服务请求
     * @return 查询响应
     */
    @Override
    public QueryResponse query(ServeRequest request) {
        beforeTask(request);
        return super.query(request);
    }

    /**
     * 流式查询入口：任务开始前先校验文件白名单，再做复杂度估算。
     *
     * @param request 服务请求
     * @param observer 流式观察者
     */
    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        beforeTask(request);
        QueryStreamObserver effective = recordingFactory != null
                ? recordingFactory.wrap(observer, request) : observer;
        super.streamQuery(request, effective);
    }

    private void beforeTask(ServeRequest request) {
        fileWhitelistValidator.validate(request);
        registerToolContext(request);
        estimateComplexity(request);
        injectSessionMemory(request);
        registerRuntimeConfig(request);
    }

    // 载荷快照建档：runtimeConfig 随任务载荷传入(Remote 缺口定案通道),
    // 未携带时销档——避免上一任务的快照串到本任务
    private void registerRuntimeConfig(ServeRequest request) {
        Object config = request.getMetadata().get(DaRunParamMapper.META_RUNTIME_CONFIG);
        if (config instanceof DaRuntimeConfig snapshot) {
            DaRuntimeConfigRegistry.register(request.getConversationId(), snapshot);
        } else {
            DaRuntimeConfigRegistry.unregister(request.getConversationId());
        }
    }

    // 包私有暴露给同包测试直驱（建档只读 metadata、写注册表，不触发模型调用）
    void injectSessionMemory(ServeRequest request) {
        Object memory = request.getMetadata().get(DaRunParamMapper.META_SESSION_MEMORY);
        if (memory instanceof String text && !text.isBlank()) {
            DaSessionMemoryRegistry.register(request.getConversationId(), text);
        } else {
            DaSessionMemoryRegistry.unregister(request.getConversationId());
        }
    }

    private void registerToolContext(ServeRequest request) {
        if (!isToolContextEnabled) {
            return;
        }
        Object kbIds = request.getMetadata().get(DaRunParamMapper.META_SCOPE_KB_IDS);
        List<String> kbScope = kbIds instanceof List<?> raw ? raw.stream().map(String::valueOf).toList() : List.of();
        Object tenant = request.getMetadata().get(DaRunParamMapper.META_TENANT_ID);
        String tenantId = tenant == null || String.valueOf(tenant).isBlank()
                ? DaSharedPgRepository.DEFAULT_TENANT : String.valueOf(tenant);
        boolean webSearch = !Boolean.FALSE.equals(request.getMetadata().get(DaRunParamMapper.META_SCOPE_WEB_SEARCH));
        DaToolContextRegistry.register(new DaToolContext(request.getConversationId(), tenantId, kbScope, webSearch));
        if (Boolean.TRUE.equals(request.getMetadata().get(DaRunParamMapper.META_CANCEL_DRAIN))) {
            // 取消后的清理续跑：只让 core 消化挂起的中断，模型调用前直接收尾（DaToolContextRail）
            DaToolContextRegistry.markCancelled(request.getConversationId());
        }
    }

    private void estimateComplexity(ServeRequest request) {
        if (!isEstimationEnabled) {
            return;
        }
        ComplexityEstimate estimate = complexityEstimator.estimate(request.lastUserQuery());
        // 估算事件：稳定事件名 + 结构化字段（供 DFX-001 日志路由/轨迹消费面采集）
        LOGGER.info("event=da_complexity_estimate conversationId={} tier={} suggestedRounds={}"
                + " lengthScore={} keywordScore={} sentenceScore={} agentTypePrior={} totalScore={}",
                request.getConversationId(), estimate.tier(), estimate.suggestedRounds(),
                estimate.factors().get("lengthScore"), estimate.factors().get("keywordScore"),
                estimate.factors().get("sentenceScore"), estimate.factors().get("agentTypePrior"),
                estimate.factors().get("totalScore"));
    }
}
