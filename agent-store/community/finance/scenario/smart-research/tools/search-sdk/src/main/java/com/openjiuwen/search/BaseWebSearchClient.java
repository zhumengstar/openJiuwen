/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.citation.CitationSession;
import com.openjiuwen.framework.citation.RuntimeCitationRecorder;
import com.openjiuwen.framework.citation.WebCitationExtractor;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 网页搜索客户端基类：封装公共 HTTP 流程（Bearer 鉴权、超时、状态码、异常兜底）。
 * 
 * <p>默认路径 {@code POST {baseUrl}/web-search}；跨协议源可覆盖 {@link #path()}（如
 * 平台服务接口）、鉴权可覆盖 {@link #authHeader()}（返回 null=无鉴权）、凭证判定
 * 可覆盖 {@link #hasCredential()}（无 api-key 源按 baseUrl/appId 等判定）。子类提供
 * 配置取值与请求体/响应解析。
 *
 * @since v1.0.0
 */
public abstract class BaseWebSearchClient implements SearchClient {
    /**
     * ObjectMapper 字段。
     */
    protected static final ObjectMapper M = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    /**
     * 后端标识（日志用）。 
     *
     * @return 返回名称的结果。
     */
    protected abstract String name();

    /**
     * 检索基址（协议+主机+端口；不含路径，路径见 {@link #path()}）。 
     *
     * @return 返回基础URL的结果。
     */
    protected abstract String baseUrl();

    /**
     * API Key（可为空=无密钥源）。 
     *
     * @return 返回API键的结果。
     */
    protected abstract String apiKey();

    /**
     * 超时秒。 
     *
     * @return 返回超时秒的结果。
     */
    protected abstract int timeoutSeconds();

    /**
     * 构造请求体。 
     *
     * @param keyword 关键词。
     * @return 返回构建请求体的结果。
     * @throws IOException 请求体序列化失败。
     */
    protected abstract String buildBody(String keyword) throws IOException;

    /**
     * 构造请求体（带站点白名单，2026-09-22 事前定向扩展）。
     * 
     * <p>默认实现丢弃 domains 直接走单参版——<b>不支持站点参数的源自然回落「事后过滤兜底」</b>
     * （如 Petal 源经实测无任何站点约束能力）；原生支持站点参数的源覆写本方法
     * 把白名单透传给引擎，检索结果本身即白名单内。 
     *
     * @param keyword 关键词。
     * @param domains 域名列表。
     * @return 返回构建请求体的结果。
     * @throws IOException 请求体序列化失败。
     */
    protected String buildBody(String keyword, List<String> domains) throws IOException {
        return buildBody(keyword);
    }

    /**
     * 解析响应为素材文本。 
     *
     * @param json JSON。
     * @return 返回解析结果列表的结果。
     * @throws IOException 响应 JSON 解析失败。
     */
    protected abstract String parseResults(String json) throws IOException;

    /**
     * 请求路径（默认 {@code /web-search}；Petal/博查风格）。
     * 
     * <p>跨协议源覆盖：平台服务可指定完整接口路径（如 {@code /ai/aigc/smart/netSearch}）。
     *
     * @return 返回路径的结果。
     */
    protected String path() {
        return "/web-search";
    }

    /**
     * Authorization 请求头值（默认 {@code Bearer {apiKey}}；apiKey 为空返回 {@link Optional#empty()}=不发鉴权头）。
     * 
     * <p>无鉴权的平台服务源覆盖返回 {@link Optional#empty()}；后续平台若要求 AppKey/签名，子类在此构造即可。
     *
     * @return 返回认证请求头的结果。
     */
    protected Optional<String> authHeader() {
        String k = apiKey();
        return (k == null || k.isBlank()) ? Optional.empty() : Optional.of("Bearer " + k);
    }

    /**
     * 是否具备调用凭证（默认 apiKey 非空）。
     * 
     * <p>无 api-key 的源（如平台服务）覆盖为 baseUrl/appId/模板等判定；{@link #isConfigured()}
     * 与 {@link #search(String)} 的入口 guard 统一走它——未满足判定的源不进路由表、调用返回空串。
     *
     * @return 返回是否包含凭证。
     */
    protected boolean hasCredential() {
        String k = apiKey();
        return k != null && !k.isBlank();
    }

    /**
     * provider 标识（= {@link #name()}，供 SearchRouter 构建路由表）。 
     *
     * @return 返回提供者名称的结果。
     */
    @Override
    public String providerName() {
        return name();
    }

    /**
     * 是否已配置凭证（供 SearchRouter 过滤未配源；未配凭证的源不进路由表，调用返回空串）。 
     *
     * @return 返回布尔结果。
     */
    @Override
    public boolean isConfigured() {
        return hasCredential();
    }

    @Override
    public String search(String keyword) {
        // 增量部署验证标记：记录检索路入口，便于联调观测采集阶段实际命中路数
        var log = LoggerFactory.getLogger(getClass());
        log.debug("{} retrieval entry: keyword={}", name(), keyword);
        if (!hasCredential()) {
            log.warn("{} credential not configured, search returns empty string: keyword={}", name(), keyword);
            return "";
        }
        try {
            return doExecute(keyword, buildBody(keyword));
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：请求体构造（序列化/模板缺失），失败返回空串
            log.warn("{} search exception, returns empty string: keyword={}, err={}", name(), keyword, e.getMessage());
            return "";
        }
    }

    /**
     * 网页搜索（带站点白名单，2026-09-22 事前定向）。
     * 
     * <p>HTTP 流程与 {@link #search(String)} 同一 {@link #doExecute} 收口；白名单透传给
     * {@link #buildBody(String, List)}——原生支持的源事前定向，不支持的源丢弃（事后闸兜底）。
     *
     * @param keyword 关键词。
     * @param domains 域名列表。
     * @return 返回搜索的结果。
     */
    public String search(String keyword, List<String> domains) {
        var log = LoggerFactory.getLogger(getClass());
        log.debug("{} retrieval entry (with whitelist): keyword={}, domains={}", name(), keyword, domains);
        if (!hasCredential()) {
            log.warn("{} credential not configured, search returns empty string: keyword={}", name(), keyword);
            return "";
        }
        try {
            return doExecute(keyword, buildBody(keyword, domains));
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：请求体构造（序列化/模板缺失），失败返回空串
            log.warn("{} search exception, returns empty string: keyword={}, err={}", name(), keyword, e.getMessage());
            return "";
        }
    }

    /**
     * 公共执行流程（HTTP 调用 + 状态码 + 解析 + 溯源落库），search 两入口收口；keyword 供溯源记录。 
     *
     * @param keyword 关键词。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    private String doExecute(String keyword, String body) {
        var log = LoggerFactory.getLogger(getClass());
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl() + path()))
                    .timeout(Duration.ofSeconds(timeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            String ah = authHeader().orElse(null);
            if (ah != null) {
                builder.header("Authorization", ah);
            }
            HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("{} search non-200: status={}, keyword={}", name(), resp.statusCode(), keyword);
                return "";
            }
            String result = parseResults(resp.body());
            log.info("{} search done: keyword={}, materials {} chars", name(), keyword, result.length());
            recordCitation(keyword, result);
            return result;
        } catch (IOException | InterruptedException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：HTTP 调用（IO/中断）+ 响应解析（JSON）+ URL 构造，失败返回空串
            log.warn("{} search exception, returns empty string: keyword={}, err={}", name(), keyword, e.getMessage());
            return "";
        }
    }

    /**
     * 向 sb 追加一条素材：标题 + 摘要。 
     *
     * @param sb 字符串缓冲。
     * @param title 标题。
     * @param summary 摘要。
     */
    protected void appendItem(StringBuilder sb, String title, String summary) {
        if (sb.length() > 0) {
            sb.append("\n\n");
        }
        sb.append("标题：").append(title).append("\n摘要：").append(summary);
    }

    /**
     * 把搜索结果接运行时溯源落库(原子能力,所有 web 检索的统一收口)。
     * 
     * <p>仅当当前线程绑定了会话 id(见 {@link CitationSession})才落库——agent 入口设会话
     * 即自动有 web 溯源,无需逐处透传。未设会话 / 未配 EDD_DB_URL / 异常 → 静默跳过
     * (fire-and-forget,不影响搜索主流程)。口径同 standalone-mvp 的 ToolCallTraceRail。
     *
     * @param keyword 关键词。
     * @param result 结果。
     */
    private void recordCitation(String keyword, String result) {
        String sessionId = CitationSession.current();
        if (sessionId == null || result == null || result.isEmpty()) {
            return;
        }
        try {
            RuntimeCitationRecorder.record(sessionId, WebCitationExtractor.webRecords(keyword, result));
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 边界兜底：运行时溯源落库（fire-and-forget，SDK 内部已自吞数据库异常），
            // 这里只兜入参非法/未配置态，静默跳过不影响搜索主链
            LoggerFactory.getLogger(getClass()).debug("{} 溯源落库跳过: keyword={}, err={}", name(), keyword, e.getMessage());
        }
    }
}
