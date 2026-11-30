/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.Map;

/**
 * WikipediaSearchTool 提取回归——钉住"精确匹配（单元素数组）搜不到"bug。
 *
 * <p>根因：旧实现的 indexOf("\",\"") 门卫只在数组含 ≥2 元素时通过——
 * opensearch 精确命中（唯一词条，如 "Python programming language"）返回单元素数组，
 * 整个响应无 "," 序列 → 门卫失败 → 报 "No articles found"。
 *
 * <p>承重：剥掉结构正则（mutation）→ 本测试 RED，证非恒真。
 *
 * @since 2026-08
 */
class WikipediaSearchToolTest {
    // opensearch 真实响应样本（2026-08-23 实测）：多元素（模糊命中）
    private static final String MULTI_TITLE_RESPONSE =
            "[\"Ruby programming language\",[\"Ruby (programming language)\","
            + "\"Rust (programming language)\"],[\"\",\"\"],"
            + "[\"https://en.wikipedia.org/wiki/Ruby_(programming_language)\","
            + "\"https://en.wikipedia.org/wiki/Rust_(programming_language)\"]]";

    // opensearch 真实响应样本：单元素（精确命中——旧 bug 场景）
    private static final String SINGLE_TITLE_RESPONSE =
            "[\"Python programming language\",[\"Python (programming language)\"],[\"\"],"
            + "[\"https://en.wikipedia.org/wiki/Python_(programming_language)\"]]";

    @Test
    void singleTitleExactMatchIsExtracted() {
        assertThat(extractFirstTitle(SINGLE_TITLE_RESPONSE)).as("精确命中（单元素数组）应提取出标题——旧 indexOf 门卫在此场景误报搜不到")
                .isEqualTo("Python (programming language)");
    }

    @Test
    void multiTitleMatchIsExtracted() {
        assertThat(extractFirstTitle(MULTI_TITLE_RESPONSE)).isEqualTo("Ruby (programming language)");
    }

    /**
     * C-012：查询含双引号时 opensearch 回显转义 {@code \"} —— 旧正则 {@code [^"]*}
     * 在转义引号处提前止步，对真实存在的标题返回 empty → 假报无结果。承重：剥掉
     * 结构化解析（mutation）回退旧正则 → 本测试 RED，证非恒真。
     */
    @Test
    void quotedQueryDoesNotFalseNegative() {
        String body = "[\"\\\"Python\\\"\",[\"Python (programming language)\"],[\"\"],"
                + "[\"https://en.wikipedia.org/wiki/Python_(programming_language)\"]]";
        assertThat(extractFirstTitle(body)).as("查询含双引号（回显转义）仍应提取标题——C-012 假报无结果治本")
                .isEqualTo("Python (programming language)");
    }

    @Test
    void emptyResponseYieldsNull() {
        assertThat(extractFirstTitle("[]")).isNull();
        assertThat(extractFirstTitle("{}")).isNull();
    }

    /**
     * 直连 static 提取方法——只测提取，不发网络请求。
     *
     * @param body opensearch JSON 响应
     * @return 提取的首标题；无则 null
     */
    private static String extractFirstTitle(String body) {
        return WikipediaSearchTool.extractFirstTitle(body).orElse(null);
    }

    /**
     * 形态一致性对照（R12 post-fix 诚实化：非接线锁——searchAndSummarize 是
     * private + 网络，结构性不可离线测；两处挂载剥掉后本测仍绿，接线守护
     * 靠代码评审。本测价值仅在 httpGet 构造串与 routeTransportError 判定形态对表）。
     */
    @Test
    void httpGetErrorJsonFormMatchesRoutePredicate() {
        assertThat(WikipediaSearchTool.routeTransportError("{\"error\":\"http 503\"}"))
                .as("httpGet 构造形态被 routeTransportError 识别").isPresent();
        assertThat(WikipediaSearchTool.routeTransportError("[\"GDP\",[\"Economy\"]]")).as("opensearch 正常体不触发")
                .isEmpty();
    }

    /**
     * transport error 路由承重（R11 M1/M6：R10 修复零锁——剥掉分支全套件绿）——
     * 非 200 的 error JSON 必须走模型可见 transport 文案（不教缩短关键词），
     * 正常 opensearch 体不受影响。
     */
    @Test
    void transportErrorIsRoutedToModelVisibleMessage() {
        String err = WikipediaSearchTool.routeTransportError("{\"error\":\"http 403\"}").orElseThrow();
        assertThat(err).as("error JSON → transport 文案").contains("transport error");
        assertThat(err).as("终态错误提示等待自动重试结果").contains("automatic retries");
        assertThat(WikipediaSearchTool.routeTransportError("[\"GDP\",[\"Economy\"]]"))
                .as("正常 opensearch 体 → empty（走提取臂）").isEmpty();
    }

    @Test
    void retryAfterIsBoundedAndParsed() {
        assertThat(WikipediaSearchTool.retryAfterMillis("21")).isEqualTo(21_000L);
        assertThat(WikipediaSearchTool.retryAfterMillis("9999")).isEqualTo(30_000L);
        assertThat(WikipediaSearchTool.retryAfterMillis("not-a-date")).isZero();
        assertThat(WikipediaSearchTool.routeTransportError("{\"error\":\"http 429\"}").orElseThrow())
                .contains("rate limited").contains("backoff");
    }

    @Test
    void interruptedRetryPropagatesToCaller() throws Exception {
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(503);
        when(client.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
        WikipediaSearchTool tool = new WikipediaSearchTool(client, URI.create("https://example.test/search"),
                URI.create("https://example.test/summary/"), new WikipediaSearchTool.RequestGate(0),
                millis -> {
                    throw new InterruptedException("cancelled");
                });

        assertThatThrownBy(() -> tool.invoke(Map.of("query", "test"), Map.of()))
                .isInstanceOf(InterruptedException.class)
                .hasMessage("cancelled");
    }
}