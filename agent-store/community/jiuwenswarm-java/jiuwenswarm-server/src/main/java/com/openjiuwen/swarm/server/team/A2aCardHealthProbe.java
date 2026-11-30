/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Credential-free heartbeat against the public A2A Agent Card endpoint. */
final class A2aCardHealthProbe implements RemoteMemberLifecycleManager.HealthProbe {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

    private final RemoteAgentCardResolver resolver;
    private final HttpClient client;

    A2aCardHealthProbe(RemoteAgentCardResolver resolver) {
        this(resolver, HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    A2aCardHealthProbe(RemoteAgentCardResolver resolver, HttpClient client) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.client = Objects.requireNonNull(client, "client");
    }

    @Override
    public CompletableFuture<Boolean> healthy(RemoteAgentEntry entry) {
        String value = resolver.resolveCardUrl(entry.name());
        if (value == null || value.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException error) {
            return CompletableFuture.completedFuture(false);
        }
        if (!ALLOWED_SCHEMES.contains(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
            return CompletableFuture.completedFuture(false);
        }
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET().build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenApply(response -> response.statusCode() >= 200 && response.statusCode() < 300);
    }
}
