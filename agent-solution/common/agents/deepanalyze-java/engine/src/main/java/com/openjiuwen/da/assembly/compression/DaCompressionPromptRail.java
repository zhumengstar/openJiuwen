/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessor;
import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.processor.offloader.ToolResultBudgetProcessorConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallback;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * DA compression prompt customization over Core's native processor preset and lifecycle.
 *
 * <p>The map override changes only the dialogue compression prompt, retaining preset defaults
 * and dynamic model updates. DA keeps its own offload wording and section priority.</p>
 *
 * <p>结构化压缩为第三挂载态（与成品装配线、原生 preset 互斥）：开启后压缩处理器整体
 * 切换为 StructuredCompactProcessor（自带摘要章节模板与锚点审计），本类的提示词定制
 * 路线不再挂载；摘要模型不在配置面显式指定，由 rail 从 Agent 模型配置回填。</p>
 *
 * <p>On the preset-based routes (assembled prompt, native preset), results of the knowledge-base and
 * database tools are protected from the preset's per-message model summary
 * ({@code MessageSummaryOffloader}, 10k tokens): the summary drops ids and exact sentences the model
 * has to quote, and each summary is a blocking model call. The structured route has no preset and
 * mounts no per-message summary.</p>
 *
 * @since 0.1.1
 */
public class DaCompressionPromptRail extends DeepAgentRail {
    /**
     * 不做逐条模型摘要的工具：core 预设的两个 + 知识库与数据库工具（返回的是 docId / pageId、原文句子和数据行，
     * 摘要后模型拿不到可用的 id、会引用失真的句子）+ 网页、文档原文与编排产出（同样要引用原文，且这几类大结果
     * 每次摘要要多等几十秒到几分钟）。超大结果仍由 ToolResultBudgetProcessor 卸载（可 reload）和对话压缩兜底。
     */
    static final List<String> SUMMARY_PROTECTED_TOOLS = List.of("read_file:*SKILL.md",
            "reload_original_context_messages", "kb_search", "wiki_browse", "expand", "doc_grep", "timeline_build",
            "graph_build", "run_sql", "db_query", "web_fetch", "wikipedia", "pdf_read", "workflow_run",
            "subagent_transcript", "task_output");

    private static final String OFFLOAD_SECTION = "offload";
    private static final String STRUCTURED_PROCESSOR_TYPE = "StructuredCompactProcessor";
    private static final String OFFLOAD_CONTENT_EN = "## Context Reload\n\n"
            + "Some older messages may be offloaded. Use reload_original_context_messages"
            + " with the exact offload handle when you need original content.";
    private static final String OFFLOAD_CONTENT_ZH = "## 上下文重载\n\n"
            + "部分历史消息可能被卸载。需要原始内容时，使用 reload_original_context_messages 并提供准确的 offload"
            + " handle。";

    private final String customCompressionPrompt;
    private final boolean enableReload;
    private final ContextProcessorRail processors;
    private DeepAgent owner;

    /**
     * 构造 Rail（reload 关闭——工具不注册、提示不引用）。
     *
     * @param customCompressionPrompt 装配成品压缩提示词（core 默认模板完整文本 + 条款）
     */
    public DaCompressionPromptRail(String customCompressionPrompt) {
        this(customCompressionPrompt, false);
    }

    /**
     * Creates a customized rail with optional context reload.
     *
     * @param customCompressionPrompt assembled compression prompt
     * @param enableReload whether to enable context reload
     * @throws IllegalArgumentException if the prompt is null or blank
     */
    public DaCompressionPromptRail(String customCompressionPrompt, boolean enableReload) {
        if (customCompressionPrompt == null || customCompressionPrompt.isBlank()) {
            throw new IllegalArgumentException("customCompressionPrompt must not be blank");
        }
        this.customCompressionPrompt = customCompressionPrompt;
        this.enableReload = enableReload;
        List<ContextEngine.ProcessorSpec> specs = presetProcessors(enableReload);
        specs.add(new ContextEngine.ProcessorSpec("DialogueCompressor",
                Map.of("custom_compression_prompt", customCompressionPrompt)));
        processors = new ContextProcessorRail(specs);
    }

    /**
     * 为指定 Agent 新建 Rail 实例并完成注册与初始化。
     *
     * <p>Rail 持有 per-Agent 可变状态（owner、已安装处理器），不得跨 Agent 实例共享；
     * 单例构建与 per-Task 工厂均经本方法挂载各自的新实例。</p>
     *
     * @param agent 目标 DeepAgent
     * @param assembledPrompt 装配成品压缩提示词
     * @return 已挂载的 Rail 实例
     */
    public static DaCompressionPromptRail install(DeepAgent agent, String assembledPrompt) {
        return install(agent, assembledPrompt, false);
    }

