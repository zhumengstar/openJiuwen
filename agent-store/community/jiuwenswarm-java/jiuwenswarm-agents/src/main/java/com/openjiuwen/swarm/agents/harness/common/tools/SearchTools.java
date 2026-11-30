/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Search tools implemented with openjiuwen {@code @ToolDefinition} style.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.search_tools}.
 *
 * <p>Provides free web search (DuckDuckGo / Bing) and paid search (Bocha /
 * Perplexity / SERPER / JINA) tools. HTTP requests use
 * {@link java.net.http.HttpClient}; SSL verification is driven by
 * {@link SslConfig}; outbound proxy is driven by the
 * {@code FREE_SEARCH_PROXY_URL} environment variable with a {@code NO_PROXY}
 * bypass list.
 */
public final class SearchTools {

    private static final Logger LOG = LoggerFactory.getLogger(SearchTools.class);

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Safari/537.36";

    private static final Map<String, String> REQUEST_HEADERS;

    static {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", USER_AGENT);
        REQUEST_HEADERS = Collections.unmodifiableMap(h);
    }

    private static final String FREE_SEARCH_DDG_ENABLED_ENV = "FREE_SEARCH_DDG_ENABLED";
    private static final String FREE_SEARCH_BING_ENABLED_ENV = "FREE_SEARCH_BING_ENABLED";
    private static final String FREE_SEARCH_PROXY_URL_ENV = "FREE_SEARCH_PROXY_URL";
    private static final String FREE_SEARCH_SSL_VERIFY_ENV = "FREE_SEARCH_SSL_VERIFY";
    private static final String FREE_SEARCH_DDG_URL_ENV = "FREE_SEARCH_DDG_URL";
    private static final String FREE_SEARCH_DEFAULT_NO_PROXY =
            "127.0.0.1,.huawei.com,localhost,local,.local,10.155.97.247,.myhuaweicloud.com";

    private static final Set<String> TRUTHY_BOOL =
            Set.of("1", "true", "yes", "on", "enabled");

    // Regex patterns (Python re.IGNORECASE | re.DOTALL => CASE_INSENSITIVE | DOTALL).
    private static final int ID_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.DOTALL;

    private static final Pattern DDG_LINK_RE = Pattern.compile(
            "<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>", ID_FLAGS);
    private static final Pattern DDG_SNIPPET_RE = Pattern.compile(
            "<a[^>]+class=\"result__snippet\"[^>]*>(.*?)</a>"
                    + "|<div[^>]+class=\"result__snippet\"[^>]*>(.*?)</div>", ID_FLAGS);
    private static final Pattern JINA_MARKDOWN_LINK_RE = Pattern.compile(
            "\\[([^\\]\n]+)\\]\\((https?://[^\\s)]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BING_BLOCK_RE = Pattern.compile(
            "<li[^>]+class=\"[^\"]*\\bb_algo\\b[^\"]*\"[^>]*>(.*?)</li>", ID_FLAGS);
    private static final Pattern BING_TITLE_RE = Pattern.compile(
            "<h2[^>]*>\\s*<a[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>", ID_FLAGS);
    private static final Pattern BING_SNIPPET_RE = Pattern.compile(
            "<p>(.*?)</p>", ID_FLAGS);
    private static final Pattern URL_IN_TEXT_RE = Pattern.compile(
            "https?://[^\\s)\\]>\"']+");
    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern WS_RE = Pattern.compile("\\s+");

    private SearchTools() {
    }

    // ---------- env helpers ----------

    private static String getFreeSearchProxyUrl() {
        String raw = System.getenv(FREE_SEARCH_PROXY_URL_ENV);
        return raw == null ? "" : raw.trim();
    }

    private static boolean envBool(String name, boolean defaultValue) {
        String raw = System.getenv(name);
        if (raw == null) {
            return defaultValue;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return defaultValue;
        }
        return TRUTHY_BOOL.contains(s);
    }

    private static boolean envFlag(String name, boolean defaultValue) {
        return envBool(name, defaultValue);
    }

    private static boolean freeSearchSslVerify() {
        return envBool(FREE_SEARCH_SSL_VERIFY_ENV, false);
    }

    /**
     * DuckDuckGo HTML endpoint URL with the query appended.
     *
     * @param query search query
     * @return composed URL
     */
    private static String duckduckgoSearchUrl(String query) {
        String envUrl = System.getenv(FREE_SEARCH_DDG_URL_ENV);
        String baseUrl = (envUrl == null || envUrl.trim().isEmpty())
                ? "https://html.duckduckgo.com/html/"
                : envUrl.trim();
        String separator = baseUrl.contains("?") ? "&" : "?";
        String trimmedBase = baseUrl.replaceAll("[?&]+$", "");
        return trimmedBase + separator + "q=" + urlEncode(query);
    }

