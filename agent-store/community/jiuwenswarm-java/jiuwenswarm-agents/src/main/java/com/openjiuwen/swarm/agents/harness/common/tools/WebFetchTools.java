/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Web fetch tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.web_fetch_tools}.
 */
public final class WebFetchTools {

    private static final Logger LOG = LoggerFactory.getLogger(WebFetchTools.class);

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Safari/537.36";

    private static final String FREE_SEARCH_PROXY_URL_ENV = "FREE_SEARCH_PROXY_URL";
    private static final String FREE_SEARCH_SSL_VERIFY_ENV = "FREE_SEARCH_SSL_VERIFY";
    private static final String FREE_SEARCH_DEFAULT_NO_PROXY =
            "127.0.0.1,.huawei.com,localhost,local,.local,10.155.97.247,.myhuaweicloud.com";

    private static final Pattern CHARSET_HEADER_RE =
            Pattern.compile("charset=([^\\s;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHARSET_META_RE =
            Pattern.compile("<meta[^>]+charset=[\"']?\\s*([A-Za-z0-9._-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_RE =
            Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SCRIPT_RE =
            Pattern.compile("<script[^>]*>.*?</script>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern STYLE_RE =
            Pattern.compile("<style[^>]*>.*?</style>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern WS_RE = Pattern.compile("\\s+");

    private WebFetchTools() {
    }

    /**
     * Fetch webpage text content from a URL.
     *
     * <p>Returns status/title/plain text content. Set {@code maxChars=0} to
     * disable output clipping. Use a larger {@code timeoutSeconds} for slow
     * websites.
     *
     * @param url            the URL to fetch
     * @param maxChars       maximum content characters (0 = no limit)
     * @param timeoutSeconds request timeout
     * @return formatted text result
     */
    @ToolDefinition(
            name = "mcp_fetch_webpage",
            description = "Fetch webpage text content from URL. Returns status/title/plain text content. "
                    + "Set max_chars=0 to disable output clipping. "
                    + "Use a larger timeout_seconds for slow websites."
    )
    public static String mcpFetchWebpage(String url, int maxChars, int timeoutSeconds) {
        url = normalizeUrl(url);
        if (url == null || url.isEmpty()) {
            return "[ERROR]: url cannot be empty.";
        }

        if (maxChars < 0) {
            maxChars = 0;
        }

        int maxTimeoutSeconds;
        try {
            String env = System.getenv("MCP_FETCH_WEBPAGE_MAX_TIMEOUT_SECONDS");
            maxTimeoutSeconds = env != null ? Integer.parseInt(env) : 3600;
        } catch (NumberFormatException e) {
            maxTimeoutSeconds = 3600;
        }
        maxTimeoutSeconds = Math.max(1, maxTimeoutSeconds);
        timeoutSeconds = Math.max(1, Math.min(timeoutSeconds, maxTimeoutSeconds));

        Map<String, Object> data;
        try {
            data = fetchWebpageSync(url, timeoutSeconds);
        } catch (Exception e) {
            return "[ERROR]: failed to fetch webpage: " + e.getMessage();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("URL: ").append(data.getOrDefault("url", url)).append("\n");
        sb.append("Status: ").append(data.getOrDefault("status_code", "")).append("\n");
        if (data.get("title") != null && !data.get("title").toString().isEmpty()) {
            sb.append("Title: ").append(data.get("title")).append("\n");
        }
        sb.append("Content:\n");
        String content = clipText(String.valueOf(data.getOrDefault("content", "")), maxChars);
        sb.append(content.isEmpty() ? "[empty]" : content);
        return sb.toString();
    }

    // ---------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------

    private static String normalizeUrl(String url) {
        if (url == null) {
            return "";
        }
        String raw = url.trim();
        if (raw.isEmpty()) {
            return raw;
        }
        String decoded = decodeDdgRedirect(raw);
        if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
            return decoded;
        }
        return "https://" + decoded;
    }

    private static String decodeDdgRedirect(String url) {
        try {
            URI parsed = URI.create(url);
            if (!"/l/".equals(parsed.getPath())) {
                return url;
            }
            String query = parsed.getQuery();
            if (query == null) {
                return url;
            }
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2 && "uddg".equals(kv[0])) {
                    return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return url;
    }

    private static String clipText(String value, int maxChars) {
        if (maxChars <= 0 || value.length() <= maxChars) {
            return value;
        }
        return value.substring(0, maxChars) + "\n...[truncated]";
    }

    private static String stripTags(String value) {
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fetchWebpageSync(String url, int timeoutSeconds) throws Exception {
        HttpClient.Builder clientBuilder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .GET()
                .build();

        HttpClient client = clientBuilder.build();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());

        int statusCode = response.statusCode();
        byte[] raw = response.body() == null ? new byte[0] : response.body();

        // Handle 401/403/429 via Jina reader fallback
        if (statusCode == 401 || statusCode == 403 || statusCode == 429) {
            return fetchViaJinaReaderSync(url, timeoutSeconds);
        }

        if (statusCode >= 400) {
            throw new RuntimeException("HTTP " + statusCode);
        }

        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String text = decodeResponseText(raw, contentType, response);

        String title = "";
        Matcher titleMatch = TITLE_RE.matcher(text);
        if (titleMatch.find()) {
            title = stripTags(titleMatch.group(1));
        }

        if (contentType.toLowerCase().contains("html")) {
            text = SCRIPT_RE.matcher(text).replaceAll(" ");
            text = STYLE_RE.matcher(text).replaceAll(" ");
            text = stripTags(text);
        } else {
            text = WS_RE.matcher(text).replaceAll(" ").trim();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", url);
        result.put("status_code", statusCode);
        result.put("title", title);
        result.put("content", text);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fetchViaJinaReaderSync(String url, int timeoutSeconds) throws Exception {
        String readerUrl = "https://r.jina.ai/" + url;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(readerUrl))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .GET()
                .build();
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());

        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode());
        }

        byte[] raw = response.body() == null ? new byte[0] : response.body();
        String content = new String(raw, StandardCharsets.UTF_8).trim();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", url);
        result.put("status_code", response.statusCode());
        result.put("title", "");
        result.put("content", content);
        return result;
    }

    private static String decodeResponseText(byte[] raw, String contentType, HttpResponse<?> response) {
        if (raw.length == 0) {
            return "";
        }

        // Try to extract declared charset from Content-Type header
        String declared = "";
        Matcher headerMatch = CHARSET_HEADER_RE.matcher(contentType);
        if (headerMatch.find()) {
            declared = headerMatch.group(1).trim().replaceAll("[\"']", "");
        }

        // Try to extract charset from meta tag in head
        if (declared.isEmpty()) {
            byte[] headBytes = new byte[Math.min(raw.length, 4096)];
            System.arraycopy(raw, 0, headBytes, 0, headBytes.length);
            String headStr = new String(headBytes, StandardCharsets.ISO_8859_1);
            Matcher metaMatch = CHARSET_META_RE.matcher(headStr);
            if (metaMatch.find()) {
                declared = metaMatch.group(1).trim();
            }
        }

        // Build candidate charset list
        java.util.List<String> candidates = new java.util.ArrayList<>();
        String declaredLower = declared.toLowerCase();
        if (!declaredLower.isEmpty()
                && !declaredLower.equals("iso-8859-1")
                && !declaredLower.equals("latin-1")
                && !declaredLower.equals("latin1")) {
            candidates.add(declaredLower);
        }
        candidates.add("utf-8");
        candidates.add("gb18030");
        candidates.add("big5");
        candidates.add("shift_jis");
        candidates.add("windows-1252");
        candidates.add("iso-8859-1");

        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String enc : candidates) {
            String e = enc.trim().toLowerCase();
            if (e.isEmpty() || seen.contains(e)) {
                continue;
            }
            seen.add(e);
            try {
                Charset charset = Charset.forName(e);
                return new String(raw, charset);
            } catch (Exception ex) {
                continue;
            }
        }

        return new String(raw, StandardCharsets.UTF_8);
    }
}