    /**
     * Installs a customized rail with optional context reload.
     *
     * @param agent target agent
     * @param assembledPrompt assembled compression prompt
     * @param enableReload whether to enable context reload
     * @return registered rail
     */
    public static DaCompressionPromptRail install(DeepAgent agent, String assembledPrompt, boolean enableReload) {
        DaCompressionPromptRail rail = new DaCompressionPromptRail(assembledPrompt, enableReload);
        rail.attachTo(agent);
        return rail;
    }

    /**
     * Installs the uncustomized Core preset when DA prompt assembly is disabled.
     *
     * @param agent target agent
     * @return registered native rail
     */
    public static ContextProcessorRail installNativePreset(DeepAgent agent) {
        return installNativePreset(agent, false);
    }

    /**
     * Installs the Core preset with optional context reload.
     *
     * @param agent target agent
     * @param enableReload whether to enable context reload
     * @return registered native rail
     */
    public static ContextProcessorRail installNativePreset(DeepAgent agent, boolean enableReload) {
        if (enableReload && agent.getAgent().getConfig() instanceof ReActAgentConfig config) {
            config.getContextEngineConfig().setEnableReload(true);
            agent.getAgent().configure(config);
        }
        ContextProcessorRail rail = new ContextProcessorRail(presetProcessors(enableReload));
        agent.getAgent().registerRail(rail).toCompletableFuture().join();
        return rail;
    }

    /**
     * Installs the structured compact processor as the sole compression route.
     *
     * <p>与成品装配线、原生 preset 互斥：本路径挂出的 rail 只含
     * StructuredCompactProcessor（reload 开启时前置 ToolResultBudgetProcessor），
     * 不走 preset 合并。处理器类型注册幂等（重复注册同值覆盖）。</p>
     *
     * @param agent target agent
     * @param settings 结构化压缩参数（阈值/保留面/锚点限额）
     * @param enableReload whether to enable context reload
     * @return registered rail
     */
    public static ContextProcessorRail installStructured(DeepAgent agent, StructuredCompactSettings settings,
            boolean enableReload) {
        ensureStructuredProcessorRegistered();
        if (enableReload && agent.getAgent().getConfig() instanceof ReActAgentConfig config) {
            config.getContextEngineConfig().setEnableReload(true);
            agent.getAgent().configure(config);
        }
        List<ContextEngine.ProcessorSpec> specs = reloadProcessors(enableReload);
        specs.add(new ContextEngine.ProcessorSpec(STRUCTURED_PROCESSOR_TYPE, settings.toProcessorConfig()));
        ContextProcessorRail rail = new ContextProcessorRail(specs, false, null);
        agent.getAgent().registerRail(rail).toCompletableFuture().join();
        return rail;
    }

    private static void ensureStructuredProcessorRegistered() {
        if (!ContextEngine.registeredProcessorTypes().contains(STRUCTURED_PROCESSOR_TYPE)) {
            ContextEngine.registerProcessor(STRUCTURED_PROCESSOR_TYPE, StructuredCompactProcessor.class);
        }
    }

    /**
     * Registers this rail so outer destruction also releases native processor resources.
     *
     * @param agent target agent
     */
    public void attachTo(DeepAgent agent) {
        agent.registerRail(this).join();
    }

    /**
     * 优先级：与 core 原生 ContextProcessorRail 相同（85）。
     *
     * @return 优先级
     */
    @Override
    public int priority() {
        return 85;
    }

    @Override
    public void init(DeepAgent deepAgent) {
        super.init(deepAgent);
        owner = deepAgent;
        if (deepAgent != null) {
            if (enableReload && deepAgent.getAgent().getConfig() instanceof ReActAgentConfig config) {
                config.getContextEngineConfig().setEnableReload(true);
                deepAgent.getAgent().configure(config);
            }
            processors.init(deepAgent.getAgent());
        }
    }

    @Override
    public void uninit(DeepAgent deepAgent) {
        DeepAgent target = deepAgent == null ? owner : deepAgent;
        if (target != null) {
            processors.uninit(target.getAgent());
            target.getAgent().getPromptBuilder().removeSection(OFFLOAD_SECTION);
        }
        owner = null;
        super.uninit(target);
    }

