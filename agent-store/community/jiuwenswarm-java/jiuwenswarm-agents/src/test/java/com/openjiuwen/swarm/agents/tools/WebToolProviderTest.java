package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.harness.tools.web.WebHttpResponse;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebToolProviderTest {
    private static final Map<String, String> ENV = Map.of("FREE_SEARCH_DDG_ENABLED", "true",
            "FREE_SEARCH_BING_ENABLED", "false");

    @Test
    void fetchesThroughLocalProxyAndValidatesEveryRedirectWithoutInternet() throws Exception {
        var proxy = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        proxy.createContext("/", exchange -> {
            requests.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            byte[] body = "fixture page".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (path.equals("/escape")) {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1/private");
                exchange.sendResponseHeaders(302, -1);
            } else if (path.equals("/redirect")) {
                exchange.getResponseHeaders().add("Location", "/page");
                exchange.sendResponseHeaders(302, -1);
            } else if (path.equals("/loop")) {
                exchange.getResponseHeaders().add("Location", "/loop");
                exchange.sendResponseHeaders(302, -1);
            } else if (path.equals("/large")) {
                body = new byte[2 * 1024 * 1024 + 1];
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else if (path.equals("/search")) {
                body = "<a class=\"result__a\" href=\"https://example.org\">Example</a>"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(path.equals("/failure") ? 503 : 200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        proxy.start();
        Map<String, String> env = Map.of("HTTP_PROXY", "http://127.0.0.1:" + proxy.getAddress().getPort());
        // Public literal is only the HTTP proxy request target: no external socket or DNS lookup.
        String target = "http://93.184.216.34";
        try {
            assertThat(WebToolProvider.safeFetch("", target + "/redirect", env).text()).isEqualTo("fixture page");
            assertThat(requests.get()).isEqualTo(2);
            assertThatThrownBy(() -> WebToolProvider.safeFetch("GET", target + "/escape", env))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("private");
            assertThat(requests.get()).isEqualTo(3);
            assertThat(WebToolProvider.safeFetch("GET", target + "/failure", env).statusCode()).isEqualTo(503);
            assertThat(WebToolProvider.search("test", 3, Map.of(
                    "FREE_SEARCH_PROXY_URL", env.get("HTTP_PROXY"), "FREE_SEARCH_DDG_URL", target + "/search")))
                    .containsEntry("success", true);
            assertThatThrownBy(() -> WebToolProvider.safeFetch("GET", target + "/large", env))
                    .hasMessageContaining("2 MiB");
            assertThatThrownBy(() -> WebToolProvider.safeFetch("GET", target + "/loop", env))
                    .hasMessageContaining("too many");
            assertThatThrownBy(() -> WebToolProvider.safeFetch("GET", target, Map.of("HTTP_PROXY", "http://user:secret@localhost")))
                    .hasMessageContaining("without embedded credentials");
        } finally {
            proxy.stop(0);
        }
    }

    @Test
    void classifiesSearchResultsRatherThanWrappingErrorTextAsSuccess() {
        assertThat(WebToolProvider.search("test", 3, ENV, (method, url) -> new WebHttpResponse(200,
                "<a class=\"result__a\" href=\"https://example.org\">Example</a>")))
                .containsEntry("success", true);
        assertThat(WebToolProvider.search("test", 3, ENV,
                (method, url) -> new WebHttpResponse(200, "No results found"))).containsEntry("success", false)
                .satisfies(result -> assertThat(result.toString()).contains("SEARCH_NO_RESULTS"));
        assertThat(WebToolProvider.search("test", 3, ENV,
                (method, url) -> new WebHttpResponse(429, "rate limit"))).containsEntry("success", false)
                .satisfies(result -> assertThat(result.toString()).contains("SEARCH_RATE_LIMITED"));
        assertThat(WebToolProvider.search("test", 3, ENV,
                (method, url) -> new WebHttpResponse(202, "challenge-form"))).containsEntry("success", false)
                .satisfies(result -> assertThat(result.toString()).contains("SEARCH_BLOCKED"));
        assertThat(WebToolProvider.search("test", 3, ENV, (method, url) -> { throw new IOException("offline"); }))
                .containsEntry("success", false)
                .satisfies(result -> assertThat(result.toString()).contains("SEARCH_NETWORK_ERROR"));
    }

    @Test
    void usesHtmlEndpointAndEncodesQueryWhileRetainingConfiguredBingFallback() {
        var urls = new java.util.ArrayList<String>();
        var env = Map.of("FREE_SEARCH_DDG_ENABLED", "true", "FREE_SEARCH_BING_ENABLED", "true",
                "FREE_SEARCH_DDG_URL", "https://search.example/html?region=cn");
        WebToolProvider.search("a & b", 3, env, (method, url) -> {
            urls.add(url);
            return new WebHttpResponse(503, "unavailable");
        });
        assertThat(urls).hasSize(3);
        assertThat(urls.getFirst()).isEqualTo("https://search.example/html?region=cn&q=a+%26+b");
        assertThat(urls.get(1)).isEqualTo("https://r.jina.ai/http://duckduckgo.com/html/?q=a+%26+b");
        assertThat(urls.getLast()).startsWith("https://www.bing.com/search?q=");
        WebToolProvider.search("test", 3, ENV, (method, url) -> {
            assertThat(url).isEqualTo("https://html.duckduckgo.com/html/?q=test");
            return new WebHttpResponse(200, "<a class=\"result__a\" href=\"https://example.org\">Example</a>");
        });
    }

    @Test
    void rejectsLocalAndUniqueLocalTargets() {
        for (String target : new String[]{"http://127.0.0.1/a", "http://[::1]/a", "http://[fc00::1]/a"}) {
            assertThatThrownBy(() -> WebToolProvider.validatePublicUri(target)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
