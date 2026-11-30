/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.config;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.DashScopeModelClientFactory;
import com.openjiuwen.core.foundation.llm.model_clients.OpenAiModelClientFactory;
import com.openjiuwen.core.foundation.llm.model_clients.OpenRouterModelClientFactory;
import com.openjiuwen.core.foundation.llm.model_clients.SiliconFlowModelClientFactory;
import com.openjiuwen.gateway.config.TokenRecorder;
import com.openjiuwen.mvp.runtime.InvokeWrappingModelClientFactory;
import com.openjiuwen.mvp.runtime.TimeoutPassthroughModelClientFactory;
import com.openjiuwen.mvp.runtime.TokenRecordingModelClient;
import com.openjiuwen.mvp.runtime.TokenRecordingModelClientFactory;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;

/**
 * 令牌记录配置。
 *
 * @since v1.0.0
 */
@Configuration
public class TokenRecordingConfig {
    private static final Logger log = LoggerFactory.getLogger(TokenRecordingConfig.class);

    private final TokenRecorder recorder;

    /**
     * A++ 件2：stream→invoke 包装开关。true=stream 委托 invoke 单 chunk（换行无损，但**无 token 级流式**）。
     *
     * <p><b>默认 false（2026-10-13 反转）</b>：本开关 2026-09-24 A++ 转正时（{@code d2de72df7}）被置为默认开，
     * 代价是**对话框失去流式输出**（stream 被包装成单 chunk 一次性返回）。灰度上一直靠启动参数
     * {@code -Dwriting.invoke-wrapping.enabled=false} 手工救回流式，但**该参数只存在于服务器上的
     * start-lead.sh，仓库零记录** → 换环境/重建即静默丢失，且要等用户发现「怎么不流式了」才知道。
     * 故此处把默认值反转为 false，让「有流式」成为版本受控的默认行为；需要 A++ 换行无损时，
     * 由 .env 显式置 {@code WRITING_INVOKE_WRAPPING_ENABLED=true}。
     *
     * <p>⚠️ 根因未消：agent-core 流式链路 {@code isBlank(chunk)} 仍会把只含 {@code \n} 的 chunk 当空丢弃
     * （标题与正文粘连）。上游 develop 已把该判据改为 {@code !isEmpty()}，升级 agent-core 后即可
     * 同时要流式与换行，本开关可退休。
     */
    @Value("${writing.invoke-wrapping.enabled:false}")
    private boolean isInvokeWrappingEnabled;

    /** MR-2a：配置超时透传开关（默认开——route.timeout 配置 >180s 才注入，治「600s 形同虚设被 180s 网络层打断」）。 */
    @Value("${writing.model.timeout-passthrough.enabled:true}")
    private boolean isTimeoutPassthroughEnabled;

    /** MR-2b：零产出超时重试次数（默认 2——挂起快速失败后重开重试；中途停流不重试交 Continue+门禁）。 */
    @Value("${writing.model.timeout-retries:2}")
    private int modelTimeoutRetries;

    public TokenRecordingConfig(TokenRecorder recorder) {
        this.recorder = recorder;
    }

    /**
     * 注册令牌记录。
     */
    @PostConstruct
    public void registerTokenRecording() {
        TokenRecordingModelClient.setRecorder(recorder);  // gateway TokenUsageRecorderImpl（@Component）
        // A++ 件2：InvokeWrapping 包在 TokenRecording 外侧（stream→this.invoke→TokenRecording.invoke 记账→真实HTTP）
        // registerFactory 按 providerName 覆盖，故只注册最外层 InvokeWrapping（其 delegate=TokenRecordingModelClientFactory）
        registerWithWrapping("OpenAI", new OpenAiModelClientFactory());
        registerWithWrapping("DashScope", new DashScopeModelClientFactory());
        registerWithWrapping("OpenRouter", new OpenRouterModelClientFactory());
        registerWithWrapping("SiliconFlow", new SiliconFlowModelClientFactory());
        log.info("TokenRecordingModelClientFactory registered for OpenAI/DashScope/OpenRouter/SiliconFlow"
                + " (invoke-wrapping={}, timeout-passthrough={}, timeout-retries={})",
                isInvokeWrappingEnabled, isTimeoutPassthroughEnabled, modelTimeoutRetries);
    }

    private void registerWithWrapping(String providerName, Model.ModelClientFactory rawFactory) {
        // 内层：TokenRecording 包装原 factory（token 记账）
        TokenRecordingModelClientFactory tokenRecording = new TokenRecordingModelClientFactory(providerName,
                rawFactory);
        Model.ModelClientFactory inner = tokenRecording;
        if (isInvokeWrappingEnabled) {
            // 外层：InvokeWrapping 包装 TokenRecording（stream→invoke 单 chunk，换行无损）
            inner = new InvokeWrappingModelClientFactory(providerName, tokenRecording);
        }
        if (isTimeoutPassthroughEnabled) {
            // 最外层：MR-2a/2b 超时透传+零产出重试（timeout 改写直达真实 HTTP 客户端，每层显式转发参数）
            Model.registerFactory(new TimeoutPassthroughModelClientFactory(providerName, inner, modelTimeoutRetries));
        } else {
            Model.registerFactory(inner);
        }
    }
}
