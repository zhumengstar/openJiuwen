/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * CardKit primitives for one Feishu streaming response card.
 *
 * <p>Mirrors Python's {@code feishu_streaming_card.py}.
 * Provides {@link FeishuCardKitClient} (async wrapper around CardKit streaming endpoints:
 * create/update/close card, token caching) and {@link FeishuStreamingSession}
 * (accumulate model output and update exactly one CardKit card with debounced flushing).
 *
 * @since 0.2.5
 */
public final class FeishuStreamingCard {

    private FeishuStreamingCard() {
    }

    static final String FEISHU_API_BASE = "https://open.feishu.cn/open-apis";
    static final long TOKEN_REFRESH_MARGIN_SECONDS = 60;
    static final java.util.Set<Integer> AUTH_ERROR_CODES = java.util.Set.of(99991663, 99991664);

    // ── CardKitError ──────────────────────────────────────

    public static final class CardKitError extends RuntimeException {
        public CardKitError(String message) {
            super(message);
        }

        public CardKitError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ── FeishuCardKitClient ───────────────────────────────

    /**
     * Small async wrapper around the CardKit streaming endpoints.
     *
 * <p>Uses {@link HttpClient} for HTTP calls, with token caching and automatic refresh on auth errors.
     */
    public static final class FeishuCardKitClient {

        private static final ObjectMapper JSON = new ObjectMapper();

        private final String appId;
        private final String appSecret;
        private final double timeoutSeconds;
        private final HttpClient httpClient;
        private final ReentrantLock tokenLock = new ReentrantLock();

        private volatile String token = "";
        private volatile double tokenExpiresAt = 0.0;

        public FeishuCardKitClient(String appId, String appSecret) {
            this(appId, appSecret, 10.0);
        }

        public FeishuCardKitClient(String appId, String appSecret, double timeoutSeconds) {
            this.appId = appId;
            this.appSecret = appSecret;
            this.timeoutSeconds = timeoutSeconds;
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis((long) (timeoutSeconds * 1000)))
                    .build();
        }

        public CompletableFuture<String> createCard() {
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("schema", "2.0");
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("streaming_mode", true);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("content", "正在生成回复…");
            config.put("summary", summary);
            Map<String, Object> streamingConfig = new LinkedHashMap<>();
            streamingConfig.put("print_frequency_ms", Map.of("default", 50));
            streamingConfig.put("print_step", Map.of("default", 25));
            streamingConfig.put("print_strategy", "delay");
            config.put("streaming_config", streamingConfig);
            card.put("config", config);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("elements", java.util.List.of(
                    Map.of("tag", "markdown", "element_id", "content", "content", "")));
            card.put("body", body);

            return authorizedRequest("POST", "/cardkit/v1/cards", Map.of(
                    "type", "card_json", "data", toJsonString(card)
            )).thenCompose(data -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> dataMap = (Map<String, Object>) data.get("data");
                String cardId = dataMap != null ? String.valueOf(dataMap.getOrDefault("card_id", "")) : "";
                if (cardId.isEmpty()) {
                    return CompletableFuture.failedFuture(
                            new CardKitError("CardKit create response did not contain data.card_id"));
                }
                return CompletableFuture.completedFuture(cardId);
            });
        }

