/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.a2a.gateway;

import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.http.ServerSentEvent;
import org.a2aproject.sdk.client.http.ServerSentEventParser;
import org.a2aproject.sdk.spec.A2AClientException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * A2A HTTP client that converts downstream HTTP 4xx/5xx into an explicit
 * streaming failure (LLD Feat-Func-028 §7.3「显式失败，不降级」).
 *
 * <p>The SDK's {@link JdkA2AHttpClient} streaming path only reports
 * {@code onError} for HTTP 401/403 (body handler checks exactly those two
 * statuses); any other non-2xx response (400/500/502...) falls through to
 * SSE line parsing, the error body is swallowed, the stream ends without a
 * terminal event and without invoking the error callback — the caller's
 * result future then hangs until its own {@code orTimeout} safety net,
 * misreporting a downstream rejection as "no response". This wrapper keeps
 * the SDK's exact streaming semantics for 2xx responses (mirroring
 * {@code JdkA2AHttpClient.JdkBuilder.asyncRequest}: {@link
 * ServerSentEventParser} line feeding, non-SSE body buffering, completion
 * runnable) and adds an explicit non-2xx check: the error body is read and
 * reported exactly once to the error consumer as an {@link A2AClientException}
 * carrying the HTTP status, so the caller fails fast instead of timing out.</p>
 *
 * <p>Transport-level failures (connection refused, TLS errors, ...) keep the
 * SDK behavior: the unwrapped cause is reported to the error consumer.</p>
 *
 * @since 0.1.2
 */
