/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JDK {@link HttpClient} token fetcher.
 *
 * @since 0.1.1
 */
public final class JdkTokenHttpClient implements TokenHttpClient {
    /**
     * instance.
     */
    public static final JdkTokenHttpClient INSTANCE = new JdkTokenHttpClient();

    /**
     * client.
     */
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /**
     * Creates a new JdkTokenHttpClient instance.
     */
    private JdkTokenHttpClient() {
        return;
    }

    @Override
    public TokenHttpResponse exchange(String url, String method, Map<String, String> headers, String body) {
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
            if (headers != null) {
                headers.forEach(rb::header);
            }
            String m = method == null ? "POST" : method.toUpperCase(Locale.ROOT);
            String payload = body == null ? "" : body;
            switch (m) {
                case "GET" -> rb.GET();
                case "PUT" -> rb.PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
                default -> rb.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            }
            HttpResponse<String> resp =
                    client.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, String> outHeaders = new LinkedHashMap<>();
            resp.headers().map().forEach((k, v) -> {
                if (v != null && !v.isEmpty()) {
                    outHeaders.put(k, v.get(0));
                }
            });
            // HttpClient lowercases header names; also expose common IAM token header casing
            copyHeaderIgnoreCase(resp.headers().map(), outHeaders, "X-Subject-Token");
            copyHeaderIgnoreCase(resp.headers().map(), outHeaders, "x-subject-token");
            return new TokenHttpResponse(resp.statusCode(), outHeaders, resp.body());
        } catch (InterruptedException e) {
            throw new AuthHookException(
                    "AUTH_HOOK_FAILED",
                    "http",
                    "",
                    "token HTTP exchange interrupted",
                    e);
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            throw new AuthHookException(
                    "AUTH_HOOK_FAILED",
                    "http",
                    "",
                    "token HTTP exchange failed: " + e.getClass().getSimpleName(),
                    e);
        }
    }

    /**
     * copy header ignore case.
     *
     * @param from Map<String, List<String>> value
     * @param to Map<String, String> value
     * @param name String value
     */
    private static void copyHeaderIgnoreCase(
            Map<String, List<String>> from, Map<String, String> to, String name) {
        for (Map.Entry<String, List<String>> e : from.entrySet()) {
            if (e.getKey() != null
                    && e.getKey().equalsIgnoreCase(name)
                    && e.getValue() != null
                    && !e.getValue().isEmpty()) {
                to.put("X-Subject-Token", e.getValue().get(0));
                return;
            }
        }
    }
}