    @Override
    public Map<AgentCallbackEvent, AgentCallback> getCallbacks() {
        Map<AgentCallbackEvent, AgentCallback> callbacks = processors.getCallbacks();
        callbacks.put(AgentCallbackEvent.BEFORE_MODEL_CALL, ctx -> {
            beforeModelCall(ctx);
            return completed();
        });
        return callbacks;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        processors.beforeInvoke(ctx);
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        processors.beforeModelCall(ctx);
        injectOffloadSection();
    }

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        processors.onModelException(ctx);
    }

    /**
     * 装配成品压缩提示词。
     *
     * @return 成品字符串
     */
    public String getCustomCompressionPrompt() {
        return customCompressionPrompt;
    }

    /**
     * 已安装处理器规格（只读副本）。
     *
     * @return 处理器规格列表
     */
    public List<ContextEngine.ProcessorSpec> installedProcessors() {
        return List.copyOf(processors.getAllProcessors());
    }

    // 叠在 core 预设上的路线（装配成品、原生 preset）：覆盖预设里 MessageSummaryOffloader 的保护名单
    private static List<ContextEngine.ProcessorSpec> presetProcessors(boolean enableReload) {
        List<ContextEngine.ProcessorSpec> specs = new ArrayList<>();
        specs.add(new ContextEngine.ProcessorSpec("MessageSummaryOffloader",
                Map.of("protected_tool_names", SUMMARY_PROTECTED_TOOLS)));
        specs.addAll(reloadProcessors(enableReload));
        return specs;
    }

    private static List<ContextEngine.ProcessorSpec> reloadProcessors(boolean enableReload) {
        List<ContextEngine.ProcessorSpec> specs = new ArrayList<>();
        if (enableReload) {
            specs.add(new ContextEngine.ProcessorSpec("ToolResultBudgetProcessor",
                    new ToolResultBudgetProcessorConfig()));
        }
        return specs;
    }

    private void injectOffloadSection() {
        if (owner == null) {
            return;
        }
        if (processors.getAllProcessors().isEmpty() || !enableReload) {
            owner.getAgent().getPromptBuilder().removeSection(OFFLOAD_SECTION);
            return;
        }
        String language = owner.getWorkspace().getLanguage();
        String content = "en".equalsIgnoreCase(language) ? OFFLOAD_CONTENT_EN : OFFLOAD_CONTENT_ZH;
        owner.getAgent().getPromptBuilder().addSection(new PromptSection(OFFLOAD_SECTION,
                Map.of(language == null || language.isBlank() ? SystemPromptBuilder.DEFAULT_LANGUAGE : language,
                        content), 60));
    }

    /**
     * 结构化压缩参数集（宿主配置面到处理器配置的搬运对象）。
     *
     * <p>摘要模型不在本对象携带——处理器配置的 model/modelClient 保持空值，
     * 由 ContextProcessorRail 从 Agent 模型配置回填。</p>
     *
     * @param triggerTotalTokens 触发压缩的上下文总 token 阈值（正数）
     * @param compressionCallMaxTokens 单次压缩调用输入 token 上限（正数）
     * @param messagesToKeep 压缩后保留的尾部消息条数（非负）
     * @param identifierLimit 锚点保护限额（正数，超限锚点仅计数不保护）
     * @param minMiddleRetentionRatio 中段内容最低保留比例（(0, 1) 开区间）
     */
    public record StructuredCompactSettings(int triggerTotalTokens, int compressionCallMaxTokens,
            int messagesToKeep, int identifierLimit, double minMiddleRetentionRatio) {
        /**
         * 构造并校验参数集（非法值启动期 fail-fast）。
         */
        public StructuredCompactSettings {
            if (triggerTotalTokens <= 0 || compressionCallMaxTokens <= 0 || identifierLimit <= 0) {
                throw new IllegalArgumentException("token thresholds and identifier limit must be positive");
            }
            if (messagesToKeep < 0) {
                throw new IllegalArgumentException("messagesToKeep must be nonnegative");
            }
            if (Double.isNaN(minMiddleRetentionRatio) || minMiddleRetentionRatio <= 0.0
                    || minMiddleRetentionRatio >= 1.0) {
                throw new IllegalArgumentException("minMiddleRetentionRatio must be in (0, 1)");
            }
        }

        StructuredCompactProcessorConfig toProcessorConfig() {
            StructuredCompactProcessorConfig config = new StructuredCompactProcessorConfig();
            config.setTriggerTotalTokens(triggerTotalTokens);
            config.setCompressionCallMaxTokens(compressionCallMaxTokens);
            config.setMessagesToKeep(messagesToKeep);
            config.setIdentifierLimit(identifierLimit);
            config.setMinMiddleRetentionRatio(minMiddleRetentionRatio);
            return config;
        }
    }
}