        public CompletableFuture<Void> updateContent(String cardId, String content, int sequence) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", content);
            body.put("sequence", sequence);
            body.put("uuid", UUID.randomUUID().toString().replace("-", ""));
            return authorizedRequest("PUT",
                    "/cardkit/v1/cards/" + cardId + "/elements/content/content", body)
                    .thenApply(d -> null);
        }

        public CompletableFuture<Void> closeCard(String cardId, String summary, int sequence) {
            Map<String, Object> settings = new LinkedHashMap<>();
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("streaming_mode", false);
            config.put("summary", Map.of("content", summary.length() > 100 ? summary.substring(0, 100) : summary));
            settings.put("config", config);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("settings", toJsonString(settings));
            body.put("sequence", sequence);
            body.put("uuid", UUID.randomUUID().toString().replace("-", ""));
            return authorizedRequest("PATCH",
                    "/cardkit/v1/cards/" + cardId + "/settings", body)
                    .thenApply(d -> null);
        }

        // ── authorized request with token retry ──

        private CompletableFuture<Map<String, Object>> authorizedRequest(
                String method, String path, Map<String, Object> body) {
            return getToken().thenCompose(tok -> {
                Map<String, Object> bodyCopy = new LinkedHashMap<>(body);
                return doRequest(method, path, tok, bodyCopy)
                        .thenCompose(result -> CompletableFuture.completedFuture(result))
                        .exceptionallyCompose(ex -> {
                            String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
                            if (msg.contains("authentication")) {
                                tokenLock.lock();
                                try {
                                    if (token.equals(tok)) {
                                        token = "";
                                        tokenExpiresAt = 0.0;
                                    }
                                } finally {
                                    tokenLock.unlock();
                                }
                                return getToken().thenCompose(tok2 ->
                                        doRequest(method, path, tok2, new LinkedHashMap<>(body)));
                            }
                            return CompletableFuture.failedFuture(ex);
                        });
            });
        }

        private CompletableFuture<String> getToken() {
            double now = System.nanoTime() / 1_000_000_000.0;
            if (!token.isEmpty() && now < tokenExpiresAt) {
                return CompletableFuture.completedFuture(token);
            }
            tokenLock.lock();
            try {
                now = System.nanoTime() / 1_000_000_000.0;
                if (!token.isEmpty() && now < tokenExpiresAt) {
                    return CompletableFuture.completedFuture(token);
                }
                Map<String, Object> tokenBody = Map.of("app_id", appId, "app_secret", appSecret);
                return doRequest("POST", "/auth/v3/tenant_access_token/internal", null, tokenBody)
                        .thenApply(data -> {
                            String tok = String.valueOf(data.getOrDefault("tenant_access_token", ""));
                            if (tok.isEmpty()) {
                                throw new CardKitError("CardKit token response did not contain tenant_access_token");
                            }
                            int expire = intOr(data.get("expire"), 7200);
                            long lifetime = Math.max(0, expire - TOKEN_REFRESH_MARGIN_SECONDS);
                            token = tok;
                            tokenExpiresAt = (System.nanoTime() / 1_000_000_000.0) + lifetime;
                            return tok;
                        });
            } finally {
                tokenLock.unlock();
            }
        }

        @SuppressWarnings("unchecked")
        private CompletableFuture<Map<String, Object>> doRequest(
                String method, String path, String bearerToken, Map<String, Object> body) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                            .uri(URI.create(FEISHU_API_BASE + path))
                            .timeout(Duration.ofMillis((long) (timeoutSeconds * 1000)));
                    if (bearerToken != null && !bearerToken.isEmpty()) {
                        reqBuilder.header("Authorization", "Bearer " + bearerToken);
                    }
                    if ("POST".equals(method)) {
                        reqBuilder.header("Content-Type", "application/json; charset=UTF-8")
                                .POST(HttpRequest.BodyPublishers.ofString(toJsonString(body)));
                    } else if ("PUT".equals(method)) {
                        reqBuilder.header("Content-Type", "application/json; charset=UTF-8")
                                .PUT(HttpRequest.BodyPublishers.ofString(toJsonString(body)));
                    } else if ("PATCH".equals(method)) {
                        reqBuilder.header("Content-Type", "application/json; charset=UTF-8")
                                .method("PATCH", HttpRequest.BodyPublishers.ofString(toJsonString(body)));
                    } else if ("GET".equals(method)) {
                        reqBuilder.GET();
                    } else {
                        throw new CardKitError("Unsupported HTTP method: " + method);
                    }

                    HttpResponse<String> response = httpClient.send(reqBuilder.build(),
                            HttpResponse.BodyHandlers.ofString());
                    Map<String, Object> data = JSON.readValue(response.body(), Map.class);

                    int code = intOr(data.get("code"), 0);
                    if (response.statusCode() == 401 || AUTH_ERROR_CODES.contains(code)) {
                        throw new CardKitError("CardKit authentication failed");
                    }
                    if (response.statusCode() >= 400 || code != 0) {
                        String msg = String.valueOf(data.getOrDefault("msg", ""));
                        throw new CardKitError("CardKit request failed: http=" + response.statusCode()
                                + " code=" + code + ", message is " + msg);
                    }
                    return data;
                } catch (CardKitError e) {
                    throw e;
                } catch (Exception e) {
                    throw new CardKitError("CardKit request failed: " + e.getMessage(), e);
                }
            });
        }

        private static String toJsonString(Object obj) {
            try {
                return JSON.writeValueAsString(obj);
            } catch (Exception e) {
                throw new CardKitError("Failed to serialize JSON: " + e.getMessage(), e);
            }
        }

        private static int intOr(Object value, int fallback) {
            if (value == null) return fallback;
            if (value instanceof Number n) return n.intValue();
            try {
                return Integer.parseInt(String.valueOf(value).strip());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }

    // ── FeishuStreamingSession ───────────────────────────

    /**
     * Accumulate model output and update exactly one CardKit card.
     *
 * <p>Debounces content updates so the CardKit API isn't called on every token.
     */
    public static final class FeishuStreamingSession {

        private final FeishuCardKitClient cardkit;
        private final java.util.function.Function<String, CompletableFuture<Void>> sendCard;
        private final int debounceMs;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicInteger sequence = new AtomicInteger(0);
        private final ScheduledExecutorService scheduler;

        private volatile String cardId = "";
        private volatile String text = "";
        private volatile boolean closed = false;
        private volatile boolean closing = false;
        private final AtomicReference<java.util.concurrent.ScheduledFuture<?>> flushTask = new AtomicReference<>();

        public FeishuStreamingSession(FeishuCardKitClient cardkit,
                                       java.util.function.Function<String, CompletableFuture<Void>> sendCard) {
            this(cardkit, sendCard, 150);
        }

        public FeishuStreamingSession(FeishuCardKitClient cardkit,
                                       java.util.function.Function<String, CompletableFuture<Void>> sendCard,
                                       int debounceMs) {
            this.cardkit = cardkit;
            this.sendCard = sendCard;
            this.debounceMs = debounceMs;
            this.scheduler = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "feishu-streaming-flush");
                t.setDaemon(true);
                return t;
            });
        }

        public String getRenderedText() {
            return text;
        }

        public boolean isActive() {
            return !cardId.isEmpty() && !closed && !closing;
        }

        public CompletableFuture<Void> start() {
            return cardkit.createCard().thenCompose(cid -> {
                cardId = cid;
                return sendCard.apply(toJsonString(Map.of("type", "card", "data", Map.of("card_id", cid))))
                        .exceptionally(ex -> {
                            cardkit.closeCard(cardId, "", nextSequence());
                            throw new RuntimeException(ex);
                        });
            });
        }

        public void replace(String newText) {
            if (isActive()) {
                text = newText;
                scheduleFlush();
            }
        }

        public CompletableFuture<String> finalizeCard(String finalText) {
            if (closed) {
                return CompletableFuture.completedFuture(text);
            }
            closing = true;
            if (finalText != null && !finalText.isEmpty()) {
                text = mergeStreamedAndFinal(text, finalText);
            }
            java.util.concurrent.ScheduledFuture<?> pending = flushTask.get();
            CompletableFuture<Void> flushWait = pending != null
                    ? CompletableFuture.runAsync(() -> {
                        try { pending.get(debounceMs + 100, TimeUnit.MILLISECONDS); }
                        catch (Exception ignored) {}
                    })
                    : CompletableFuture.completedFuture(null);
            return flushWait.thenCompose(v -> writeSnapshot(text)
                    .thenCompose(v2 -> cardkit.closeCard(cardId, text, nextSequence()))
                    .thenApply(v3 -> {
                        closed = true;
                        scheduler.shutdownNow();
                        return text;
                    })
            );
        }

        public CompletableFuture<String> finalizeCard() {
            return finalizeCard("");
        }

        private void scheduleFlush() {
            java.util.concurrent.ScheduledFuture<?> existing = flushTask.get();
            if (existing == null || existing.isDone()) {
                java.util.concurrent.ScheduledFuture<?> task = scheduler.schedule(() -> {
                    if (isActive()) {
                        String snapshot = text;
                        writeSnapshot(snapshot).thenRun(() -> {
                            if (isActive() && !snapshot.equals(text)) {
                                flushTask.set(null);
                                scheduleFlush();
                            }
                        });
                    }
                }, debounceMs, TimeUnit.MILLISECONDS);
                flushTask.set(task);
            }
        }

        private CompletableFuture<Void> writeSnapshot(String content) {
            return CompletableFuture.runAsync(() -> {
                writeLock.lock();
                try {
                    cardkit.updateContent(cardId, content, nextSequence()).join();
                } finally {
                    writeLock.unlock();
                }
            });
        }

        private int nextSequence() {
            return sequence.incrementAndGet();
        }
    }

    // ── merge helper ───────────────────────────────────────

    static String mergeStreamedAndFinal(String streamed, String finalText) {
        if (finalText == null || finalText.strip().isEmpty()) {
            return streamed;
        }
        if (streamed.strip().isEmpty() || finalText.startsWith(streamed)) {
            return finalText;
        }
        if (streamed.startsWith(finalText)) {
            return streamed;
        }
        return finalText.length() >= streamed.length() ? finalText : streamed;
    }

    private static String toJsonString(Object obj) {
        try {
            return new ObjectMapper().writeValueAsString(obj);
        } catch (Exception e) {
            throw new CardKitError("Failed to serialize JSON: " + e.getMessage(), e);
        }
    }
}
