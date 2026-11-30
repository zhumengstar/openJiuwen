/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.multipart;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.OpenAiModelClientFactory;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.rail.VersatileDelegateRail;
import com.openjiuwen.edp.tools.CallVersatileTool;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 附件委托链路验证用 ReActAgent 装配（可选激活）。
 *
 * <p>默认关闭（demo.agent-mode 缺省走引擎 DeepAgent 装配）。设置
 * {@code demo.agent-mode=react} 后本配置提供 ReActAgent 的
 * {@link AgentFactory} Bean，经 DFX-002 per-Task 链路创建 ReActAgent，
 * 验证附件 manifest 从入站 multipart 到出站 A2A 委托的完整链路。</p>
 *
 * <p>背景与装配方式：</p>
 * <ul>
 *     <li>core 0.1.15 的 DeepAgent 路径（executeCoreLoopRound）不透传
 *     inputs.run_context 到任务 metadata，VersatileDelegateRail 无法解析
 *     attachmentRef；ReActAgent.invoke/invokeForStream 存在 copyInvokeExtra
 *     透传，链路完整。</li>
 *     <li>ext 层 per-Task 模式下请求由 agentManager.acquire() 经
 *     AgentFactory 创建 agent，覆盖 handler Bean（@Primary）无法改变执行
 *     实例；但 {@code EdpAgentFactoryAutoConfiguration} 声明了
 *     {@code @ConditionalOnMissingBean(AgentFactory.class)}，业务侧提供
 *     AgentFactory Bean 即可整体替换 per-Task 工厂，这是正确的覆盖点。</li>
 * </ul>
 *
 * @since 2026-09-11
 */
@Configuration
@ConditionalOnProperty(name = "demo.agent-mode", havingValue = "react")
public class ReactAgentConfig {
    private static final String PROMPT_SECTION_NAME = "demo-react-instructions";

    private static final String PROMPT_SECTION = """
            你是贷后资料审查 Agent。用户消息可能携带 [ATTACHMENTS] 附件清单。

            处理规则：
            1. 需要审查附件内容时，调用 call_versatile 工具委托远端全能 Agent 处理；
            2. 委托时必须把附件清单中的条目以 attachmentRef 形式填入工具调用的 attachments 字段，
               不要手写 bytesBase64；
            3. 远端返回后，基于其结果向用户输出最终审查结论。""";

    /**
     * 提供 ReActAgent 的 per-Task 工厂 Bean，覆盖引擎 EdpAgentFactory
     * （后者 @ConditionalOnMissingBean(AgentFactory.class) 让位）。
     *
     * @param apiKey DeepSeek API key（复用 deep-agent.backend.api_key 配置）
     * @param apiBase OpenAI 兼容 API base（复用 deep-agent.backend.api_base 配置）
     * @param modelName 模型名（复用 deep-agent.model.model 配置）
     * @return 创建 ReActAgent 的 AgentFactory
     */
    @Bean
    public AgentFactory reactAgentFactory(@Value("${deep-agent.backend.api_key:}") String apiKey,
            @Value("${deep-agent.backend.api_base:}") String apiBase,
            @Value("${deep-agent.model.model:deepseek-chat}") String modelName) {
        return new AgentFactory() {
            @Override
            public Object create() {
                return buildReactAgent(apiKey, apiBase, modelName);
            }

            @Override
            public void destroy(Object agent) {
                // ReActAgent 最小装配无外部资源（LLM client 共享静态工厂），无需清理
            }
        };
    }

    private static ReActAgent buildReactAgent(String apiKey, String apiBase, String modelName) {
        AgentCard card = AgentCard.builder().id("loan-file-reviewer-react")
                .name("LoanFileReviewerReact")
                .description("attachment manifest delegation demo (ReActAgent, issue #245)").build();
        ReActAgent agent = new ReActAgent(card);

        // 模型配置必须写入 ReActAgentConfig：railedModelCall 以 config.getModelName()
        // 作为请求 model 参数（setLlm 只覆盖 Model 实例，不影响 config.modelName）。
        // configure() 会重建 promptBuilder，因此 prompt section 必须在其后追加。
        Model.registerFactory(new OpenAiModelClientFactory());
        if (!(agent.getConfig() instanceof ReActAgentConfig config)) {
            throw new IllegalStateException("ReActAgent must expose a ReActAgentConfig instance");
        }
        config.configureModelClient("OpenAI", apiKey, apiBase, modelName, false);
        agent.configure(config);
        agent.addPromptBuilderSection(PROMPT_SECTION_NAME, PROMPT_SECTION, 10);

        agent.getAbilityManager().add(CallVersatileTool.build().getCard());
        agent.registerRail(new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null, null, null,
                null, null, null));
        return agent;
    }
}