    private static List<String> noProxyEntries() {
        String configured = System.getenv("NO_PROXY");
        if (configured == null || configured.isEmpty()) {
            configured = System.getenv("no_proxy");
        }
        if (configured == null || configured.isEmpty()) {
            configured = FREE_SEARCH_DEFAULT_NO_PROXY;
        }
        List<String> entries = new ArrayList<>();
        for (String entry : configured.split(",")) {
            String trimmed = entry.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                entries.add(trimmed);
            }
        }
        return entries;
    }

    /**
     * Decide whether a request to {@code url} should bypass the configured free
     * search proxy (host matches a {@code NO_PROXY} entry).
     *
     * @param url target URL
     * @return {@code true} if the proxy must be bypassed (or no proxy is set)
     */
    private static boolean shouldBypassFreeSearchProxy(String url) {
        String proxyUrl = getFreeSearchProxyUrl();
        if (proxyUrl.isEmpty()) {
            return true;
        }
        String hostname = hostOf(url);
        if (hostname.isEmpty()) {
            return false;
        }
        for (String entry : noProxyEntries()) {
            if ("*".equals(entry)) {
                return true;
            }
            if (entry.startsWith(".")) {
                String body = entry.substring(1);
                if (hostname.equals(body) || hostname.endsWith(entry)) {
                    return true;
                }
            }
            if (hostname.equals(entry) || hostname.endsWith("." + entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Apply the free-search proxy when not bypassed.
     *
     * @param url target URL
     * @return the proxy URL to use, or {@code null} when none / bypassed
     */
    private static String applyFreeSearchProxy(String url) {
        String proxyUrl = getFreeSearchProxyUrl();
        if (proxyUrl.isEmpty() || shouldBypassFreeSearchProxy(url)) {
            return null;
        }
        return proxyUrl;
    }

    // ---------- HTTP ----------

    /**
     * Build an {@link HttpClient} honouring SSL verify and proxy settings.
     *
     * <p>Mirrors Python {@code _http_request}: {@code kwargs.setdefault("verify",
     * get_requests_verify())} seeds {@link SslConfig#getRequestsVerify()}, then
     * the {@code if "verify" not in kwargs} branch (which would consult
     * {@link #freeSearchSslVerify()}) is unreachable after a {@code setdefault},
     * so the effective verify decision is always
     * {@link SslConfig#getRequestsVerify()}. A free-search proxy
     * ({@link #FREE_SEARCH_PROXY_URL_ENV}) is applied unless bypassed.
     *
     * @param timeoutSeconds connect/read timeout
     * @param url            target URL (used for proxy bypass decision)
     * @return a configured HTTP client
     */
    private static HttpClient buildHttpClient(int timeoutSeconds, String url) {
        boolean verify = SslConfig.getRequestsVerify();
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds));
        if (!verify) {
            builder.sslContext(SslConfig.getInsecureSslContext());
        }
        String proxyUrl = applyFreeSearchProxy(url);
        if (proxyUrl != null) {
            try {
                URI proxyUri = URI.create(proxyUrl);
                builder.proxy(new java.net.ProxySelector() {
                    @Override
                    public List<java.net.Proxy> select(URI uri) {
                        return List.of(new java.net.Proxy(
                                java.net.Proxy.Type.HTTP,
                                new java.net.InetSocketAddress(
                                        proxyUri.getHost(),
                                        proxyUri.getPort() == -1 ? 8080 : proxyUri.getPort())));
                    }

                    @Override
                    public void connectFailed(URI uri, java.net.SocketAddress sa, java.io.IOException ioe) {
                        // no-op
                    }
                });
            } catch (IllegalArgumentException e) {
                LOG.warn("[SearchTools] invalid free-search proxy URL, ignoring: {}", proxyUrl);
            }
        }
        return builder.build();
    }

    /**
     * Issue an HTTP request, returning the response body as text.
     *
     * <p>On proxy failure the request is retried once with environment proxy
     * settings ignored (mirroring Python's {@code requests.Session} fallback).
     *
     * @param method         HTTP method (GET / POST)
     * @param url            target URL
     * @param headers        request headers
     * @param body           request body for POST (nullable); when non-null the
     *                       {@code Content-Type} header must already be set
     * @param timeoutSeconds request timeout
     * @return the HTTP response
     */
    private static HttpResponse<String> httpRequest(
            String method, String url, Map<String, String> headers,
            String body, int timeoutSeconds) throws Exception {
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds));
        Map<String, String> effectiveHeaders = headers != null ? headers : REQUEST_HEADERS;
        for (Map.Entry<String, String> e : effectiveHeaders.entrySet()) {
            reqBuilder.header(e.getKey(), e.getValue());
        }
        String methodUp = method.toUpperCase(Locale.ROOT);
        if ("GET".equals(methodUp)) {
            reqBuilder.GET();
        } else if ("POST".equals(methodUp)) {
            reqBuilder.POST(HttpRequest.BodyPublishers.ofString(
                    body != null ? body : "", StandardCharsets.UTF_8));
        } else {
            reqBuilder.method(methodUp, HttpRequest.BodyPublishers.ofString(
                    body != null ? body : "", StandardCharsets.UTF_8));
        }
        HttpRequest request = reqBuilder.build();
        HttpClient client = buildHttpClient(timeoutSeconds, url);
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.io.IOException firstError) {
            // Retry once ignoring environment proxies (mirrors Python ProxyError fallback,
            // where a Session with trust_env=False bypasses HTTP_PROXY/HTTPS_PROXY). When an
            // explicit free-search proxy was applied we re-throw, mirroring Python's
            // `if explicit_proxy: raise`. The fallback client passes a no-op ProxySelector
            // that always selects a DIRECT connection, so the JVM's proxy env vars are ignored.
            if (applyFreeSearchProxy(url) != null) {
                throw firstError;
            }
            HttpClient noProxyClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                    .proxy(new java.net.ProxySelector() {
                        @Override
                        public List<java.net.Proxy> select(URI uri) {
                            return List.of(java.net.Proxy.NO_PROXY);
                        }

                        @Override
                        public void connectFailed(URI uri, java.net.SocketAddress sa, java.io.IOException ioe) {
                            // no-op
                        }
                    })
                    .build();
            return noProxyClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    /**
     * Issue an HTTP GET and return the response, raising on non-2xx.
     */
    private static HttpResponse<String> httpGet(
            String url, int timeoutSeconds) throws Exception {
        return httpRequest("GET", url, REQUEST_HEADERS, null, timeoutSeconds);
    }

    /**
     * Issue an HTTP POST with a JSON body and return the response, raising on non-2xx.
     */
    private static HttpResponse<String> httpPostJson(
            String url, Map<String, String> headers, Object jsonPayload,
            int timeoutSeconds) throws Exception {
        Map<String, String> effective = new LinkedHashMap<>();
        if (headers != null) {
            effective.putAll(headers);
        }
        if (!effective.containsKey("Content-Type")) {
            effective.put("Content-Type", "application/json");
        }
        String body = jsonPayload == null ? "" : Json.stringify(jsonPayload);
        return httpRequest("POST", url, effective, body, timeoutSeconds);
    }

    /**
     * Raise an exception when the response status is not 2xx.
     *
     * <p>Mirrors Python {@code response.raise_for_status()}.
     *
     * @param response HTTP response
     */
    private static void raiseForStatus(HttpResponse<?> response) {
        int code = response.statusCode();
        if (code < 200 || code >= 300) {
            throw new RuntimeException("HTTP " + code + ": " + response.body());
        }
    }

    // ---------- text helpers ----------

    /**
     * Strip HTML tags and collapse whitespace.
     *
     * @param value raw HTML
     * @return plain text
     */
    private static String stripTags(String value) {
        if (value == null) {
            return "";
        }
        value = TAG_RE.matcher(value).replaceAll(" ");
        value = WS_RE.matcher(value).replaceAll(" ");
        return unescapeHtml(value).trim();
    }

    private static String unescapeHtml(String value) {
        value = value.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .replace("&#x27;", "'")
                .replace("&apos;", "'");
        return value;
    }

    /**
     * Decode a DuckDuckGo redirect link ({@code /l/?uddg=...}).
     *
     * @param url raw URL
     * @return decoded target URL, or the original when not a redirect
     */
    private static String decodeDdgRedirect(String url) {
        URI parsed;
        try {
            parsed = URI.create(url);
        } catch (IllegalArgumentException e) {
            return url;
        }
        if (!"/l/".equals(parsed.getPath())) {
            return url;
        }
        String query = parsed.getRawQuery();
        if (query == null) {
            return url;
        }
        Map<String, List<String>> qs = parseQueryString(query);
        List<String> target = qs.get("uddg");
        if (target == null || target.isEmpty()) {
            return url;
        }
        return urlDecode(target.get(0));
    }

    /**
     * Decode a Bing redirect link ({@code /ck/a?u=a1...}).
     *
     * @param url raw URL
     * @return decoded target URL, or the original when not a redirect
     */
    private static String decodeBingRedirect(String url) {
        URI parsed;
        try {
            parsed = URI.create(url);
        } catch (IllegalArgumentException e) {
            return url;
        }
        String netloc = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
        if (!netloc.contains("bing.com") || !"/ck/a".equals(parsed.getPath())) {
            return url;
        }
        String query = parsed.getRawQuery();
        if (query == null) {
            return url;
        }
        Map<String, List<String>> qs = parseQueryString(query);
        List<String> values = qs.get("u");
        if (values == null || values.isEmpty()) {
            return url;
        }
        String encoded = values.get(0);
        if (encoded == null || encoded.isEmpty()) {
            return url;
        }
        if (encoded.startsWith("a1")) {
            String payload = encoded.substring(2);
            String padding = "=".repeat((-payload.length()) % 4);
            try {
                byte[] decoded = Base64.getUrlDecoder().decode((payload + padding));
                String decodedStr = new String(decoded, StandardCharsets.UTF_8);
                if (decodedStr.startsWith("http://") || decodedStr.startsWith("https://")) {
                    return decodedStr;
                }
            } catch (IllegalArgumentException e) {
                return url;
            }
        } else if (encoded.startsWith("http://") || encoded.startsWith("https://")) {
            return encoded;
        }
        return url;
    }

    /**
     * Detect a DuckDuckGo anti-bot challenge page.
     *
     * @param statusCode HTTP status code
     * @param html       response body
     * @return {@code true} when the page looks like a challenge
     */
    private static boolean isDdgChallengePage(int statusCode, String html) {
        if (statusCode == 202 || statusCode == 418 || statusCode == 429 || statusCode == 503) {
            return true;
        }
        String text = html == null ? "" : html.toLowerCase(Locale.ROOT);
        String[] markers = {"/anomaly.js", "challenge-form", "duckduckgo.com/anomaly.js"};
        for (String marker : markers) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    // ---------- free search engines ----------

    /**
     * Search DuckDuckGo HTML endpoint directly.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return list of result rows (title/url/snippet)
     */
    private static List<Map<String, String>> searchDuckduckgoSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String url = duckduckgoSearchUrl(query);
        HttpResponse<String> response = httpGet(url, timeoutSeconds);
        String body = response.body() == null ? "" : response.body();
        if (isDdgChallengePage(response.statusCode(), body)) {
            throw new RuntimeException("DuckDuckGo anti-bot challenge page returned");
        }
        if (response.statusCode() != 200) {
            throw new RuntimeException("DuckDuckGo returned non-200 status: " + response.statusCode());
        }
        raiseForStatus(response);
        String html = body;

        List<String[]> links = new ArrayList<>();
        Matcher linkMatcher = DDG_LINK_RE.matcher(html);
        while (linkMatcher.find()) {
            links.add(new String[]{linkMatcher.group(1), linkMatcher.group(2)});
        }
        List<String[]> snippets = new ArrayList<>();
        Matcher snippetMatcher = DDG_SNIPPET_RE.matcher(html);
        while (snippetMatcher.find()) {
            String s0 = snippetMatcher.group(1);
            String s1 = snippetMatcher.group(2);
            snippets.add(new String[]{
                    s0 != null ? s0 : "",
                    s1 != null ? s1 : ""});
        }

        int limit = Math.min(maxResults, links.size());
        List<Map<String, String>> rows = new ArrayList<>();
        for (int index = 0; index < limit; index++) {
            String href = links.get(index)[0];
            String titleRaw = links.get(index)[1];
            String snippetRaw = "";
            if (index < snippets.size()) {
                String[] snip = snippets.get(index);
                snippetRaw = !snip[0].isEmpty() ? snip[0] : (!snip[1].isEmpty() ? snip[1] : "");
            }
            Map<String, String> row = new LinkedHashMap<>();
            row.put("title", stripTags(titleRaw).isEmpty()
                    ? "Result " + (index + 1) : stripTags(titleRaw));
            row.put("url", decodeDdgRedirect(href));
            row.put("snippet", stripTags(snippetRaw));
            rows.add(row);
        }
        return rows;
    }

    /**
     * Search DuckDuckGo via the jina.ai reader proxy.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return list of result rows (title/url/snippet)
     */
    private static List<Map<String, String>> searchDuckduckgoViaJinaSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String url = "https://r.jina.ai/http://duckduckgo.com/html/?q=" + urlEncode(query);
        HttpResponse<String> response = httpGet(url, timeoutSeconds);
        raiseForStatus(response);
        String text = response.body() == null ? "" : response.body();

        List<Map<String, String>> rows = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher m = JINA_MARKDOWN_LINK_RE.matcher(text);
        while (m.find()) {
            String titleRaw = m.group(1);
            String href = m.group(2);
            String title = stripTags(titleRaw);
            if (title.isEmpty() || title.startsWith("Image ")) {
                continue;
            }
            String decoded = decodeDdgRedirect(href);
            URI parsed;
            try {
                parsed = URI.create(decoded);
            } catch (IllegalArgumentException e) {
                continue;
            }
            String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.startsWith("http")) {
                continue;
            }
            String netloc = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
            if (netloc.contains("duckduckgo.com")) {
                continue;
            }
            if (seen.contains(decoded)) {
                continue;
            }
            seen.add(decoded);
            Map<String, String> row = new LinkedHashMap<>();
            row.put("title", title);
            row.put("url", decoded);
            row.put("snippet", "");
            rows.add(row);
            if (rows.size() >= maxResults) {
                break;
            }
        }
        return rows;
    }

    /**
     * Search Bing HTML endpoint.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return list of result rows (title/url/snippet)
     */
    private static List<Map<String, String>> searchBingSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String url = "https://www.bing.com/search?q=" + urlEncode(query);
        HttpResponse<String> response = httpGet(url, timeoutSeconds);
        raiseForStatus(response);
        String html = response.body() == null ? "" : response.body();

        List<String> blocks = new ArrayList<>();
        Matcher blockMatcher = BING_BLOCK_RE.matcher(html);
        while (blockMatcher.find()) {
            blocks.add(blockMatcher.group(1));
        }
        List<Map<String, String>> rows = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String block : blocks) {
            Matcher titleMatcher = BING_TITLE_RE.matcher(block);
            if (!titleMatcher.find()) {
                continue;
            }
            String hrefRaw = unescapeHtml(titleMatcher.group(1));
            String href = decodeBingRedirect(hrefRaw);
            String title = stripTags(titleMatcher.group(2));
            if (href.isEmpty() || seen.contains(href)) {
                continue;
            }
            seen.add(href);
            Matcher snippetMatcher = BING_SNIPPET_RE.matcher(block);
            String snippet = snippetMatcher.find() ? stripTags(snippetMatcher.group(1)) : "";
            Map<String, String> row = new LinkedHashMap<>();
            row.put("title", title.isEmpty() ? "Result " + (rows.size() + 1) : title);
            row.put("url", href);
            row.put("snippet", snippet);
            rows.add(row);
            if (rows.size() >= maxResults) {
                break;
            }
        }
        return rows;
    }

    /**
     * Run enabled free search engines in order, returning the first non-empty result.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return a two-element array: {engineName, rows}
     */
    private static Object[] searchFreeSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        List<String> errors = new ArrayList<>();
        List<Object[]> engines = new ArrayList<>();
        if (envFlag(FREE_SEARCH_DDG_ENABLED_ENV, false)) {
            engines.add(new Object[]{"duckduckgo", (SearchEngineRunner)
                    (q, mr, ts) -> searchDuckduckgoSync(q, mr, ts)});
            engines.add(new Object[]{"duckduckgo-jina", (SearchEngineRunner)
                    (q, mr, ts) -> searchDuckduckgoViaJinaSync(q, mr, ts)});
        }
        if (envFlag(FREE_SEARCH_BING_ENABLED_ENV, false)) {
            engines.add(new Object[]{"bing", (SearchEngineRunner)
                    (q, mr, ts) -> searchBingSync(q, mr, ts)});
        }
        if (engines.isEmpty()) {
            throw new RuntimeException("all free search engines are disabled");
        }
        for (Object[] engine : engines) {
            String engineName = (String) engine[0];
            SearchEngineRunner runner = (SearchEngineRunner) engine[1];
            List<Map<String, String>> rows;
            try {
                rows = runner.run(query, maxResults, timeoutSeconds);
            } catch (Exception exc) {
                errors.add(engineName + ": " + exc);
                continue;
            }
            if (rows != null && !rows.isEmpty()) {
                return new Object[]{engineName, rows};
            }
            errors.add(engineName + ": empty result");
        }
        throw new RuntimeException(String.join(" | ", errors));
    }

    /** Functional interface for a free search engine runner. */
    @FunctionalInterface
    private interface SearchEngineRunner {
        List<Map<String, String>> run(String query, int maxResults, int timeoutSeconds) throws Exception;
    }

    /**
     * Human-readable display name for a search engine identifier.
     *
     * @param engine engine identifier
     * @return display name
     */
    private static String engineDisplayName(String engine) {
        switch (engine) {
            case "duckduckgo":
                return "DuckDuckGo";
            case "duckduckgo-jina":
                return "DuckDuckGo (via jina.ai)";
            case "bing":
                return "Bing";
            default:
                return engine;
        }
    }

    // ---------- paid search providers ----------

    /**
     * Extract citation URLs from a Perplexity API response.
     *
     * @param data parsed response JSON
     * @return list of citation URLs
     */
    @SuppressWarnings("unchecked")
    private static List<String> parsePerplexityCitations(Map<String, Object> data) {
        String[] keys = {"citations", "search_results", "web_search_results", "sources"};
        for (String key : keys) {
            Object entriesObj = data.get(key);
            if (!(entriesObj instanceof List<?>)) {
                continue;
            }
            List<?> entries = (List<?>) entriesObj;
            List<String> urls = new ArrayList<>();
            for (Object item : entries) {
                if (item instanceof String) {
                    urls.add((String) item);
                } else if (item instanceof Map<?, ?>) {
                    Map<String, Object> m = (Map<String, Object>) (Map<String, ?>) item;
                    Object maybeUrl = m.get("url");
                    if (maybeUrl == null) {
                        maybeUrl = m.get("link");
                    }
                    if (maybeUrl == null) {
                        maybeUrl = m.get("source_url");
                    }
                    if (maybeUrl != null) {
                        urls.add(String.valueOf(maybeUrl));
                    }
                }
            }
            if (!urls.isEmpty()) {
                return urls;
            }
        }
        return Collections.emptyList();
    }

    /**
     * Run a Perplexity chat-completions search.
     *
     * @param query          search query
     * @param maxResults     maximum citation URLs to keep
     * @param timeoutSeconds request timeout
     * @return result map (provider/answer/urls)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> perplexitySearchSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String perplexityKey = System.getenv("PERPLEXITY_API_KEY");
        if (perplexityKey == null || perplexityKey.isEmpty()) {
            throw new IllegalArgumentException("PERPLEXITY_API_KEY is not set");
        }
        String model = System.getenv("PPLX_MODEL");
        if (model == null || model.isEmpty()) {
            model = "sonar-pro";
        }
        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> systemMsg = new LinkedHashMap<>();
        systemMsg.put("role", "system");
        systemMsg.put("content", "Provide concise answer and include citations.");
        messages.add(systemMsg);
        Map<String, String> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", query);
        messages.add(userMsg);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("max_tokens", 1024);
        payload.put("temperature", 0.2);
        payload.put("stream", false);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + perplexityKey);
        HttpResponse<String> response = httpPostJson(
                Utils.envUrl("PPLX_API_URL", "https://api.perplexity.ai/chat/completions"),
                headers, payload, timeoutSeconds);
        raiseForStatus(response);
        Map<String, Object> data = Json.parseMap(response.body());

        String answer = "";
        Object choicesObj = data.get("choices");
        if (choicesObj instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> firstChoice) {
            Object messageObj = firstChoice.get("message");
            if (messageObj instanceof Map<?, ?> message) {
                Object content = message.get("content");
                answer = content == null ? "" : String.valueOf(content);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", "perplexity");
        result.put("answer", answer == null ? "" : answer.trim());
        List<String> citations = parsePerplexityCitations(data);
        if (citations.size() > maxResults) {
            citations = new ArrayList<>(citations.subList(0, maxResults));
        }
        result.put("urls", citations);
        return result;
    }

    /**
     * Extract web page URLs from a Bocha API response.
     *
     * @param data       parsed response JSON
     * @param maxResults maximum URLs to keep
     * @return list of URLs
     */
    @SuppressWarnings("unchecked")
    private static List<String> extractBochaUrls(Map<String, Object> data, int maxResults) {
        List<Object> candidates = Collections.emptyList();
        Object[] containers = {
                nestedGet(data, "data", "webPages", "value"),
                nestedGet(data, "webPages", "value"),
                nestedGet(data, "data", "webPages"),
                data.get("webPages"),
                nestedGet(data, "data", "results"),
                data.get("results"),
        };
        for (Object container : containers) {
            if (container instanceof List<?> list) {
                candidates = (List<Object>) (List<?>) list;
                break;
            }
        }
        List<String> urls = new ArrayList<>();
        int limit = Math.min(maxResults, candidates.size());
        for (int i = 0; i < limit; i++) {
            Object item = candidates.get(i);
            if (!(item instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) (Map<String, ?>) item;
            Object maybeUrl = m.get("url");
            if (maybeUrl == null) {
                maybeUrl = m.get("link");
            }
            if (maybeUrl != null) {
                urls.add(String.valueOf(maybeUrl));
            }
        }
        return urls;
    }

    /**
     * Extract the summary/answer text from a Bocha API response.
     *
     * @param data parsed response JSON
     * @return answer text, possibly empty
     */
    @SuppressWarnings("unchecked")
    private static String extractBochaAnswer(Map<String, Object> data) {
        Object[] candidates = {
                data.get("summary"),
                data.get("answer"),
                nestedGet(data, "data", "summary"),
                nestedGet(data, "data", "answer"),
                nestedGet(data, "data", "message"),
        };
        for (Object value : candidates) {
            if (value instanceof String) {
                String s = ((String) value).trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        Object webPagesObj = nestedGet(data, "data", "webPages");
        if (webPagesObj instanceof Map<?, ?> webPages) {
            Object valueObj = webPages.get("value");
            if (valueObj instanceof List<?> value) {
                List<String> snippets = new ArrayList<>();
                int limit = Math.min(3, value.size());
                for (int i = 0; i < limit; i++) {
                    Object item = value.get(i);
                    if (!(item instanceof Map<?, ?>)) {
                        continue;
                    }
                    Map<String, Object> m = (Map<String, Object>) (Map<String, ?>) item;
                    Object snippet = m.get("summary");
                    if (snippet == null) {
                        snippet = m.get("snippet");
                    }
                    if (snippet instanceof String) {
                        String s = ((String) snippet).trim();
                        if (!s.isEmpty()) {
                            snippets.add(s);
                        }
                    }
                }
                if (!snippets.isEmpty()) {
                    int snipLimit = Math.min(3, snippets.size());
                    return String.join("\n\n",
                            snippets.subList(0, snipLimit));
                }
            }
        }
        return "";
    }

    /**
     * Run a Bocha web search.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return result map (provider/answer/urls)
     */
    private static Map<String, Object> bochaSearchSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String bochaKey = System.getenv("BOCHA_API_KEY");
        if (bochaKey == null || bochaKey.isEmpty()) {
            throw new IllegalArgumentException("BOCHA_API_KEY is not set");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", query);
        payload.put("summary", true);
        payload.put("count", maxResults);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + bochaKey);
        HttpResponse<String> response = httpPostJson(
                Utils.envUrl("BOCHA_API_URL", "https://api.bocha.cn/v1/web-search"),
                headers, payload, timeoutSeconds);
        raiseForStatus(response);
        Map<String, Object> data = Json.parseMap(response.body());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", "bocha");
        result.put("answer", extractBochaAnswer(data));
        result.put("urls", extractBochaUrls(data, maxResults));
        return result;
    }

    /**
     * Run a SERPER (Google) search.
     *
     * @param query          search query
     * @param maxResults     maximum results
     * @param timeoutSeconds request timeout
     * @return result map (provider/answer/urls)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> serperSearchSync(
            String query, int maxResults, int timeoutSeconds) throws Exception {
        String serperKey = System.getenv("SERPER_API_KEY");
        if (serperKey == null || serperKey.isEmpty()) {
            throw new IllegalArgumentException("SERPER_API_KEY is not set");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("q", query);
        payload.put("num", maxResults);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-API-KEY", serperKey);
        HttpResponse<String> response = httpPostJson(
                Utils.envUrl("SERPER_API_URL", "https://google.serper.dev/search"),
                headers, payload, timeoutSeconds);
        raiseForStatus(response);
        Map<String, Object> data = Json.parseMap(response.body());

        List<String> urls = new ArrayList<>();
        Object organicObj = data.get("organic");
        if (organicObj instanceof List<?> organic) {
            int limit = Math.min(maxResults, organic.size());
            for (int i = 0; i < limit; i++) {
                Object item = organic.get(i);
                if (item instanceof Map<?, ?> m) {
                    Object link = m.get("link");
                    if (link != null) {
                        urls.add(String.valueOf(link));
                    }
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", "serper");
        result.put("answer", "");
        result.put("urls", urls);
        return result;
    }

    /**
     * Run a Jina DeepSearch query.
     *
     * @param query          search query
     * @param timeoutSeconds request timeout
     * @return result map (provider/answer/urls)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> jinaSearchSync(
            String query, int timeoutSeconds) throws Exception {
        String jinaKey = System.getenv("JINA_API_KEY");
        if (jinaKey == null || jinaKey.isEmpty()) {
            throw new IllegalArgumentException("JINA_API_KEY is not set");
        }
        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", query);
        messages.add(userMsg);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", "jina-deepsearch-v1");
        payload.put("messages", messages);
        payload.put("stream", false);
        payload.put("reasoning_effort", "low");

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + jinaKey);
        HttpResponse<String> response = httpPostJson(
                Utils.envUrl("JINA_API_URL", "https://deepsearch.jina.ai/v1/chat/completions"),
                headers, payload, timeoutSeconds);
        raiseForStatus(response);
        Map<String, Object> data = Json.parseMap(response.body());

        String answer = "";
        Object choicesObj = data.get("choices");
        if (choicesObj instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> firstChoice) {
            Object messageObj = firstChoice.get("message");
            if (messageObj instanceof Map<?, ?> message) {
                Object content = message.get("content");
                answer = content == null ? "" : String.valueOf(content);
            }
        }
        List<String> urls = new ArrayList<>();
        Matcher m = URL_IN_TEXT_RE.matcher(answer == null ? "" : answer);
        while (m.find()) {
            urls.add(m.group());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", "jina");
        result.put("answer", answer == null ? "" : answer.trim());
        result.put("urls", urls);
        return result;
    }

    // ---------- tool methods ----------

    /**
     * Free search via DuckDuckGo. Input query and return ranked URLs with snippets.
     *
     * @param query          search query
     * @param maxResults     maximum number of results (clamped to 1..20)
     * @param timeoutSeconds request timeout (clamped to 5..60)
     * @return formatted search result text
     */
    @ToolDefinition(
            name = "mcp_free_search",
            description = "Free search via DuckDuckGo. Input query and return ranked URLs with snippets."
    )
    public static String mcpFreeSearch(String query, int maxResults, int timeoutSeconds) {
        query = query == null ? "" : query.trim();
        if (query.isEmpty()) {
            return "[ERROR]: query cannot be empty.";
        }

        maxResults = Math.max(1, Math.min(maxResults, 20));
        timeoutSeconds = Math.max(5, Math.min(timeoutSeconds, 60));
        String engineUsed;
        List<Map<String, String>> rows;
        try {
            Object[] outcome = searchFreeSync(query, maxResults, timeoutSeconds);
            engineUsed = (String) outcome[0];
            @SuppressWarnings("unchecked")
            List<Map<String, String>> castRows = (List<Map<String, String>>) outcome[1];
            rows = castRows;
        } catch (Exception exc) {
            return "[ERROR]: free search failed: " + exc;
        }

        if (rows == null || rows.isEmpty()) {
            return "No search results for: " + query;
        }

        List<String> lines = new ArrayList<>();
        lines.add("Free search results (" + engineDisplayName(engineUsed) + ") for: " + query);
        int idx = 1;
        for (Map<String, String> row : rows) {
            lines.add(idx + ". " + row.getOrDefault("title", ""));
            lines.add("   URL: " + row.getOrDefault("url", ""));
            String snippet = row.get("snippet");
            if (snippet != null && !snippet.isEmpty()) {
                lines.add("   Snippet: " + snippet);
            }
            idx++;
        }
        return String.join("\n", lines);
    }

    /**
     * Paid search via Bocha/Perplexity/SERPER/JINA. Support
     * provider=auto|bocha|perplexity|serper|jina.
     *
     * @param query          search query
     * @param provider        provider name (auto|bocha|perplexity|serper|jina)
     * @param maxResults     maximum number of results (clamped to 1..20)
     * @param timeoutSeconds request timeout (clamped to 10..120)
     * @return formatted search result text
     */
    @ToolDefinition(
            name = "mcp_paid_search",
            description = "Paid search via Bocha/Perplexity/SERPER/JINA. "
                    + "Support provider=auto|bocha|perplexity|serper|jina."
    )
    public static String mcpPaidSearch(String query, String provider, int maxResults, int timeoutSeconds) {
        query = query == null ? "" : query.trim();
        if (query.isEmpty()) {
            return "[ERROR]: query cannot be empty.";
        }

        provider = (provider == null ? "auto" : provider).trim().toLowerCase(Locale.ROOT);
        Set<String> allowedProviders = Set.of("auto", "bocha", "jina", "serper", "perplexity");
        if (!allowedProviders.contains(provider)) {
            return "[ERROR]: provider must be one of auto|bocha|jina|serper|perplexity.";
        }

        timeoutSeconds = Math.max(10, Math.min(timeoutSeconds, 120));
        maxResults = Math.max(1, Math.min(maxResults, 20));

        List<String> availableProviders = new ArrayList<>();
        if (System.getenv("BOCHA_API_KEY") != null && !System.getenv("BOCHA_API_KEY").isEmpty()) {
            availableProviders.add("bocha");
        }
        if (System.getenv("PERPLEXITY_API_KEY") != null && !System.getenv("PERPLEXITY_API_KEY").isEmpty()) {
            availableProviders.add("perplexity");
        }
        if (System.getenv("SERPER_API_KEY") != null && !System.getenv("SERPER_API_KEY").isEmpty()) {
            availableProviders.add("serper");
        }
        if (System.getenv("JINA_API_KEY") != null && !System.getenv("JINA_API_KEY").isEmpty()) {
            availableProviders.add("jina");
        }

        if (availableProviders.isEmpty()) {
            return "[ERROR]: no paid search API keys configured.";
        }

        List<String> order;
        if (!"auto".equals(provider)) {
            if (!availableProviders.contains(provider)) {
                return "[ERROR]: " + provider + " API key not configured. Available providers: "
                        + String.join(", ", availableProviders);
            }
            order = Collections.singletonList(provider);
        } else {
            order = new ArrayList<>();
            for (String p : new String[]{"bocha", "perplexity", "serper", "jina"}) {
                if (availableProviders.contains(p)) {
                    order.add(p);
                }
            }
        }

        List<String> errors = new ArrayList<>();
        for (String name : order) {
            Map<String, Object> result;
            try {
                result = runPaidProvider(name, query, maxResults, timeoutSeconds);
            } catch (Exception exc) {
                errors.add(name + ": " + exc);
                continue;
            }

            Object answerObj = result.get("answer");
            String answer = answerObj == null ? "" : String.valueOf(answerObj).trim();
            Object urlsObj = result.get("urls");
            List<String> urls = new ArrayList<>();
            if (urlsObj instanceof List<?> rawUrls) {
                int limit = Math.min(maxResults, rawUrls.size());
                for (int i = 0; i < limit; i++) {
                    Object u = rawUrls.get(i);
                    if (u != null) {
                        String us = String.valueOf(u);
                        if (!us.isEmpty()) {
                            urls.add(us);
                        }
                    }
                }
            }
            List<String> lines = new ArrayList<>();
            lines.add("Paid search provider: " + name);
            if (!answer.isEmpty()) {
                lines.add("Answer:");
                lines.add(answer);
            }
            if (!urls.isEmpty()) {
                lines.add("URLs:");
                int idx = 1;
                for (String url : urls) {
                    lines.add(idx + ". " + url);
                    idx++;
                }
            }
            if (answer.isEmpty() && urls.isEmpty()) {
                lines.add("No usable result payload.");
            }
            return String.join("\n", lines);
        }
        return "[ERROR]: paid search failed. " + String.join(" | ", errors);
    }

    /**
     * Dispatch a paid search to the named provider.
     */
    private static Map<String, Object> runPaidProvider(
            String name, String query, int maxResults, int timeoutSeconds) throws Exception {
        switch (name) {
            case "bocha":
                return bochaSearchSync(query, maxResults, timeoutSeconds);
            case "jina":
                return jinaSearchSync(query, timeoutSeconds);
            case "serper":
                return serperSearchSync(query, maxResults, timeoutSeconds);
            case "perplexity":
                return perplexitySearchSync(query, maxResults, timeoutSeconds);
            default:
                throw new IllegalArgumentException("Unknown paid search provider: " + name);
        }
    }

    // ---------- small parsing helpers ----------

    /**
     * URL-encode a value as a query component (spaces become {@code +}).
     *
     * @param value value to encode
     * @return encoded value
     */
    private static String urlEncode(String value) {
        if (value == null) {
            return "";
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("%20", "+");
    }

    /**
     * URL-decode a value.
     *
     * @param value value to decode
     * @return decoded value
     */
    private static String urlDecode(String value) {
        if (value == null) {
            return "";
        }
        return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    /**
     * Parse a raw query string into a list-valued map.
     *
     * @param rawQuery raw query string (without leading {@code ?})
     * @return map of keys to value lists
     */
    private static Map<String, List<String>> parseQueryString(String rawQuery) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key;
            String value;
            if (eq < 0) {
                key = urlDecode(pair);
                value = "";
            } else {
                key = urlDecode(pair.substring(0, eq));
                value = urlDecode(pair.substring(eq + 1));
            }
            result.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return result;
    }

    /**
     * Return the host component of a URL (lowercased).
     *
     * @param url URL string
     * @return lowercased host, or empty when unparseable
     */
    private static String hostOf(String url) {
        try {
            URI parsed = URI.create(url);
            String host = parsed.getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /**
     * Navigate a nested map path, returning the leaf value or {@code null}.
     *
     * @param data  root map
     * @param keys  path keys
     * @return leaf value, or {@code null} if any segment is missing/non-map
     */
    @SuppressWarnings("unchecked")
    private static Object nestedGet(Map<String, Object> data, String... keys) {
        Object current = data;
        for (String key : keys) {
            if (!(current instanceof Map<?, ?>)) {
                return null;
            }
            current = ((Map<String, Object>) (Map<String, ?>) current).get(key);
        }
        return current;
    }
}
