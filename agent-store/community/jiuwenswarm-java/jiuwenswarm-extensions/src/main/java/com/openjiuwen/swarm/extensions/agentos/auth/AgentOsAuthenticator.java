/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.concurrent.Threads;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Authenticates bearer tokens with AgentOS IAM {@code /api/v1/auth/verify}. */
public final class AgentOsAuthenticator implements CredentialAuthenticator, AutoCloseable {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private final String authServiceUrl;
    private final OkHttpClient http;
    private final Executor executor;

    public AgentOsAuthenticator(String authServiceUrl, double timeoutSeconds) {
        this(authServiceUrl, new OkHttpClient.Builder()
                .callTimeout(Duration.ofMillis(Math.max(1L, (long) (timeoutSeconds * 1000)))).build(),
                Threads.newCachedDaemonExecutor("agentos-auth-"));
    }

    AgentOsAuthenticator(String authServiceUrl, OkHttpClient http, Executor executor) {
        String value = authServiceUrl == null ? "" : authServiceUrl.strip();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        this.authServiceUrl = value;
        this.http = http;
        this.executor = executor;
    }

    @Override
    public CompletableFuture<AuthResult> authenticate(AuthContext context) {
        Object rawToken = context.credentials().get("token");
        if (rawToken == null) {
            return CompletableFuture.completedFuture(AuthResult.failure(
                    "No valid credentials", "UNSUPPORTED_CREDENTIAL"));
        }
        String token = String.valueOf(rawToken);
        for (Map.Entry<String, String> header : context.headers().entrySet()) {
            if ("authorization".equalsIgnoreCase(header.getKey()) && !header.getValue().isBlank()) {
                token = header.getValue();
                break;
            }
        }
        if (token.startsWith("Bearer ")) token = token.substring(7);
        String resolvedToken = token.strip();
        if (resolvedToken.isEmpty()) {
            return CompletableFuture.completedFuture(AuthResult.failure("缺少 token", "MISSING_TOKEN"));
        }
        return CompletableFuture.supplyAsync(() -> verify(resolvedToken), executor);
    }

    private AuthResult verify(String token) {
        if (authServiceUrl.isEmpty()) {
            return AuthResult.failure("auth_service_url is empty", "AUTH_SERVICE_UNAVAILABLE");
        }
        try {
            String body = Json.MAPPER.writeValueAsString(
                    Map.of("token", token, "resource_id", "apps", "action_id", "read"));
            Request request = new Request.Builder()
                    .url(authServiceUrl + "/api/v1/auth/verify")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .post(RequestBody.create(body, JSON))
                    .build();
            try (Response response = http.newCall(request).execute()) {
                String responseBody = response.body() == null ? "" : response.body().string();
                Object parsed = Json.MAPPER.readValue(responseBody, Object.class);
                if (!(parsed instanceof Map<?, ?> root) || !(root.get("data") instanceof Map<?, ?> data)) {
                    return AuthResult.failure("", "INVALID_RESPONSE");
                }
                if (Boolean.TRUE.equals(data.get("valid"))) {
                    Map<String, Object> extensions = new LinkedHashMap<>();
                    extensions.put("username", data.get("username"));
                    extensions.put("role", data.get("role"));
                    extensions.put("auth_method", "token");
                    Object userId = data.containsKey("user_id") ? data.get("user_id") : "";
                    return AuthResult.success(String.valueOf(userId), extensions);
                }
                Object error = data.get("error");
                return new AuthResult(false, "", error == null ? "Token 无效或已过期" : String.valueOf(error), Map.of());
            }
        } catch (IOException error) {
            return new AuthResult(false, "", error.getMessage(), Map.of());
        }
    }

    @Override
    public void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }
}
