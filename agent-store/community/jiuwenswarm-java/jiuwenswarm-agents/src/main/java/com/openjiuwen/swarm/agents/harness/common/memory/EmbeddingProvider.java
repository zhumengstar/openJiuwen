/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.OpenRouterAttribution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Embedding providers for the memory system.
 *
 * <p>Corresponds to Python {@code memory/embeddings.py}.
 */
public abstract class EmbeddingProvider {

    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingProvider.class);

    public String id = "base";
    public String model = "base";
    public int dims = 0;

    /** Generate embedding for a query. */
    public abstract CompletableFuture<List<Double>> embedQuery(String text);

    /** Generate embeddings for multiple documents. */
    public abstract CompletableFuture<List<List<Double>>> embedDocuments(List<String> texts);

    /** OpenAI-compatible embedding provider (supports DashScope, OpenAI, etc.). */
    public static class OpenAICompatibleEmbeddingProvider extends EmbeddingProvider {

        private static final Logger LOG = LoggerFactory.getLogger(OpenAICompatibleEmbeddingProvider.class);

        public String apiKey;
        public String baseUrl;
        private HttpClient client;

        public OpenAICompatibleEmbeddingProvider(String apiKey, String model, String baseUrl) {
            super.id = "openai_compatible";
            Map<String, String> embedConfig = MemoryConfig.getEmbedConfig();

            this.apiKey = firstNonEmpty(
                    apiKey,
                    System.getenv("EMBED_KEY"),
                    System.getenv("EMBED_API_KEY"),
                    embedConfig.get("api_key"));
            this.model = firstNonEmpty(
                    model,
                    System.getenv("EMBED_MODEL"),
                    System.getenv("EMBEDDING_MODEL"),
                    embedConfig.get("model"));
            this.baseUrl = firstNonEmpty(
                    baseUrl,
                    System.getenv("EMBED_BASE"),
                    System.getenv("EMBED_BASE_URL"),
                    embedConfig.get("base_url"));

            if (this.baseUrl != null && this.baseUrl.endsWith("/embeddings")) {
                this.baseUrl = this.baseUrl.substring(0, this.baseUrl.length() - "/embeddings".length());
            }
            this.dims = 1024;
        }

        private HttpClient getClient() {
            if (client == null) {
                client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(60))
                        .build();
            }
            return client;
        }

        private boolean isOpenRouterEndpoint() {
            return baseUrl != null && baseUrl.toLowerCase().contains("openrouter.ai");
        }

        private Map<String, String> buildRequestHeaders() {
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + apiKey);
            headers.put("Content-Type", "application/json");
            if (isOpenRouterEndpoint()) {
                headers.putAll(OpenRouterAttribution.OPENROUTER_ATTRIBUTION_HEADERS);
            }
            return headers;
        }

        @Override
        public CompletableFuture<List<Double>> embedQuery(String text) {
            return embedDocuments(List.of(text)).thenApply(embeddings ->
                    embeddings.isEmpty() ? List.of() : embeddings.get(0));
        }

        @Override
        public CompletableFuture<List<List<Double>>> embedDocuments(List<String> texts) {
            if (apiKey == null || apiKey.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "Embedding API key not configured. "
                                + "Set embed.api_key in config.yaml or EMBED_API_KEY environment variable."));
            }
            return CompletableFuture.supplyAsync(() -> {
                try {
                    Map<String, Object> body = new HashMap<>();
                    body.put("model", model);
                    body.put("input", texts);
                    body.put("encoding_format", "float");
                    String jsonBody = Json.stringify(body);

                    HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/embeddings"))
                            .timeout(Duration.ofSeconds(60))
                            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
                    for (Map.Entry<String, String> h : buildRequestHeaders().entrySet()) {
                        reqBuilder.header(h.getKey(), h.getValue());
                    }

                    HttpResponse<String> response = getClient().send(
                            reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

                    if (response.statusCode() != 200) {
                        throw new RuntimeException("Embedding API failed: " + response.body());
                    }
                    Map<String, Object> data = Json.parseMap(response.body());
                    List<?> dataList = (List<?>) data.get("data");
                    List<List<Double>> embeddings = new ArrayList<>();
                    if (dataList != null) {
                        dataList.stream()
                                .sorted((a, b) -> {
                                    int ia = getIndex(a);
                                    int ib = getIndex(b);
                                    return Integer.compare(ia, ib);
                                })
                                .forEach(item -> {
                                    Map<?, ?> itemMap = (Map<?, ?>) item;
                                    Object emb = itemMap.get("embedding");
                                    if (emb instanceof List<?> embList) {
                                        List<Double> embedding = new ArrayList<>();
                                        for (Object v : embList) {
                                            embedding.add(((Number) v).doubleValue());
                                        }
                                        embeddings.add(embedding);
                                    }
                                });
                    }
                    if (!embeddings.isEmpty()) {
                        dims = embeddings.get(0).size();
                    }
                    return embeddings;
                } catch (Exception e) {
                    throw new RuntimeException("Embedding API call failed", e);
                }
            });
        }

        private int getIndex(Object item) {
            if (item instanceof Map<?, ?> m && m.get("index") instanceof Number n) {
                return n.intValue();
            }
            return 0;
        }
    }

    /** Mock embedding provider for testing. */
    public static class MockEmbeddingProvider extends EmbeddingProvider {

        public MockEmbeddingProvider() {
            super.id = "mock";
            super.model = "mock";
            super.dims = 128;
        }

        @Override
        public CompletableFuture<List<Double>> embedQuery(String text) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    MessageDigest md = MessageDigest.getInstance("MD5");
                    byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    for (byte b : digest) {
                        sb.append(String.format("%02x", b));
                    }
                    String hash = sb.toString();
                    long seed = Long.parseLong(hash.substring(0, 8), 16);
                    java.util.Random rng = new java.util.Random(seed);
                    List<Double> result = new ArrayList<>(128);
                    for (int i = 0; i < 128; i++) {
                        result.add(rng.nextDouble(-1, 1));
                    }
                    return result;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        @Override
        public CompletableFuture<List<List<Double>>> embedDocuments(List<String> texts) {
            List<CompletableFuture<List<Double>>> futures = new ArrayList<>();
            for (String t : texts) {
                futures.add(embedQuery(t));
            }
            return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .thenApply(v -> futures.stream().map(CompletableFuture::join).toList());
        }
    }

    /** Create embedding provider based on configuration. */
    public static CompletableFuture<EmbeddingProvider> createEmbeddingProvider(
            String provider, String model, String fallback) {
        if ("mock".equals(provider)) {
            return CompletableFuture.completedFuture(new MockEmbeddingProvider());
        }
        Map<String, String> embedConfig = MemoryConfig.getEmbedConfig();
        String embedKey = firstNonEmpty(
                System.getenv("EMBED_KEY"),
                System.getenv("EMBED_API_KEY"),
                embedConfig.get("api_key"));
        if (embedKey != null && !embedKey.isEmpty()) {
            return CompletableFuture.completedFuture(new OpenAICompatibleEmbeddingProvider(
                    embedKey,
                    firstNonEmpty(model, System.getenv("EMBED_MODEL"), System.getenv("EMBEDDING_MODEL"), embedConfig.get("model")),
                    firstNonEmpty(System.getenv("EMBED_BASE"), System.getenv("EMBED_BASE_URL"), embedConfig.get("base_url"))));
        }
        if ("mock".equals(fallback)) {
            LOG.warn("Embedding API key not found, using mock provider");
            return CompletableFuture.completedFuture(new MockEmbeddingProvider());
        }
        return CompletableFuture.failedFuture(new IllegalArgumentException(
                "Embedding API key not configured. Set embed.api_key in config.yaml or EMBED_API_KEY environment variable."));
    }

    public static CompletableFuture<EmbeddingProvider> createEmbeddingProvider() {
        return createEmbeddingProvider("auto", null, "mock");
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return null;
    }
}
