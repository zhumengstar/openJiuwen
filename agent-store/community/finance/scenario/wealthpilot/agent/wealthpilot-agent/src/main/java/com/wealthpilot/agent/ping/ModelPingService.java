/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.ping;

import com.openjiuwen.core.foundation.llm.model_clients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.wealthpilot.agent.registry.ModelFactory;
import com.wealthpilot.common.config.WealthpilotProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 模型连通性测试（移植 Python backend/app/api/admin_model.py 的 _ping：
 * 用给定参数发一次最小请求，返回 {ok, latency_ms, preview} / {ok:False, error}）。
 *
 * <p>与 Python 的差异（协议适配，行为等效）：</p>
 * <ul>
 * <li>Python 走 Anthropic 协议子类（GLMGatewayClient/GLMNoThinkingClient）；
 * Java 直接 new SDK OpenAiCompatibleModelClient（构造器签名 (ModelRequestConfig,
 * ModelClientConfig)，javap 实证），OpenAI 协议路由由 ModelFactory.normalizeBaseUrl
 * 剥 /compatible 后缀命中（spike 结论见该方法注释）。</li>
 * <li>thinking 开关经 invoke 的 extraFields 末位参数注入（0.1.15 起 ModelInvokeOptions
 * 被删除，10 参 invoke 的 Map 末参即原 options.extraFields 通道）；
 * {budget} 用被测行/草稿自带的 thinking_budget 替换（对齐 Python
 * _ping 的 {@code int(thinking_budget or 1024)}），不用全局 yml 配置。</li>
 * <li>max_tokens=512 而非 Python 名义值 16：spike 实证本网关模型"始终思考"，16 token
 * 全被 reasoning 吃掉、正文恒空（finish_reason=length）；Python 的 GLMGatewayClient
 * 守卫实际也把 16 抬升到 budget+6144=7168，512 对齐"preview 有正文"的真实行为
 * （256 仍偶发被 reasoning 吃满，实测抬到 512 稳定）。</li>
 * <li>0.1.15 的 invoke 为同步返回（原 CompletableFuture.get(timeout) 包装移除），
 * 超时由 clientConfig.timeout(30s) 生效（对齐 Python timeout=30.0）。</li>
 * </ul>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class ModelPingService {
    /**
     * Python admin_model.py _ping: client.invoke("ping", max_tokens=16) —— prompt 逐字抄原文
     */
    static final String PING_PROMPT = "ping";

    /** 见类注释：16 会被 reasoning 吃光，正文恒空；512 给 reasoning 留足余量（spike 实证：
     */
    static final int PING_MAX_TOKENS = 512;

    /**
     * Python _ping 的 ModelClientConfig(timeout=30.0, max_retries=0)
     */
    private static final double PING_TIMEOUT_SECONDS = 30.0;

    private static final int PREVIEW_MAX_CHARS = 100;

    private final WealthpilotProperties properties;

    /**
     * ModelPingService.
     *
     * @param properties properties
     */
    public ModelPingService(WealthpilotProperties properties) {
        this.properties = properties;
    }

    /**
     * 对齐 Python _ping 返回体：成功 {ok, latency_ms, preview}；失败 {ok:false, error}
     *
     * @param ok ok
     * @param latencyMs latencyMs
     * @param preview preview
     * @param error error
     * @return result
     * @since 0.1.0
     */
    public record PingResult(boolean ok, Long latencyMs, String preview, String error) {
    }

    /**
     *
     * @param thinkingBudget 被测行/草稿自带的 thinking_budget（Python _ping 形参 thinking_budget，
     * @param thinking       true=主对话用途（开 thinking 模板）；false=初印象用途（低思考档模板，
     */
    public PingResult ping(String baseUrl, String token, String model,
                           Integer thinkingBudget, boolean thinking) {
        ModelFactory.ensureFactoriesRegistered();
        WealthpilotProperties.Llm llm = properties.getLlm();

        // Python: int(thinking_budget or 1024)
        int effectiveBudget = (thinkingBudget == null || thinkingBudget == 0) ? 1024 : thinkingBudget;

        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey(token == null ? "" : token)
                .apiBase(ModelFactory.normalizeBaseUrl(baseUrl))
                .timeout(PING_TIMEOUT_SECONDS)
                .maxRetries(0)
                .verifySsl(false)
                .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(model)
                .maxTokens(PING_MAX_TOKENS)
                .build();

        Map<String, Object> extraFields = ModelFactory.parseExtraFields(
                thinking ? llm.getThinkingExtraFields() : llm.getNoThinkingExtraFields(),
                effectiveBudget).orElse(null);

        OpenAiCompatibleModelClient client = new OpenAiCompatibleModelClient(requestConfig, clientConfig);
        long start = System.nanoTime();
        try {
            // 0.1.15 十参 invoke：(messages, systemPrompt, temperature, topP, stop, maxTokens,
            // user, outputParser, timeout, extraFields)；null 项回落 requestConfig/clientConfig，
            // extraFields 即原 ModelInvokeOptions.extraFields 通道
            AssistantMessage message = client.invoke(
                    List.of(new UserMessage(PING_PROMPT)),
                    null, null, null, null, null, null, null, null,
                    extraFields == null || extraFields.isEmpty() ? null : extraFields);
            long latencyMs = Math.round((System.nanoTime() - start) / 1_000_000.0);
            return new PingResult(true, latencyMs, previewOf(message), null);
        } catch (Exception e) {
            // G.CON.10：InterruptedException 不单独捕获恢复中断惯用法，并入统一失败路径
            // （一次性连通性探测，请求线程即刻返回，无后续阻塞操作受中断位影响）
            return failure(model, e);
        }
    }

    /**
     * Python: text = content if isinstance(content, str) else str(content or ""); text.strip()[:100]
     *
     * @param message message
     * @return result
     */
    private static String previewOf(AssistantMessage message) {
        Object content = message == null ? null : message.getContent();
        String text = content instanceof String s ? s : String.valueOf(content == null ? "" : content);
        String preview = text.strip();
        return preview.length() > PREVIEW_MAX_CHARS ? preview.substring(0, PREVIEW_MAX_CHARS) : preview;
    }

    /**
     * Python: {"ok": False, "error": f"{type(e).__name__}: {e}"}；嵌套异常解包真因
     *
     * @param model model
     * @param e e
     * @return result
     */
    private PingResult failure(String model, Exception e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String error = cause.getClass().getSimpleName() + ": " + cause.getMessage();

        // 只打模型名与错误串，严禁输出 token/baseUrl 查询串
        log.warn("Model ping failed: model={} error={}", model, error);
        return new PingResult(false, null, null, error);
    }
}
