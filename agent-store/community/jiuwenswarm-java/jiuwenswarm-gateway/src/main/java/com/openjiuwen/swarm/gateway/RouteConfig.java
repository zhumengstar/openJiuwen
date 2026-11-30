/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.eclipse.jetty.websocket.api.Session;

/**
 * Per-route configuration (mirrors Python {@code RouteConfig}).
 *
 * <p>One route = one WebSocket path (e.g. {@code /acp}, {@code /cli}) with its own
 * channel id, forward method set, local handlers, and interceptors.
 *
 * @since 0.2.0
 */
public class RouteConfig {

    private final String path;
    private final String channelId;
    private Set<String> forwardMethods = new HashSet<>();
    private Set<String> forwardNoLocalHandlerMethods = new HashSet<>();
    private final Map<String, LocalHandler> localHandlers = new LinkedHashMap<>();
    private InboundInterceptor inboundInterceptor;
    private OutboundInterceptor outboundInterceptor;
    private Runnable cleanupHandler;
    private DisconnectHandler disconnectHandler;
    private SessionBindHandler sessionBindHandler;
    private Object wsChannel;

    public RouteConfig(String path, String channelId) {
        this.path = path;
        this.channelId = channelId;
    }

    public String getPath() { return path; }
    public String getChannelId() { return channelId; }
    public Set<String> getForwardMethods() { return forwardMethods; }
    public void setForwardMethods(Set<String> forwardMethods) { this.forwardMethods = forwardMethods; }
    public Set<String> getForwardNoLocalHandlerMethods() { return forwardNoLocalHandlerMethods; }
    public void setForwardNoLocalHandlerMethods(Set<String> forwardNoLocalHandlerMethods) {
        this.forwardNoLocalHandlerMethods = forwardNoLocalHandlerMethods;
    }
    public Map<String, LocalHandler> getLocalHandlers() { return localHandlers; }
    public InboundInterceptor getInboundInterceptor() { return inboundInterceptor; }
    public void setInboundInterceptor(InboundInterceptor inboundInterceptor) { this.inboundInterceptor = inboundInterceptor; }
    public OutboundInterceptor getOutboundInterceptor() { return outboundInterceptor; }
    public void setOutboundInterceptor(OutboundInterceptor outboundInterceptor) { this.outboundInterceptor = outboundInterceptor; }
    public Runnable getCleanupHandler() { return cleanupHandler; }
    public void setCleanupHandler(Runnable cleanupHandler) { this.cleanupHandler = cleanupHandler; }
    public DisconnectHandler getDisconnectHandler() { return disconnectHandler; }
    public void setDisconnectHandler(DisconnectHandler disconnectHandler) { this.disconnectHandler = disconnectHandler; }
    public SessionBindHandler getSessionBindHandler() { return sessionBindHandler; }
    public void setSessionBindHandler(SessionBindHandler sessionBindHandler) { this.sessionBindHandler = sessionBindHandler; }
    public Object getWsChannel() { return wsChannel; }
    public void setWsChannel(Object wsChannel) { this.wsChannel = wsChannel; }

    @FunctionalInterface
    public interface LocalHandler {
        CompletableFuture<Void> apply(Session ws, String reqId, Map<String, Object> params, String sessionId);
    }

    @FunctionalInterface
    public interface InboundInterceptor {
        CompletableFuture<Boolean> apply(Session ws, Map<String, Object> data);
    }

    @FunctionalInterface
    public interface OutboundInterceptor {
        CompletableFuture<Boolean> apply(com.openjiuwen.swarm.common.schema.Message msg, Session ws);
    }

    @FunctionalInterface
    public interface DisconnectHandler {
        CompletableFuture<Void> apply(Session ws, java.util.List<String> staleSessionKeys,
                                       java.util.List<String> staleRequestKeys);
    }

    @FunctionalInterface
    public interface SessionBindHandler {
        CompletableFuture<Void> apply(String channelId, String sessionId);
    }
}
