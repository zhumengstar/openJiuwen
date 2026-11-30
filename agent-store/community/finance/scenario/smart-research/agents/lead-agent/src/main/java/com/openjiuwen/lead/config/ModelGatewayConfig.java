/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.config;

import com.openjiuwen.gateway.client.LlmGatewayClient;
import com.openjiuwen.gateway.client.ModelValidator;
import com.openjiuwen.gateway.route.CredentialDecrypter;
import com.openjiuwen.gateway.route.ModelRouter;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.mvp.runtime.modelroute.GatewayRouteWiring;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * model-gateway 接线（M1 搬家配套 + M2 client 域 bean + M3 会话覆盖）：
 * <ul>
 *   <li>{@link CredentialDecrypter} bean——gateway 解密 model_config.api_key_encrypted
 *       用（密钥材料不出 lead 的 AesUtil，gateway 只拿函数）；</li>
 *   <li>{@link LlmGatewayClient}——代理通道上游转发收编（M2），LlmProxyController 薄壳调用；</li>
 *   <li>{@link ModelValidator}——模型连通测试收编（M2），管理面/用户面 test 端点薄壳调用；</li>
 *   <li>{@code @PostConstruct} 补一次 {@link GatewayRouteWiring#ensure()}（bootstrap 平台默认 +
 *       ProgressLogger 日志观察者；MvpConfig.get() 内已接，此处双保险，均幂等），并接线
 *       会话覆盖查询（M3 写作模型卡 → conversation.model_config_id → 写作链解析最优先）。</li>
 * </ul>
 * gateway RouteService（@Service）由 LeadAgentApplication 扫描 com.openjiuwen.gateway 装配，
 * 其 @PostConstruct 自行 ModelRouter.setRouteLookup(this)。
 *
 * @since v1.0.0
 */
@Configuration
public class ModelGatewayConfig {
    private final ConversationService conversationService;

    public ModelGatewayConfig(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    /**
     * 凭证解密器。
     *
     * @param aes 参数 aes。
     * @return 返回凭证解密器的结果。
     */
    @Bean
    public CredentialDecrypter credentialDecrypter(AesUtil aes) {
        return aes::decrypt;
    }

    /**
     * 执行 llmGatewayClient 相关逻辑。
     *
     * @param recorder 记录器。
     * @param decrypter 解密器。
     * @return 返回处理结果。
     */
    @Bean
    public LlmGatewayClient llmGatewayClient(com.openjiuwen.gateway.config.TokenRecorder recorder,
                                             CredentialDecrypter decrypter) {
        return new LlmGatewayClient(recorder, decrypter);
    }

    /**
     * 模型校验器。
     *
     * @param decrypter 解密器。
     * @return 返回模型校验器的结果。
     */
    @Bean
    public ModelValidator modelValidator(CredentialDecrypter decrypter) {
        return new ModelValidator(decrypter);
    }

    /**
     * 执行 wireGatewayRouter 相关逻辑。
     */
    @PostConstruct
    public void wireGatewayRouter() {
        GatewayRouteWiring.ensure();
        // M3 会话覆盖接线：写作模型卡（用户面）把覆盖模型写 conversation.model_config_id、
        // 高级参数折叠区写 conversation.params，写作链解析点（ReActChapterWriter →
        // resolveForSession）经此 SPI 查询——幂等，仅 lead 注入
        ModelRouter.setSessionOverride(conversationService::findSessionOverride);
    }
}
