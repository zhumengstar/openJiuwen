/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.agentfw;

import com.openjiuwen.service.adapters.versatile.autoconfigure.VersatileProperties;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Agent handler that forwards service requests to a Versatile-compatible HTTP endpoint.
 *
 * @since 2026-06-30
 */
public class VersatileAgentHandler implements AgentHandler {
    private static final Logger log = LoggerFactory.getLogger(VersatileAgentHandler.class);

    private final VersatileHttpClient client;
    private final VersatileRequestExtractor extractor;
    private final VersatileProperties properties;
    private final IntentAgentResolver agentResolver;

    public VersatileAgentHandler(VersatileProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.client = new VersatileHttpClient(this.properties);
        this.extractor = new VersatileRequestExtractor(this.properties);
        this.agentResolver = new IntentAgentResolver(properties);
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        log.info("Handling Versatile query conversation_id={} stream={} user_id={} tenant_id={} messages={}",
                request.getConversationId(), request.isStream(), request.getUserId(),
                request.getTenantId(), request.getMessages().size());
        log.debug("Versatile query request={}", logServeRequest(request));
        Map<String, Object> result = VersatileQueryResults.resolve(request, invokeForQuery(request), log,
                "Versatile query");
        QueryResponse response = new QueryResponse(result, request.getConversationId());
        log.info("Completed Versatile query conversation_id={} content_present={}",
                request.getConversationId(), result.get("content") != null
                        && !String.valueOf(result.get("content")).isEmpty());
        log.debug("Versatile query response conversation_id={} result={}",
                request.getConversationId(), result);
        return response;
    }

    private List<QueryChunk> invokeForQuery(ServeRequest request) {
        VersatileRequestExtractor.RemoteRequest remoteRequest = extractor.extract(request);
        logRemoteRequest("Resolved Versatile remote request", request, remoteRequest);
        VersatileResponseExtractor responseExtractor = new VersatileResponseExtractor(properties, agentResolver);
        List<QueryChunk> chunks = new ArrayList<>();
        try {
            client.postStream(remoteRequest, line -> {
                chunks.addAll(responseExtractor.consumeLine(line));
            });
            chunks.addAll(responseExtractor.finish());
        } catch (IOException | InterruptedException | RuntimeException exception) {
            log.error("Versatile invocation failed conversation_id={}", request.getConversationId(), exception);
            throw new IllegalStateException("Versatile invocation failed", exception);
        }
        return chunks;
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        log.info("Handling Versatile streamQuery conversation_id={} stream={} user_id={} tenant_id={} messages={}",
                request.getConversationId(), request.isStream(), request.getUserId(),
                request.getTenantId(), request.getMessages().size());
        log.debug("Versatile streamQuery request={}", logServeRequest(request));
        try {
            List<QueryChunk> finalEvents = execute(request, observer);
            if (observer.isCancelled()) {
                log.warn("Versatile streamQuery cancelled conversation_id={}", request.getConversationId());
                return;
            }
            VersatileQueryResults.completeStream(request, observer, finalEvents, log, "Versatile streamQuery");
        } catch (CancellationException ignored) {
            // Observer cancellation is a normal stream termination path.
            log.warn("Versatile streamQuery cancelled conversation_id={}", request.getConversationId());
        } catch (RuntimeException exception) {
            log.error("Versatile streamQuery failed conversation_id={}", request.getConversationId(), exception);
            observer.onError(exception);
        }
    }

    private List<QueryChunk> execute(ServeRequest request, QueryStreamObserver observer) {
        VersatileRequestExtractor.RemoteRequest remoteRequest = extractor.extract(request);
        logRemoteRequest("Resolved Versatile remote request", request, remoteRequest);
        VersatileResponseExtractor responseExtractor = new VersatileResponseExtractor(properties, agentResolver);
        try {
            client.postStream(remoteRequest, line -> {
                if (observer != null && observer.isCancelled()) {
                    throw new CancellationException();
                }
                VersatileQueryResults.emit(responseExtractor.consumeLine(line), observer);
                if (observer != null && observer.isCancelled()) {
                    throw new CancellationException();
                }
            });
            if (observer != null && observer.isCancelled()) {
                throw new CancellationException();
            }
            List<QueryChunk> finalEvents = VersatileQueryResults.enrichDelegateInterrupts(
                    responseExtractor.finish(), request);
            VersatileQueryResults.emit(finalEvents, observer);
            return finalEvents;
        } catch (CancellationException exception) {
            throw exception;
        } catch (IOException | InterruptedException | RuntimeException exception) {
            log.error("Versatile invocation failed conversation_id={}", request.getConversationId(), exception);
            throw new IllegalStateException("Versatile invocation failed", exception);
        }
    }

    private Map<String, Object> logServeRequest(ServeRequest request) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("conversation_id", request.getConversationId());
        data.put("stream", request.isStream());
        data.put("user_id", request.getUserId());
        data.put("space_id", request.getSpaceId());
        data.put("tenant_id", request.getTenantId());
        if (properties.isLogMaskSensitive()) {
            data.put("messages", maskMessages(request.getMessages()));
            data.put("metadata", maskMetadata(request.getMetadata()));
        } else {
            data.put("messages", request.getMessages());
            data.put("metadata", request.getMetadata());
        }
        return data;
    }

    private static List<Map<String, Object>> maskMessages(List<Map<String, Object>> messages) {
        if (messages == null) {
            return List.of();
        }
        List<Map<String, Object>> masked = new ArrayList<>(messages.size());
        for (Map<String, Object> msg : messages) {
            Map<String, Object> copy = new LinkedHashMap<>(msg);
            Object content = copy.get("content");
            if (content != null) {
                copy.put("content", "***masked***");
            }
            masked.add(copy);
        }
        return masked;
    }

    private static Map<String, Object> maskMetadata(Map<String, Object> metadata) {
        if (metadata == null) {
            return Map.of();
        }
        Map<String, Object> masked = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            masked.put(entry.getKey(), "***masked***");
        }
        return masked;
    }

    private void logRemoteRequest(
            String message, ServeRequest request, VersatileRequestExtractor.RemoteRequest remoteRequest) {
        log.info("{} conversation_id={} url={} headers={} params={} body_keys={}",
                message, request.getConversationId(), remoteRequest.url(),
                remoteRequest.headers().size(), remoteRequest.params().size(), remoteRequest.body().keySet());
        if (properties.isLogMaskSensitive()) {
            log.debug("Versatile remote request conversation_id={} url={} headers_keys={} params_keys={} body_keys={}",
                    request.getConversationId(), remoteRequest.url(),
                    remoteRequest.headers().keySet(), remoteRequest.params().keySet(), remoteRequest.body().keySet());
        } else {
            log.debug("Versatile remote request conversation_id={} request={}",
                    request.getConversationId(), VersatileHttpClient.logRequest(remoteRequest, remoteRequest.url()));
        }
    }
}
