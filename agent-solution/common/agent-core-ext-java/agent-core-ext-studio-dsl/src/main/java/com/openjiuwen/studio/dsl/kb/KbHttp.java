/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.python.SubprocessPythonCodeExecutor;
import com.openjiuwen.studio.dsl.util.OutboundUrlSafety;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal HTTP JSON helper for KB adapters (JDK HttpClient).
 *
 * <p>H16 / Python {@code KB_SSL_VERIFY}: when false (default), TLS certificate verification is
 * disabled so self-signed LakeSearch endpoints work; when true, the JVM default trust store is used.
 *
 * @since 2026-08-25
 */
public final class KbHttp {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Object CLIENT_LOCK = new Object();
    private static volatile HttpClient client;

    private KbHttp() {}

    /**
     * postJson.
     *
     * <p>The endpoint goes through the shared outbound SSRF check, so a private/intranet KB (e.g. an
     * on-prem service at {@code http://10.x.x.x/...}) is rejected unless
     * {@code STUDIO_DSL_OUTBOUND_ALLOW_PRIVATE=true} (or
     * {@code -Dstudio.dsl.outbound.allowPrivate=true}) — see
     * {@link OutboundUrlSafety#prepareOutbound(String)} for the rejection message.
     *
     * @param url url
     * @param headers headers
     * @param body body
     * @return parsed JSON object
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> postJson(String url, Map<String, String> headers, Map<String, Object> body) {
        OutboundUrlSafety.PreparedOutbound prepared = OutboundUrlSafety.prepareOutbound(url);
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(prepared.connectUri())
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8));
            OutboundUrlSafety.applyHostHeader(b, prepared);
            if (headers != null) {
                headers.forEach(b::header);
            }
            if (headers == null || !headers.containsKey("Content-Type")) {
                b.header("Content-Type", "application/json");
            }
            HttpResponse<String> resp =
                    httpClient().send(b.build(), OutboundUrlSafety.limitedStringBodyHandler());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String t = resp.body() == null ? "" : resp.body();
                throw new IllegalStateException(
                        "KB API error: status=" + resp.statusCode() + ", body=" + truncate(t));
            }
            return parseResponseBody(resp.body());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("KB HTTP request failed: " + e.getMessage(), e);
        }
    }

    /**
     * Parse KB JSON object body.
     *
     * <p>L1#36 / oracle ({@code aiohttp.ClientResponse.json()}): empty or blank body is a parse
     * failure, not an empty map.
     *
     * @param body raw response body (may be null)
     * @return parsed JSON object
     */
    public static Map<String, Object> parseResponseBody(String body) {
        String raw = body == null ? "" : body.trim();
        if (raw.isEmpty()) {
            throw new IllegalStateException("KB API response is empty or not valid JSON");
        }
        try {
            Object parsed = SubprocessPythonCodeExecutor.SimpleJson.parse(raw);
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            throw new IllegalStateException("KB API response is not a JSON object");
        } catch (IOException e) {
            throw new IllegalStateException("KB API response is empty or not valid JSON", e);
        }
    }

    /**
     * toJson.
     *
     * @param value value
     * @return json
     */
    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("KB JSON encode failed: " + e.getMessage(), e);
        }
    }

    /**
     * Whether TLS certificate verification is enabled (Python {@code settings.kb.ssl_verify} /
     * env {@code KB_SSL_VERIFY}). Default {@code false}.
     *
     * @return true when certificates must be verified
     */
    static boolean sslVerifyEnabled() {
        String raw = firstNonBlank(System.getenv("KB_SSL_VERIFY"), System.getProperty("KB_SSL_VERIFY"));
        if (raw.isBlank()) {
            raw = System.getProperty("knowledge.kb.ssl.verify");
        }
        if (raw == null || raw.isBlank()) {
            return false;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    /**
     * Drop cached {@link HttpClient} so the next request re-reads {@link #sslVerifyEnabled()} (tests).
     */
    static void resetClientForTests() {
        synchronized (CLIENT_LOCK) {
            client = null;
        }
    }

    static HttpClient httpClient() {
        HttpClient local = client;
        if (local != null) {
            return local;
        }
        synchronized (CLIENT_LOCK) {
            if (client == null) {
                client = buildClient(sslVerifyEnabled());
            }
            return client;
        }
    }

    static HttpClient buildClient(boolean sslVerify) {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
        if (!sslVerify) {
            builder.sslContext(trustAllSslContext());
            SSLParameters params = new SSLParameters();
            // Empty algorithm disables endpoint identification (hostname check) for self-signed KB hosts.
            params.setEndpointIdentificationAlgorithm("");
            builder.sslParameters(params);
        }
        return builder.build();
    }

    private static SSLContext trustAllSslContext() {
        try {
            TrustManager[] trustAll = new TrustManager[] {new TrustAllManager()};
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            ctx.init(null, trustAll, new SecureRandom());
            return ctx;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new IllegalStateException("KB trust-all SSLContext init failed: " + e.getMessage(), e);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return "";
    }

    private static String truncate(String s) {
        return s.length() <= 500 ? s : s.substring(0, 500) + "...";
    }

    static int intOf(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static double doubleOf(Object o, double def) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOf(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Trust-all manager for {@code KB_SSL_VERIFY=false} (self-signed LakeSearch / KB endpoints).
     */
    private static final class TrustAllManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // intentionally empty — KB_SSL_VERIFY=false
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // intentionally empty — KB_SSL_VERIFY=false
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
