/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.HttpContextBridge;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.spec.paths.AgentServicePaths;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Entry filter that produces the {@code http.request} SERVER root span for every agent
 * request. The request body is cached so the downstream controller can still consume it;
 * the span is carried to the loop thread via {@link HttpContextBridge}. On SSE requests
 * the span ends with the async response (AsyncListener), on sync requests it ends when
 * the filter chain returns.
 *
 * @since 2026-08-07
 */
public class HttpRequestSpanFilter extends OncePerRequestFilter {
    private static final Logger LOGGER = LoggerFactory.getLogger(HttpRequestSpanFilter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> HOSTED_PATHS = Set.of(
            "/a2a", "/a2a/", AgentServicePaths.QUERY_V1, AgentServicePaths.QUERY_LEGACY,
            AgentServicePaths.QUERY_V1_REACTIVE, AgentServicePaths.RESET_CONVERSATION_V1,
            AgentServicePaths.RESET_CONVERSATION_LEGACY);

    private final Tracer tracer;
    private final HttpContextBridge bridge;
    private final boolean hosted;
    private final EgressContextStash.Local defaultStash;

    public HttpRequestSpanFilter(Tracer tracer, HttpContextBridge bridge) {
        this(tracer, bridge, false, null);
    }

    /**
     * Custom REST shares the default bridge and stash without selecting from its business payload.
     *
     * @param tracer span tracer
     * @param bridge default HTTP context bridge
     * @param hosted whether hosted target selection is enabled
     * @param defaultStash default instance egress context stash, or null
     */
    public HttpRequestSpanFilter(Tracer tracer, HttpContextBridge bridge, boolean hosted,
            EgressContextStash.Local defaultStash) {
        this.tracer = tracer;
        this.bridge = bridge;
        this.hosted = hosted;
        this.defaultStash = defaultStash;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        CachedBodyRequest wrapped = request instanceof CachedBodyRequest cached
                ? cached : new CachedBodyRequest(request);
        String body = new String(wrapped.cachedBody(), StandardCharsets.UTF_8);
        Optional<String> parsedConversationId = parseConversationId(body);
        if (parsedConversationId.isEmpty()) {
            LOGGER.warn("otel trajectory disabled for request: no conversationId in body");
            filterChain.doFilter(wrapped, response);
            return;
        }
        String conversationId = parsedConversationId.get();

        Span span = tracer.spanBuilder("http.request")
                .setSpanKind(SpanKind.SERVER)
                .setParent(W3cTraceContextParser.parseToContext(request.getHeader("traceparent")))
                .startSpan();
        span.setAttribute("http.request.method", request.getMethod());
        span.setAttribute("http.route", request.getRequestURI());
        span.setAttribute("session.id", conversationId);
        span.setAttribute("openjiuwen.http.request_body", body);
        AtomicReference<HttpContextBridge> selectedBridge = new AtomicReference<>(bridge);
        AtomicReference<EgressContextStash.Local> selectedStash = new AtomicReference<>(defaultStash);
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean deferred = hosted && (HOSTED_PATHS.contains(path) || path.startsWith("/a2a/agents/"));
        if (deferred) {
            selectedBridge.set(null);
            selectedStash.set(null);
            HostedIngressResolver.observeSelection(wrapped, target -> {
                target.extension(HttpContextBridge.class).ifPresent(local -> {
                    selectedBridge.set(local);
                    local.put(conversationId, new HttpContextBridge.Entry(span));
                });
                selectedStash.set(target.extension(EgressContextStash.Local.class).orElse(null));
            });
        } else {
            bridge.put(conversationId, new HttpContextBridge.Entry(span));
        }

        try {
            filterChain.doFilter(wrapped, response);
        } finally {
            finish(request, response,
                    new SpanCompletion(conversationId, span, selectedBridge.get(), selectedStash.get(), deferred));
        }
    }

    private record SpanCompletion(String conversationId, Span span, HttpContextBridge bridge,
            EgressContextStash.Local stash, boolean isDeferred) {
    }

    private void finish(HttpServletRequest request, HttpServletResponse response, SpanCompletion completion) {
        if (request.isAsyncStarted()) {
            request.getAsyncContext().addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    endSpan(completion, response, "complete");
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    endSpan(completion, response, "timeout");
                }

                @Override
                public void onError(AsyncEvent event) {
                    endSpan(completion, response, "error");
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                    // Reactive streaming may start another async cycle after dispatch.
                    event.getAsyncContext().addListener(this);
                }
            });
            return;
        }
        endSpan(completion, response, "complete");
    }

    private void endSpan(SpanCompletion completion, HttpServletResponse response, String outcome) {
        Span span = completion.span();
        String conversationId = completion.conversationId();
        HttpContextBridge selectedBridge = completion.bridge();
        EgressContextStash.Local selectedStash = completion.stash();
        try {
            long statusCode = (long) response.getStatus();
            span.setAttribute("http.response.status_code", statusCode);
            // 响应摘要（合法 JSON，合同口径：限模式——SSE 响应体流式写出不缓存，摘要含状态码与完成原因）
            span.setAttribute("openjiuwen.http.response_summary",
                    "{\"status\":" + statusCode + ",\"outcome\":\"" + outcome + "\"}");
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException e) {
            LOGGER.warn("otel http span status write failed: {}", e.getClass().getSimpleName());
        } finally {
            span.end();
            if (selectedBridge != null) {
                selectedBridge.remove(conversationId);
            }
            // 出站父上下文暂存随会话收尾一并清理（详见 SessionFilteredAgentRail.afterInvoke 注释）
            if (selectedStash != null) {
                selectedStash.remove(conversationId);
            }
            if (selectedStash == null && !completion.isDeferred()) {
                EgressContextStash.remove(conversationId);
            }
        }
    }

    private static Optional<String> parseConversationId(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            JsonNode id = node.get("conversationId");
            if (id == null) {
                id = node.get("conversation_id");
            }
            if (id == null) {
                // A2A JSON-RPC shape: params.message.contextId (mapped to conversationId downstream)
                JsonNode message = node.path("params").path("message");
                id = message.get("contextId");
            }
            return id != null && id.isTextual() && !id.asText().isBlank()
                    ? Optional.of(id.asText()) : Optional.empty();
        } catch (JsonProcessingException | IllegalStateException | NullPointerException e) {
            return Optional.empty();
        }
    }
}
