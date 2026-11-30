/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Description of a Gateway route plus its optional install/cleanup hooks.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.routing.route_binding.GatewayRouteBinding} dataclass.
 * Mutable POJO (the Python dataclass is mutable by default). The interceptor and handler fields mirror Python's
 * {@code Callable} types — Java surfaces them as {@code java.util.function} types where the signature is fixed, and
 * {@code Object} where the Python callable accepts varargs/kwargs.
 *
 * @since 0.2.0
 */
public class GatewayRouteBinding {

    private String path;
    @com.fasterxml.jackson.annotation.JsonProperty("channel_id")
    private String channelId;
    private Set<String> forwardMethods = Set.of();
    private Set<String> forwardNoLocalHandlerMethods = Set.of();
    /** Inbound interceptor — Python {@code Callable[..., Awaitable[bool]]}; returns {@code true} to short-circuit. */
    private transient java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
            inboundInterceptor;
    /** Outbound interceptor — Python {@code Callable[..., Awaitable[bool]]}. */
    private transient java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
            outboundInterceptor;
    /** Cleanup handler — Python {@code Callable[..., Any]} (sync). */
    private transient Consumer<GatewayRouteBinding> cleanupHandler;
    /** Disconnect handler — Python {@code Callable[..., Any]} (sync). */
    private transient Consumer<GatewayRouteBinding> disconnectHandler;
    /** Session-bind handler — Python {@code Callable[..., Any]}; called when a session is bound. */
    private transient Consumer<GatewayRouteBinding> sessionBindHandler;
    /** Install hook — Python {@code Callable[[Any], None]} (sync, takes the owning gateway). */
    private transient Consumer<Object> install;
    /**
     * V2: external Channel that delegates ws registration (e.g. tui's TuiChannel).
     * {@code null} = no delegation.
     */
    private transient Object wsChannel;

    /**
     * No-arg constructor (for Jackson + mirroring dataclass defaults).
     *
     * @since 0.2.0
     */
    public GatewayRouteBinding() {
    }

    /**
     * Required-fields constructor.
     *
     * @param path route path
     * @param channelId channel id
     * @since 0.2.0
     */
    public GatewayRouteBinding(String path, String channelId) {
        this.path = path;
        this.channelId = channelId;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public Set<String> getForwardMethods() {
        return forwardMethods;
    }

    public void setForwardMethods(Set<String> forwardMethods) {
        this.forwardMethods = forwardMethods != null ? forwardMethods : Set.of();
    }

    public Set<String> getForwardNoLocalHandlerMethods() {
        return forwardNoLocalHandlerMethods;
    }

    public void setForwardNoLocalHandlerMethods(Set<String> forwardNoLocalHandlerMethods) {
        this.forwardNoLocalHandlerMethods = forwardNoLocalHandlerMethods != null ? forwardNoLocalHandlerMethods
                : Set.of();
    }

    public java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
            getInboundInterceptor() {
        return inboundInterceptor;
    }

    public void setInboundInterceptor(
            java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
                    inboundInterceptor) {
        this.inboundInterceptor = inboundInterceptor;
    }

    public java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
            getOutboundInterceptor() {
        return outboundInterceptor;
    }

    public void setOutboundInterceptor(
            java.util.function.BiFunction<GatewayRouteBinding, Object, CompletableFuture<Boolean>>
                    outboundInterceptor) {
        this.outboundInterceptor = outboundInterceptor;
    }

    public Consumer<GatewayRouteBinding> getCleanupHandler() {
        return cleanupHandler;
    }

    public void setCleanupHandler(Consumer<GatewayRouteBinding> cleanupHandler) {
        this.cleanupHandler = cleanupHandler;
    }

    public Consumer<GatewayRouteBinding> getDisconnectHandler() {
        return disconnectHandler;
    }

    public void setDisconnectHandler(Consumer<GatewayRouteBinding> disconnectHandler) {
        this.disconnectHandler = disconnectHandler;
    }

    public Consumer<Object> getInstall() {
        return install;
    }

    public void setInstall(Consumer<Object> install) {
        this.install = install;
    }

    public Consumer<GatewayRouteBinding> getSessionBindHandler() {
        return sessionBindHandler;
    }

    public void setSessionBindHandler(Consumer<GatewayRouteBinding> sessionBindHandler) {
        this.sessionBindHandler = sessionBindHandler;
    }

    public Object getWsChannel() {
        return wsChannel;
    }

    public void setWsChannel(Object wsChannel) {
        this.wsChannel = wsChannel;
    }
}
