/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.prompts.sections.tools.ToolMetadataRegistry;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.TaskTool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提额解控审核Agent工厂。
 *
 * <p>组装入口：创建文本模型(DeepSeek)和视觉模型(qwen-vl)，创建LoadImagesTool，
 * 注册5个Sub-Agent，返回主DeepAgent实例。主agent仅作为子agent注册表使用，
 * 五步编排逻辑由 {@link AuditPipeline} 的Java代码驱动。</p>
 *
 * @since 2026-09-07
 */
public class AuditAgentFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AuditAgentFactory.class);

    private static final String TOOL_INSTRUCTION = """

            【工具使用指令】
            当任务描述中包含图片路径列表时，你必须：
            1. 首次处理时，先调用 load_images 工具加载所有图片（paths参数传入所有图片路径）
            2. 图片一旦通过 load_images 加载成功，返回结果中已包含全部图片内容，
               必须立即基于图片实际可见内容进行审核判断，并直接输出最终 JSON 结果
            3. 严禁在图片已加载成功后再重复调用 load_images 工具；
               只要 load_images 已返回成功结果，就不得再次调用它
            4. 不要仅凭路径名称或文件名称猜测图片内容
            5. 最终回答必须严格按上述规则要求的JSON格式输出，不要添加任何额外说明文字
            """;

    private AuditAgentFactory() {
    }

    /**
     * 使用环境变量中的模型配置创建提额解控审核Agent。
     *
     * @return 配置完成的DeepAgent实例
     */
    public static DeepAgent create() {
        return create(AuditModelConfig.fromEnv());
    }

    /**
     * 创建提额解控审核Agent。
     *
     * @param modelConfig 模型配置
     * @return 配置完成的DeepAgent实例
     */
    public static DeepAgent create(AuditModelConfig modelConfig) {
        // 1. 创建模型
        Model textModel = buildTextModel(modelConfig);
        Model visionModel = buildVisionModel(modelConfig, false);

        // 合规与相关性在 pipeline 中并行执行，Model 实例各自独立，
        // 避免并发共享未经线程安全验证的底层客户端
        Model complianceModel = buildVisionModel(modelConfig, true);
        Model relevanceModel = buildVisionModel(modelConfig, true);

        // 定位日志：确认视觉模型配置与思考模式开关
        LOG.info("[VISION_MODEL] provider={} model={} apiBase={}",
                modelConfig.getVisionProvider(), modelConfig.getVisionModel(), modelConfig.getVisionApiBase());
        LOG.info("[VISION_MODEL] enable_thinking: classifier=false, compliance/relevance=true");

        // 2. 创建4个SubAgentConfig（数据合并已Java规则化，见AuditPipeline）
        Map<String, SubAgentConfig> subagentMap = buildSubAgentMap(textModel,
                visionModel, complianceModel, relevanceModel);

        // 3. 创建主agent（仅作为子agent注册表使用，编排逻辑在 AuditPipeline 的 Java 代码中）
        DeepAgentConfig config = DeepAgentConfig.builder()
                .model(textModel)
                .systemPrompt("提额解控审核流水线的子agent注册中心。"
                        + "五步编排逻辑由Java代码（AuditPipeline）驱动，本agent不执行模型推理。")
                .maxIterations(30)
                .language("cn")
                .tools(new ArrayList<>())
                .subagents(new ArrayList<>(subagentMap.values()))
                .isRestrictToWorkDirEnabled(false)
                .enableTaskLoop(true)
                .build();

        AgentCard card = AgentCard.builder()
                .id("credit-limit-audit")
                .name("提额解控审核助手")
                .description("提额解控智能审核：图片分类→合规审核→数据合并→完整性审核→相关性审核")
                .build();

        DeepAgent agent = HarnessFactory.createDeepAgent(card, config, null);
        registerTaskTool(agent);
        return agent;
    }

    /**
     * 构造文本模型（DeepSeek）。
     *
     * @param modelConfig 模型配置
     * @return 文本模型实例
     */
    private static Model buildTextModel(AuditModelConfig modelConfig) {
        ModelClientConfig textClientConfig = ModelClientConfig.builder()
                .clientProvider(modelConfig.getTextProvider())
                .apiKey(modelConfig.getTextApiKey())
                .apiBase(modelConfig.getTextApiBase())
                .timeout(120.0f)
                .maxRetries(3)
                .verifySsl(true)
                .build();
        ModelRequestConfig textRequestConfig = ModelRequestConfig.builder()
                .modelName(modelConfig.getTextModel())
                .temperature(0.3)
                .topP(0.85)
                // deepseek-v4-pro 为推理模型，reasoning token 计入 maxTokens，需留足思考+JSON 输出空间
                .maxTokens(16384)
                .build();
        // DeepSeek 非思考模式（默认）即支持 function calling，无需显式注入 thinking/reasoning_effort。
        return new Model(textClientConfig, textRequestConfig);
    }

    /**
     * 构造视觉模型（qwen-vl）。
     * <p>qwen3-vl-plus 思考模式差异化开关（官方默认 false）。
     * A/B 实测（de00002）：分类关 thinking 稳定 PASS 且时延大降；
     * 合规/相关性需要细粒度视觉核查（公章/手印/签名/多字段交叉核对），关 thinking 出现
     * 多种浅读误判（手写填空→伪造、手印真实性→待人工、格式示例当真实输入），故保留 thinking。</p>
     *
     * @param modelConfig   模型配置
     * @param enableThinking 是否开启思考模式
     * @return 视觉模型实例
     */
    private static Model buildVisionModel(AuditModelConfig modelConfig, boolean enableThinking) {
        ModelClientConfig visionClientConfig = ModelClientConfig.builder()
                .clientProvider(modelConfig.getVisionProvider())
                .apiKey(modelConfig.getVisionApiKey())
                .apiBase(modelConfig.getVisionApiBase())
                .timeout(180.0f)
                .maxRetries(3)
                .verifySsl(true)
                .build();
        ModelRequestConfig requestConfig = enableThinking
                ? buildVisionThinkingConfig(modelConfig)
                : buildVisionNoThinkingConfig(modelConfig);
        return new Model(visionClientConfig, requestConfig);
    }

    /**
     * 视觉模型（关 thinking）请求配置：分类子agent使用。
     *
     * @param modelConfig 模型配置
     * @return 关闭思考模式的请求配置
     */
    private static ModelRequestConfig buildVisionNoThinkingConfig(AuditModelConfig modelConfig) {
        ModelRequestConfig config = ModelRequestConfig.builder()
                .modelName(modelConfig.getVisionModel())
                .temperature(0.2)
                .topP(0.85)
                .maxTokens(4096)
                .build();
        config.setExtraField("enable_thinking", false);
        return config;
    }

    /**
     * 构造4个子agent配置Map（数据合并已Java规则化，见AuditPipeline）。
     *
     * @param textModel       文本模型
     * @param visionModel     分类视觉模型
     * @param complianceModel 合规视觉模型
     * @param relevanceModel  相关性视觉模型
     * @return 子agent标识到配置的映射
     */
    private static Map<String, SubAgentConfig> buildSubAgentMap(Model textModel, Model visionModel,
                                                                Model complianceModel, Model relevanceModel) {
        // 每个视觉子agent独立LoadImagesTool实例，保证去重状态互不干扰
        String classifierPrompt = loadResource("audit/prompts/图片分类审核.txt") + TOOL_INSTRUCTION;
        String compliancePrompt = loadResource("audit/prompts/合规性审核.txt") + TOOL_INSTRUCTION;
        String completenessPrompt = loadResource("audit/prompts/完整性审核.txt");
        String relevancePrompt = loadResource("audit/prompts/相关性审核.txt") + TOOL_INSTRUCTION;

        Map<String, SubAgentConfig> subagentMap = new LinkedHashMap<>();
        subagentMap.put("image-classifier", buildSubAgent(
                "image-classifier", "图片分类专家", classifierPrompt, visionModel,
                List.of(new LoadImagesTool("load_images_image-classifier"))));
        subagentMap.put("compliance-reviewer", buildSubAgent(
                "compliance-reviewer", "合规性审核专家", compliancePrompt, complianceModel,
                List.of(new LoadImagesTool("load_images_compliance-reviewer"))));
        subagentMap.put("completeness-reviewer", buildSubAgent(
                "completeness-reviewer", "完整性审核专家", completenessPrompt, textModel, List.of()));
        subagentMap.put("relevance-reviewer", buildSubAgent(
                "relevance-reviewer", "相关性审核专家", relevancePrompt, relevanceModel,
                List.of(new LoadImagesTool("load_images_relevance-reviewer"))));
        return subagentMap;
    }

    /**
     * 补偿框架 rail 初始化链路缺失：deep_agent.DeepAgent.ensureInitialized()
     * 未调用 DeepAgentRail.init()，导致 SubagentRail 注册的 task_tool 从未生效，
     * 请求中 tools 为空（tool_count=0）。这里手动注册 task_tool。
     *
     * @param agent 主DeepAgent实例
     */
    private static void registerTaskTool(DeepAgent agent) {
        ToolCard toolCard = ToolMetadataRegistry.buildToolCard(
                "task_tool", agent.getCard().getId() + ".task_tool", "cn");
        TaskTool taskTool = new TaskTool(agent);
        Tool tool = new LocalFunction(
                toolCard,
                inputs -> {
                    String subagentType = String.valueOf(inputs.get("subagent_type"));
                    String taskDescription = String.valueOf(inputs.get("task_description"));
                    LOG.info("[TASK_TOOL_DELEGATE] subagent_type={}", subagentType);
                    LOG.info("[TASK_TOOL_DELEGATE] task_description={}", taskDescription);
                    return taskTool.delegate(
                            subagentType,
                            taskDescription,
                            inputs.get("parent_session_id") == null
                                    ? null
                                    : String.valueOf(inputs.get("parent_session_id"))
                    );
                }
        );
        agent.registerHarnessTool(tool);
    }

    /**
     * 构造子agent配置。
     *
     * @param id           子agent标识
     * @param name         子agent名称
     * @param systemPrompt 系统提示词
     * @param model        模型实例
     * @param tools        子agent可用工具列表
     * @return 子agent配置
     */
    private static SubAgentConfig buildSubAgent(String id, String name, String systemPrompt,
                                                Model model, List<Tool> tools) {
        SubAgentConfig config = SubAgentConfig.builder()
                .agentCard(AgentCard.builder().id(id).name(id).description(name).build())
                .systemPrompt(systemPrompt)
                .language("cn")
                .maxIterations(10)
                .model(model)
                .tools(new ArrayList<>(tools))
                .isRestrictToWorkDir(false)
                .build();
        // 子 agent 默认未开启 task loop，导致 invoke() 直接返回空壳（不执行模型推理）。
        // 这里显式开启，让子 agent 真正跑 ReAct 循环调用视觉模型。
        config.setEnableTaskLoop(true);
        return config;
    }

    /**
     * 视觉模型（开 thinking）请求配置：合规/相关性各建一份，支持并行执行。
     *
     * @param modelConfig 模型配置
     * @return 开启思考模式的请求配置
     */
    private static ModelRequestConfig buildVisionThinkingConfig(AuditModelConfig modelConfig) {
        ModelRequestConfig config = ModelRequestConfig.builder()
                .modelName(modelConfig.getVisionModel())
                .temperature(0.2)
                .topP(0.85)
                .maxTokens(4096)
                .build();
        config.setExtraField("enable_thinking", true);
        return config;
    }

    /**
     * 从classpath加载资源文件内容。
     *
     * @param resourcePath 资源路径
     * @return 资源文件文本内容
     */
    private static String loadResource(String resourcePath) {
        try (InputStream in = AuditAgentFactory.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Resource not found on classpath: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load resource: " + resourcePath, e);
        }
    }
}
