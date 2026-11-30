/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.format.ApiFormatRegistry;
import com.openjiuwen.gateway.format.ApiFormatSpec;
import com.openjiuwen.gateway.format.PayloadTranslator;
import com.openjiuwen.gateway.route.CredentialDecrypter;
import com.openjiuwen.gateway.route.LlmParams;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 模型连通校验（M2 收编）——管理面/用户面「模型测试」共用：真实调一次上游 chat/completions
 * 返回模型完整回复（比 ping 可靠）。原逻辑在 lead ModelConfigController.test（无超时 RestTemplate），
 * 收编后统一 30s 超时（测试场景不该挂起）。
 * 
 * <p><b>端点校验（M3 用户侧 BYOK）</b>：{@link #validateUserEndpoint(String)} 仅做格式校验
 * （http/https + host 非空）。2026-09-09 用户决策移除原 SSRF 私网段/DNS 判段——云 VPC 会把
 * 公网服务域名解析到 100.64/10 云内 VIP，DNS 判段误杀合法端点；
 * 与管理面"内网 http 上游是既有现实"的信任口径对齐。注意：http 端点 API Key 明文传输，由配置者自担。
 * 
 * <p>失败抛异常（消息含状态码/响应体摘要），调用方包装为 {ok:false, message}。
 *
 * @since v1.0.0
 */
public final class ModelValidator {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 测试请求总超时：管理面弹框场景 30s 足够（原实现无超时可挂起，收编时补上）。 */
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(30);

    private final CredentialDecrypter decrypter;

    public ModelValidator(CredentialDecrypter decrypter) {
        this.decrypter = decrypter;
    }

    /**
     * 真实调一次模型验证连通。
     *
     * @param m 模型配置。
     * @param prompt 测试问题（空则默认「回复 OK」）
     * @return 模型完整回复文本（choices[0].message.content）
     * @throws java.io.IOException 上游非 200 / 超时 / 响应无法解析
     * @throws InterruptedException 请求线程被中断
     */
    public String testChat(ModelConfigEntity m, String prompt) throws java.io.IOException, InterruptedException {
        return testChatDetailed(m, prompt).reply();
    }

    /**
     * 测试结果：reply=模型回复；upstreamModel=上游响应里自报的实际服务模型（OpenAI 兼容端点均有）；
     * payload=实际发出的请求体（批2：经格式翻译，含思考字段/钳制后的参数——格式配错一眼可见）；
     * warnings=翻译层告警（参数越界钳制 / 模型族不可关思考等中文消息）。
     */
    public record TestChatResult(String reply, String upstreamModel,
                                Map<String, Object> payload, List<String> warnings) {
        /**
         * 兼容旧调用（模型连通校验不关心 payload 时）。 
         *
         * @param reply 回复。
         * @param upstreamModel 上游模型。
         */
        public TestChatResult(String reply, String upstreamModel) {
            this(reply, upstreamModel, null, List.of());
        }
    }

    /**
     * 连通测试（带回显）：上游对未知模型名可能静默回落默认模型——测试"通过"不代表配置的模型
     * 真的在服务。回显 upstreamModel 供调用方核对配置与实际是否一致。
     * <p>批2：请求体走格式翻译链（ApiFormatRegistry + LlmParams + PayloadTranslator）——
     * 测试真实发出配置参数（温度/topP/思考字段），与生产通道同构，格式配错/参数越界直接暴露。
     *
     * @param m 参数 m。
     * @param prompt 提示词。
     * @return 返回处理结果。
     * @throws java.io.IOException 上游调用/响应解析失败（含 JsonProcessingException）
     * @throws InterruptedException 请求线程被中断
     */
    public TestChatResult testChatDetailed(ModelConfigEntity m, String prompt)
            throws java.io.IOException, InterruptedException {
        String question = (prompt == null || prompt.isBlank()) ? "回复 OK" : prompt;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", m.getModel());
        payload.put("messages", List.of(
                Map.of("role", "system", "content", "你是测试助手，简洁回答"),
                Map.of("role", "user", "content", question)));
        // 格式翻译（与 LlmGatewayClient/DirectLlmClient 同链）：temperature null → 0.3（测试侧兜底，
        // 保持批2 前测试行为——测试调用始终有明确温度，不依赖模型行/通道默认）
        ApiFormatSpec spec = ApiFormatRegistry.forModelConfig(m.getProvider(), m.getApiBase(), m.getModel());
        LlmParams params = LlmParams.fromJsonOrNull(m.getParams()).orElse(null);
        if (params == null) {
            params = LlmParams.EMPTY;
        }
        if (params.temperature() == null) {
            params = params.withTemperature(0.3);
        }
        PayloadTranslator.TranslationResult tr = PayloadTranslator.apply(payload, params, spec, m.getModel());
        String apiKey = decrypter.decrypt(m.getApiKeyEncrypted());
        String url = m.getApiBase().replaceAll("/+$", "") + "/chat/completions";
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(TEST_TIMEOUT)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(tr.payload()),
                        StandardCharsets.UTF_8))
                .build();
        java.net.http.HttpResponse<String> resp = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10)).build()
                .send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("上游 HTTP " + resp.statusCode() + ": "
                    + truncate(resp.body(), 200).orElse(""));
        }
        JsonNode root = MAPPER.readTree(resp.body());
        String reply = root.path("choices").path(0).path("message").path("content").asText("");
        String upstreamModel = root.path("model").asText("");
        return new TestChatResult(reply, upstreamModel, tr.payload(), tr.warnings());
    }

    // ===================== 端点校验（用户侧 BYOK）=====================

    /**
     * 用户提交的自定义端点过检（创建/更新/连通测试前都必须调用）。
     * <p>2026-09-09 用户决策：移除原 SSRF 校验（https-only + 禁 localhost/内网/保留段 + DNS 判段），
     * 仅保留格式校验（http/https + host 非空）。背景：云 VPC 会把公网服务
     * 域名解析到 100.64/10 云内 VIP，DNS 判段误杀合法端点，且内网模型服务是
     * 合法 BYOK 场景（与管理面信任口径一致）。http 端点 API Key 明文传输，由配置者自担。
     *
     * @param apiBase 待校验的 API 基础地址。
     * @throws IllegalArgumentException 格式违规时给出用户可读的原因
     */
    public void validateUserEndpoint(String apiBase) {
        if (apiBase == null || apiBase.isBlank()) {
            throw new IllegalArgumentException("API 地址不能为空");
        }
        URI uri;
        try {
            uri = URI.create(apiBase.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("API 地址格式不正确");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException("API 地址必须以 http:// 或 https:// 开头");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("API 地址缺少主机名");
        }
    }

    private static Optional<String> truncate(String msg, int maxLen) {
        if (msg == null) {
            return Optional.empty();
        }
        return Optional.of(msg.length() <= maxLen ? msg : msg.substring(0, maxLen));
    }
}
