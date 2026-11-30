/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.harness.tools.web.WebHttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

class FreeSearchFallbackTest {
    private static final Map<String, String> ALL_ENABLED = Map.of(
            "FREE_SEARCH_DDG_ENABLED", "true", "FREE_SEARCH_BING_ENABLED", "true");
    private static final String DDG_RESULT = "<a class=\"result__a\" href=\"https://example.org\">Example</a>";
    private static final String JINA_RESULT = "[Example](https://example.org)";
    private static final String BING_RESULT =
            "<h2><a href=\"https://example.org\">Example</a></h2><p>Snippet</p>";

    @Test
    void stopsImmediatelyOnDirectSuccess() {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("test", 3, ALL_ENABLED, (method, url) -> {
            urls.add(url);
            return new WebHttpResponse(200, DDG_RESULT);
        });
        assertThat(urls).containsExactly("https://html.duckduckgo.com/html/?q=test");
        assertThat(result).containsEntry("success", true).containsEntry("engine", "duckduckgo");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202, 418, 429, 503})
    void directEmptyOrFailureFallsBackToJinaBeforeBing(int status) {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("中文 & x", 3, ALL_ENABLED, (method, url) -> {
            urls.add(url);
            return url.contains("r.jina.ai") ? new WebHttpResponse(200, JINA_RESULT)
                    : new WebHttpResponse(status, "No results found");
        });
        assertThat(urls).containsExactly("https://html.duckduckgo.com/html/?q=%E4%B8%AD%E6%96%87+%26+x",
                "https://r.jina.ai/http://duckduckgo.com/html/?q=%E4%B8%AD%E6%96%87+%26+x");
        assertThat(result).containsEntry("success", true).containsEntry("engine", "duckduckgo-jina");
        assertThat(result.get("data").toString()).contains("https://example.org");
    }

    @Test
    void exceptionsAlsoFallBackAndDiagnosticsDoNotExposeSecrets() {
        Map<String, Object> result = WebToolProvider.search("test", 3, ALL_ENABLED, (method, url) -> {
            if (url.contains("r.jina.ai")) {
                throw new SocketTimeoutException("sensitive-proxy-password");
            }
            if (url.contains("bing.com")) {
                return new WebHttpResponse(200, BING_RESULT);
            }
            throw new IOException("sensitive-query");
        });
        assertThat(result).containsEntry("success", true).containsEntry("engine", "bing");
        assertThat(result.toString()).contains("SEARCH_NETWORK_ERROR").doesNotContain("sensitive-");
    }

    @Test
    void fallsBackToBingOnlyAfterBothDdgPathsFail() {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("test", 3, ALL_ENABLED, (method, url) -> {
            urls.add(url);
            return url.contains("bing.com") ? new WebHttpResponse(200, BING_RESULT)
                    : new WebHttpResponse(200, "<form id=\"challenge-form\"></form>");
        });
        assertThat(urls).containsExactly("https://html.duckduckgo.com/html/?q=test",
                "https://r.jina.ai/http://duckduckgo.com/html/?q=test", "https://www.bing.com/search?q=test");
        assertThat(result).containsEntry("success", true).containsEntry("engine", "bing");
    }

    @Test
    void disabledBingIsNeverContactedAndFailureRetainsEveryAttempt() {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("test", 3, Map.of(), (method, url) -> {
            urls.add(url);
            return url.contains("r.jina.ai") ? new WebHttpResponse(429, "sensitive-body")
                    : new WebHttpResponse(202, "challenge-form");
        });
        assertThat(urls).hasSize(2).noneMatch(url -> url.contains("bing.com"));
        assertThat(result).containsEntry("success", false);
        assertThat(result.toString()).contains("SEARCH_RATE_LIMITED", "SEARCH_BLOCKED", "duckduckgo-jina")
                .doesNotContain("sensitive-body");
    }

    @Test
    void disablingDdgAlsoDisablesJina() {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("test", 3,
                Map.of("FREE_SEARCH_DDG_ENABLED", "false", "FREE_SEARCH_BING_ENABLED", "true"), (method, url) -> {
                    urls.add(url);
                    return new WebHttpResponse(200, BING_RESULT);
                });
        assertThat(urls).containsExactly("https://www.bing.com/search?q=test");
        assertThat(result).containsEntry("success", true);
    }

    @Test
    void invalidQueryAndAllDisabledPerformNoRequests() {
        FreeSearchFallback.Fetcher unexpected = (method, url) -> {
            throw new AssertionError("No provider should be contacted");
        };
        assertThat(WebToolProvider.search(" ", 3, ALL_ENABLED, unexpected).toString()).contains("INVALID_ARGUMENT");
        assertThat(WebToolProvider.search(null, 3, ALL_ENABLED, unexpected).toString()).contains("INVALID_ARGUMENT");
        assertThat(WebToolProvider.search("test", 3, Map.of("FREE_SEARCH_DDG_ENABLED", "false"), unexpected)
                .toString()).contains("SEARCH_DISABLED");
    }

    @Test
    void parsesJinaRedirectsDeduplicatesAndDropsImagesNavigationAndMalformedLinks() {
        String markdown = """
                [Home](https://duckduckgo.com/)
                [Reader](https://r.jina.ai/)
                ![Logo](https://example.org/logo.png)
                [Image 1](https://example.org/image.png)
                [Bad](https://bad%host/)
                [Secret](https://user:password@example.org/)
                [Unsafe](https://duckduckgo.com/l/?uddg=file%3A%2F%2F%2Fetc%2Fpasswd)
                [Broken](https://duckduckgo.com/l/?uddg=%ZZ)
                [Redirect](https://duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.org%2Fa%3Fx%3D1%26y%3D2&amp;rut=1)
                [Duplicate](https://example.org/a?x=1&y=2)
                [<b>Second</b>](https://example.org/b)
                [Third](https://example.org/c)
                """;
        Map<String, Object> result = WebToolProvider.search("test", 2, Map.of(), (method, url) ->
                url.contains("r.jina.ai") ? new WebHttpResponse(200, markdown) : new WebHttpResponse(503, "offline"));
        assertThat(result).containsEntry("success", true);
        assertThat(result.get("data").toString()).contains("https://example.org/a?x=1&y=2", "Second")
                .doesNotContain("Duplicate", "Third", "password", "Logo", "Image", "Home", "Reader", "Bad", "Unsafe");
    }

    @Test
    void malformedJinaPageIsNotReportedAsSuccess() {
        Map<String, Object> result = WebToolProvider.search("test", 3, Map.of(), (method, url) ->
                new WebHttpResponse(200, "[Home](https://duckduckgo.com/)"));
        assertThat(result).containsEntry("success", false);
        assertThat(result.toString()).contains("SEARCH_NO_USABLE_RESULTS");
    }

    @Test
    void cancellationDoesNotStartFallback() {
        List<String> urls = new ArrayList<>();
        try {
            assertThatThrownBy(() -> WebToolProvider.search("test", 3, ALL_ENABLED, (method, url) -> {
                urls.add(url);
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            })).isInstanceOf(CancellationException.class);
            assertThat(urls).hasSize(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void invalidEndpointDoesNotLeakAndDoesNotChangeJinaTarget() {
        List<String> urls = new ArrayList<>();
        Map<String, Object> result = WebToolProvider.search("test", 3,
                Map.of("FREE_SEARCH_DDG_URL", "file:///sensitive"), (method, url) -> {
                    urls.add(url);
                    if (url.startsWith("file:")) {
                        throw new IllegalArgumentException("sensitive path");
                    }
                    return new WebHttpResponse(200, JINA_RESULT);
                });
        assertThat(result).containsEntry("success", true);
        assertThat(result.toString()).contains("SEARCH_INVALID_RESPONSE_OR_CONFIG").doesNotContain("sensitive");
        assertThat(urls.getLast()).isEqualTo("https://r.jina.ai/http://duckduckgo.com/html/?q=test");
    }
}