final class EdpaA2aStatusCheckingHttpClient implements A2AHttpClient {
    /** 错误体透出上限：避免把下游整段响应灌进异常消息/日志。 */
    private static final int MAX_ERROR_BODY_CHARS = 500;

    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaA2aStatusCheckingHttpClient.class);

    private final A2AHttpClient delegate;
    private final HttpClient httpClient;

    EdpaA2aStatusCheckingHttpClient() {
        this.delegate = new JdkA2AHttpClient();
        // 镜像 JdkA2AHttpClient 的传输配置（HTTP/2 + NORMAL 重定向）
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public GetBuilder createGet() {
        return delegate.createGet();
    }

    @Override
    public PostBuilder createPost() {
        return new CheckingPostBuilder(delegate.createPost(), httpClient);
    }

    @Override
    public DeleteBuilder createDelete() {
        return delegate.createDelete();
    }

    /**
     * POST builder that records the transport's request shape and, for the
     * streaming call, checks the HTTP status before SSE parsing.
     */
    private static final class CheckingPostBuilder implements PostBuilder {
        private final PostBuilder delegate;
        private final HttpClient httpClient;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String url = "";
        private String body = "";

        private CheckingPostBuilder(PostBuilder delegate, HttpClient httpClient) {
            this.delegate = delegate;
            this.httpClient = httpClient;
        }

        @Override
        public PostBuilder url(String url) {
            this.url = url;
            delegate.url(url);
            return this;
        }

        @Override
        public PostBuilder addHeader(String name, String value) {
            headers.put(name, value);
            delegate.addHeader(name, value);
            return this;
        }

        @Override
        public PostBuilder addHeaders(Map<String, String> map) {
            if (map != null) {
                map.forEach(this::addHeader);
            }
            return this;
        }

        @Override
        public PostBuilder body(String body) {
            this.body = body;
            delegate.body(body);
            return this;
        }

        @Override
        public A2AHttpResponse post() throws IOException, InterruptedException {
            // 同步路径（非流式 RPC）：SDK 的 post() 自身已对 401/403 抛错，其余状态码由
            // transport 的 !success() 检查兜底，这里原样委托
            return delegate.post();
        }

        @Override
        public CompletableFuture<Void> postAsyncSSE(Consumer<ServerSentEvent> eventConsumer,
                Consumer<Throwable> errorConsumer, Runnable doneRunnable) throws IOException, InterruptedException {
            AtomicBoolean useSseParser = new AtomicBoolean();
            AtomicBoolean errorReported = new AtomicBoolean();
            AtomicReference<String> errorBody = new AtomicReference<>();
            AtomicReference<Integer> errorStatus = new AtomicReference<>();
            // 镜像 JdkA2AHttpClient.asyncRequest：同一个 parser + 错误上报去重
            ServerSentEventParser parser = new ServerSentEventParser(eventConsumer, errorConsumer);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(url))
                    .header(ACCEPT, EVENT_STREAM)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            headers.forEach(requestBuilder::header);
            HttpRequest request = requestBuilder.build();
            return httpClient.sendAsync(request, responseInfo -> {
                int status = responseInfo.statusCode();
                if (status >= 200 && status < 300) {
                    String contentType = responseInfo.headers().firstValue(CONTENT_TYPE).orElse("");
                    useSseParser.set(contentType.contains(EVENT_STREAM));
                    return HttpResponse.BodyHandlers
                            .fromLineSubscriber(new StreamingLineSubscriber(useSseParser, parser, eventConsumer,
                                    errorConsumer, errorReported, doneRunnable))
                            .apply(responseInfo);
                }
                // 非 2xx：读错误体，流结束时统一显式上报
                errorStatus.set(status);
                return HttpResponse.BodySubscribers.mapping(
                        HttpResponse.BodyHandlers.ofString().apply(responseInfo),
                        bodyText -> {
                            errorBody.set(bodyText);
                            return null;
                        });
            }).handle((response, failure) -> {
                if (failure != null) {
                    // 传输层失败（连接拒绝等）：镜像 SDK 语义，解包后显式上报一次
                    Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                    if (errorReported.compareAndSet(false, true)) {
                        errorConsumer.accept(cause);
                    }
                    return null;
                }
                if (errorStatus.get() != null && errorReported.compareAndSet(false, true)) {
                    Integer status = errorStatus.get();
                    String detail = truncate(errorBody.get());
                    LOGGER.warn("EdpaA2A gateway: downstream rejected streaming send with HTTP {}: {}", status,
                            detail.isBlank() ? "<no error body>" : detail);
                    errorConsumer.accept(new A2AClientException(
                            "EdpaA2A gateway: downstream HTTP " + status + " rejected streaming send"
                                    + (detail.isBlank() ? "" : ": " + detail), null));
                }
                return null;
            });
        }

        private static String truncate(String value) {
            if (value == null || value.isBlank()) {
                return "";
            }
            return value.length() <= MAX_ERROR_BODY_CHARS
                    ? value
                    : value.substring(0, MAX_ERROR_BODY_CHARS) + "...";
        }
    }

    /**
     * 流式响应行订阅者：镜像 JdkA2AHttpClient.JdkBuilder$1 的语义——SSE 内容走
     * {@link ServerSentEventParser}，非 SSE 内容缓冲为单个原始事件，流结束时
     * flush 并触发完成回调；错误只上报一次。
     */
    private static final class StreamingLineSubscriber implements Flow.Subscriber<String> {
        private final AtomicBoolean useSseParser;
        private final ServerSentEventParser parser;
        private final Consumer<ServerSentEvent> eventConsumer;
        private final Consumer<Throwable> errorConsumer;
        private final AtomicBoolean errorReported;
        private final Runnable doneRunnable;
        private final StringBuilder nonSseBodyBuffer = new StringBuilder();
        private Flow.Subscription subscription;

        private StreamingLineSubscriber(AtomicBoolean useSseParser, ServerSentEventParser parser,
                Consumer<ServerSentEvent> eventConsumer, Consumer<Throwable> errorConsumer,
                AtomicBoolean errorReported, Runnable doneRunnable) {
            this.useSseParser = useSseParser;
            this.parser = parser;
            this.eventConsumer = eventConsumer;
            this.errorConsumer = errorConsumer;
            this.errorReported = errorReported;
            this.doneRunnable = doneRunnable;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(String line) {
            if (useSseParser.get()) {
                parser.processLine(line);
            } else {
                if (nonSseBodyBuffer.length() > 0) {
                    nonSseBodyBuffer.append('\n');
                }
                nonSseBodyBuffer.append(line);
            }
            if (subscription != null) {
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable error) {
            if (errorReported.compareAndSet(false, true)) {
                errorConsumer.accept(error);
            }
            if (subscription != null) {
                subscription.cancel();
            }
        }

        @Override
        public void onComplete() {
            if (!errorReported.get()) {
                if (useSseParser.get()) {
                    parser.flush();
                } else if (nonSseBodyBuffer.length() > 0) {
                    eventConsumer.accept(new ServerSentEvent(nonSseBodyBuffer.toString()));
                } else {
                    // 非 SSE 且无缓冲内容：无原始事件可补发（镜像 SDK 行为）
                    LOGGER.debug("EdpaA2A gateway: stream ended with no SSE content to flush");
                }
                doneRunnable.run();
            }
            if (subscription != null) {
                subscription.cancel();
            }
        }
    }
}
