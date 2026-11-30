/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 智能联网搜索服务（SmartNetSearchService）客户端。
 * 
 * <p>POST {@code {base-url}{path}}（默认路径 {@code /ai/aigc/smart/netSearch}），请求体/响应映射
 * 全部由配置驱动：请求体用 {@code smartnet.request-template} JSON 模板 + {@code {{占位符}}} 替换，
 * 响应用 {@code smartnet.response.*} 指定成功码/结果路径/字段名——接口文档参数变动只改 yml，零 Java。
 * 
 * <p>凭证判定 = baseUrl + appId + request-template 均已配置（无 api-key 的源；{@code smartnet.api-key}
 * 仅作可选预留，配置后按 Bearer 发送）。端点/ID 不写死在代码，见 {@code application.yml} smartnet 块。
 * 
 * <p>总是装配（多源并存），是否可用由 {@link SearchRouter} 按「端点+appId+模板 已配置」且
 * {@code smartnet.enabled} 过滤（{@link #isConfigured()} + {@link #isEnabled()}）。
 *
 * @since v1.0.0
 */
@Component
public class SmartNetSearchClient extends BaseWebSearchClient {
    private static final Logger log = LoggerFactory.getLogger(SmartNetSearchClient.class);

    // ── 端点/ID（yml/env 注入，空=源不可用；不写死在代码）──
    @Value("${smartnet.base-url:}")
    private String baseUrl = "";      // 协议+主机+端口
    @Value("${smartnet.path:}")
    private String path = "";             // 接口路径/方法名（如 /ai/aigc/smart/netSearch）
    @Value("${smartnet.app-id:}")
    private String appId = "";          // 应用id（平台分配，必填）
    @Value("${smartnet.search-id:}")
    private String searchId = "";    // 搜索id；空=每请求自动 UUID
    @Value("${smartnet.api-key:}")
    private String apiKey = "";        // 可选预留（配置后按 Bearer 发）

    // ── 行为参数（yml/env 可配）──
    @Value("${smartnet.timeout-seconds:7}")
    private int timeoutSeconds = 7;  // 对齐文档 timeout=7000ms
    @Value("${smartnet.count:5}")
    private int count = 5;                     // = topN 数据返回条数
    @Value("${smartnet.if-expansion:true}")
    private boolean isExpansion = true;   // 关键词提取与扩写
    @Value("${smartnet.if-rerank:true}")
    private boolean isRerank = true;         // 语义精排
    @Value("${smartnet.if-search-internet:true}")
    private boolean isSearchInternet = true; // 联网搜索开关
    @Value("${smartnet.enabled:true}")
    private boolean isEnabled = true;

    // ── 请求体模板（{{占位符}}替换；文档参数变动改 yml，零 Java；必须配置）──
    @Value("${smartnet.request-template:}")
    private String requestTemplate = "";

    // ── 响应映射（文档返回结构变动改 yml，零 Java）──
    @Value("${smartnet.success-code:0}")
    private String successCode = "0";   // 成功状态码
    @Value("${smartnet.response.code-field:code}")
    private String codeField = "code";
    @Value("${smartnet.response.docs-path:result.docs}")
    private String docsPath = "result.docs"; // 结果数组 JSON 路径（点分）
    @Value("${smartnet.response.title-field:title}")
    private String titleField = "title";
    @Value("${smartnet.response.summary-field:extract}")
    private String summaryField = "extract";  // 摘要优先
    @Value("${smartnet.response.summary-fallback-field:mainText}")
    private String summaryFallbackField = "mainText"; // 缺摘要回落正文
    @Value("${smartnet.response.link-field:url}")
    private String linkField = "url";
    @Value("${smartnet.response.max-summary-chars:500}")
    private int maxSummaryChars = 500; // 正文截断长度

    @Override
    protected String name() {
        return "smartnet";
    }
    @Override
    protected String baseUrl() {
        return baseUrl;
    }
    @Override
    protected String apiKey() {
        return apiKey;
    }
    @Override
    protected int timeoutSeconds() {
        return timeoutSeconds;
    }

    /**
     * 接口路径（配置驱动；空=直接用 base-url 作为完整地址）。 
     *
     * @return 返回路径的结果。
     */
    @Override
    protected String path() {
        return path == null ? "" : path;
    }

    /**
     * 无鉴权默认；若配置了 smartnet.api-key 则按 Bearer 发送（预留）。 
     *
     * @return 返回认证请求头的结果。
     */
    @Override
    protected Optional<String> authHeader() {
        return (apiKey == null || apiKey.isBlank()) ? Optional.empty() : Optional.of("Bearer " + apiKey);
    }

    /**
     * 凭证 = 端点 + 应用id + 请求模板均已配置（无 api-key 的源）。 
     *
     * @return 返回是否包含凭证。
     */
    @Override
    protected boolean hasCredential() {
        return notBlank(baseUrl) && notBlank(appId) && notBlank(requestTemplate);
    }

    @Override
    public boolean isEnabled() {
        return isEnabled;
    }

    /**
     * 按模板构造请求体：{{searchId}}/{{appId}}/{{question}}/{{history}} 为字符串（替换自动加引号+转义），
     * {{topN}}/{{ifExpansion}}/{{ifRerank}}/{{ifSearchInternet}} 为裸值。searchId 空则每请求自动 UUID。
     *
     * @param keyword 关键词。
     * @return 返回构建请求体的结果。
     * @throws IOException 请求体序列化失败。
     */
    @Override
    protected String buildBody(String keyword) throws IOException {
        return render(keyword, List.of());
    }

    /**
     * 按模板构造请求体（带站点白名单，事前定向）：在单参版基础上多替换一个 {@code {{domains}}} 占位符
     * ——替换为 JSON 字符串数组（域名逐项 JSON 转义），空/未传 → {@code []}（不约束）。
     * 
     * <p><b>未在模板里写 {@code {{domains}}} 时本方法与单参版逐字节相同</b>（无占位符可替换，零行为变化）
     * ——即「机制预埋」：DSF 接口确认收站点参数后，只需在 yml 模板加该占位符即开闸，零 Java。
     *
     * @param keyword 关键词。
     * @param domains 域名列表。
     * @return 返回构建请求体的结果。
     * @throws IOException 请求体序列化失败。
     */
    @Override
    protected String buildBody(String keyword, List<String> domains) throws IOException {
        return render(keyword, domains);
    }

    /**
     * 模板渲染唯一实现（两个 {@code buildBody} 重载都委派到此，<b>彼此不互相委派</b>
     * ——否则任一重载被改回委派另一重载即成无限递归）。
     *
     * @param keyword 关键词。
     * @param domains 域名列表。
     * @return 返回渲染的结果。
     * @throws IOException 请求体序列化失败。
     */
    private String render(String keyword, List<String> domains) throws IOException {
        if (!notBlank(requestTemplate)) {
            throw new IllegalStateException("smartnet.request-template 未配置");
        }
        String sid = notBlank(searchId) ? searchId : UUID.randomUUID().toString();
        return requestTemplate
                .replace("{{searchId}}", M.writeValueAsString(sid))
                .replace("{{appId}}", M.writeValueAsString(notBlank(appId) ? appId : ""))
                .replace("{{question}}", M.writeValueAsString(keyword == null ? "" : keyword))
                .replace("{{history}}", "[]")
                .replace("{{domains}}", M.writeValueAsString(domains == null ? List.of() : domains))
                .replace("{{topN}}", String.valueOf(count))
                .replace("{{ifExpansion}}", String.valueOf(isExpansion))
                .replace("{{ifRerank}}", String.valueOf(isRerank))
                .replace("{{ifSearchInternet}}", String.valueOf(isSearchInternet));
    }

    /**
     * 是否支持站点白名单事前定向：<b>以模板是否声明 {@code {{domains}}} 占位符为准</b>。
     * 
     * <p>smartnet 请求体全配置驱动，DSF 接口是否收站点参数属部署期事实（由 yml 表达），
     * 故能力标注同样配置驱动——避免「声明支持却静默丢弃」的哑弹骗过上游源健康门
     * （口径同 {@link #isEnabled()} 的启用维度治理）。供 fin-mcp-server {@code /sources}
     * 源目录下发、编排页「检索引擎」下拉标注。
     *
     * @return 返回处理结果。
     */
    @Override
    public boolean supportsDomains() {
        return notBlank(requestTemplate) && requestTemplate.contains("{{domains}}");
    }

    @Override
    protected String parseResults(String json) throws IOException {
        JsonNode root = M.readTree(json);
        String code = root.path(codeField == null ? "code" : codeField).asText("");
        if (!code.equals(successCode)) {
            log.warn("smartnet search not successful: code={}, msg={}", code, root.path("msg").asText(""));
            return "";
        }
        JsonNode docs = atPath(root, docsPath);
        if (!docs.isArray() || docs.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : docs) {
            String title = item.path(titleField).asText("");
            String summary = item.path(summaryField).asText("");
            if (summary.isEmpty()) {
                summary = item.path(summaryFallbackField).asText("");
                if (summary.length() > maxSummaryChars) {
                    summary = summary.substring(0, maxSummaryChars);
                }
            }
            String url = item.path(linkField).asText("");
            if (title.isEmpty() && summary.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append("标题：").append(title).append("\n摘要：").append(summary);
            if (!url.isEmpty()) {
                sb.append("\n链接：").append(url);
            }
        }
        return sb.toString();
    }

    /**
     * 沿点分路径取节点（result.docs → root.result.docs）；空/不存在返回当前节点。 
     *
     * @param root 根。
     * @param path 路径。
     * @return 返回处理结果。
     */
    private static JsonNode atPath(JsonNode root, String path) {
        if (path == null || path.isBlank()) {
            return root;
        }
        JsonNode cur = root;
        for (String seg : path.split("\\.")) {
            cur = cur.path(seg.trim());
            if (cur.isMissingNode() || cur.isNull()) {
                break;
            }
        }
        return cur;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
