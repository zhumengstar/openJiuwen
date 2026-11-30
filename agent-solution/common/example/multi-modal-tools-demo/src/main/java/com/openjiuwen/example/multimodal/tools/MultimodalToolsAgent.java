/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import com.openjiuwen.agents.multimodal.MultimodalObservationTools;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.ObservationToolSuite;
import com.openjiuwen.agents.multimodal.desktop.LocalRobotConnector;
import com.openjiuwen.agents.multimodal.tools.DocumentExtractTool;
import com.openjiuwen.agents.multimodal.tools.VoteTool;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 装配好多模态图片工具的 ReActAgent。
 *
 * <p>七个工具共用同一个 {@link ObservationToolServices}（同一个图片资产缓存），因此任一工具产出的派生图都能以
 * {@code asset:<assetId>} 交给其他工具继续处理，例如先 {@code image_crop} 再把裁剪结果交给 {@code vote_answer}：</p>
 * <ul>
 *   <li>{@code image_observe}、{@code image_crop}、{@code image_rotate}、{@code image_resize}、
 *       {@code desktop_screenshot}：通过 {@link ObservationToolSuite#registerOnto} 一次挂载；</li>
 *   <li>{@code document_extract}、{@code vote_answer}：需要注入视觉模型，门面不负责，按同样的替换语义单独挂载。</li>
 * </ul>
 *
 * <p>用完调用 {@link #close()} 卸载全部工具。</p>
 *
 * @since 2026-10-22
 */
public final class MultimodalToolsAgent implements AutoCloseable {
    /** Agent 标识。 */
    public static final String AGENT_ID = "multimodal_tools_agent";

    /** 系统提示词：说明各工具的分工与使用顺序。 */
    static final String SYSTEM_PROMPT = """
            你是图片与文档页面的视觉问答助手，只能依据图片中实际看到的内容作答，不要根据文件名或路径猜测内容。

            可用工具（source 支持本地路径、http(s) URL、data URL，或其他工具返回的 asset:<assetId>）：
            - image_observe：查看一张或多张图片，回答前必须先用它看图。看局部细节时可给某一项带 region（原图像素坐标），
              并用 min_side 放大小区域。
            - image_crop / image_rotate / image_resize：裁剪、旋转、缩放，结果图会直接展示给你，并返回 asset.assetId；
              之后可用 asset:<assetId> 继续处理或交给其他工具。region 始终是该次 source 的像素坐标。
            - desktop_screenshot：截取本机桌面，只在用户要求查看屏幕时使用。
            - document_extract：对文档页面做一次结构化提取（版面、表格、图表、文本与数字及其位置），只描述不作答。
              页面信息密集、问题涉及多处数字时先用它提取，可用 focus 指明关注点（如某张表格）。
            - vote_answer：对「问题 + 图片」并行多次采样后多数投票。数字难读、表格密集、小字或你对读数没有把握时，
              用原问题和相关图片（可以是裁剪后的 asset:<assetId>）调用它核对；
              已用 document_extract 提取过时，把提取结果原文作为 context 传入（context 与图片冲突时以图片为准）。
              投票结果与你的读数不一致时，以投票结果为准。

            最终回复：先给出答案，再用一两句话说明依据（在哪张图、哪个位置看到）。
            """;

    private static final int MAX_ITERATIONS = 12;

    private final ReActAgent agent;
    private final ObservationToolServices services;
    private final ObservationToolSuite.Registration suiteRegistration;
    private final List<String> extraToolIds = new ArrayList<>();

    /**
     * 构建 Agent 并挂载全部工具。
     *
     * @param config 视觉模型配置
     */
    private MultimodalToolsAgent(DemoModelConfig config) {
        this.agent = createAgent(config);
        this.services = ObservationToolServices.createDefault();
        this.suiteRegistration = ObservationToolSuite.registerOnto(agent, services, new LocalRobotConnector());
        DocumentExtractTool extractTool = MultimodalObservationTools.createDocumentExtractTool(services,
                config.buildExtractModel());
        mount(extractTool);
        VoteTool voteTool = MultimodalObservationTools.createVoteTool(services, config.buildVoteModel());
        mount(voteTool);
    }

    /**
     * 按配置装配 Agent。
     *
     * @param config 视觉模型配置，必须带 API Key
     * @return 装配好的 Agent
     * @throws IllegalStateException 未配置 API Key 时抛出
     */
    public static MultimodalToolsAgent create(DemoModelConfig config) {
        config.requireApiKey();
        return new MultimodalToolsAgent(config);
    }

    /**
     * 返回底层 ReActAgent。
     *
     * @return agent
     */
    public ReActAgent agent() {
        return agent;
    }

    /**
     * 返回工具共用的服务包。
     *
     * @return 服务包
     */
    public ObservationToolServices services() {
        return services;
    }

    /**
     * 返回已挂载的全部工具 id。
     *
     * @return 工具 id 列表
     */
    public List<String> toolIds() {
        List<String> ids = new ArrayList<>(suiteRegistration.toolIds());
        ids.addAll(extraToolIds);
        return ids;
    }

    /**
     * 执行一次问答。
     *
     * @param query          用户消息
     * @param conversationId 会话 id
     * @return Agent 结果
     */
    public Object ask(String query, String conversationId) {
        try {
            return Runner.runAgent(agent, Map.of("query", query, "conversation_id", conversationId), null, null);
        } finally {
            // 会话里保存了图片 base64，问完即释放，避免多次运行后堆积
            Runner.release(conversationId).toCompletableFuture().join();
        }
    }

    /**
     * 卸载全部工具。
     */
    @Override
    public void close() {
        suiteRegistration.uninstall();
        AbilityManager abilities = agent.getAbilityManager();
        for (String id : extraToolIds) {
            if (abilities != null) {
                abilities.remove(id);
            }
            Runner.resourceMgr().removeTool(id, null, TagMatchStrategy.ALL, true);
        }
        extraToolIds.clear();
    }

    /**
     * 按替换语义挂载一个工具，与 {@link ObservationToolSuite} 的挂载方式一致。
     *
     * @param tool 工具
     */
    private void mount(Tool tool) {
        String id = tool.getCard().getId();
        if (Runner.resourceMgr().getTool(id, null, TagMatchStrategy.ALL) != null) {
            Runner.resourceMgr().removeTool(id, null, TagMatchStrategy.ALL, true);
        }
        AbilityManager abilities = agent.getAbilityManager();
        if (abilities != null) {
            abilities.remove(id);
            abilities.add(tool.getCard());
        }
        Runner.resourceMgr().addTool(tool, null);
        extraToolIds.add(id);
    }

    /**
     * 创建配置好视觉模型与系统提示词的 ReActAgent。
     *
     * @param config 视觉模型配置
     * @return agent
     */
    private static ReActAgent createAgent(DemoModelConfig config) {
        AgentCard card = AgentCard.builder()
                .id(AGENT_ID)
                .name(AGENT_ID)
                .description("多模态图片工具示例：查看、裁剪、旋转、缩放图片，截取桌面，"
                        + "结构化提取文档内容，并对难读内容多数投票核对")
                .build();
        ReActAgent agent = new ReActAgent(card);
        ReActAgentConfig agentConfig = ReActAgentConfig.builder()
                .promptTemplate(List.of(Map.of("role", "system", "content", SYSTEM_PROMPT)))
                .maxIterations(MAX_ITERATIONS)
                .build()
                .configureModelClient(config.provider(), config.apiKey(), config.apiBase(), config.modelName(),
                        config.isSslVerify());
        ModelRequestConfig requestConfig = agentConfig.getModelConfigObj();
        requestConfig.setTemperature(config.agentTemperature());
        requestConfig.setMaxTokens(config.maxTokens());
        agent.configure(agentConfig);
        return agent;
    }
}
