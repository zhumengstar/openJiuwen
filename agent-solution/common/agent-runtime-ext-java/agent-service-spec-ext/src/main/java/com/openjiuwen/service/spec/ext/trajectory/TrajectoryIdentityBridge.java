/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.trajectory;

/**
 * 入口链路标识静态桥：bus 消费等无法经 Spring 注入拿到 TraceContextCarrier 的模块，
 * 经本桥上报入口标识（contextId / traceId / tenant / channel），由 trajectory.link
 * 装配侧注册实现写入统一 carrier。未注册实现时全部为 no-op——未启用 trajectory.link
 * 时零行为变化。
 *
 * @since 2026-08-28
 */
public final class TrajectoryIdentityBridge {
    private static volatile IngressIdentityConsumer consumer;

    private TrajectoryIdentityBridge() {
    }

    /**
     * Registers the identity consumer (trajectory assembly up).
     *
     * @param ingressIdentityConsumer consumer instance
     */
    public static void register(IngressIdentityConsumer ingressIdentityConsumer) {
        consumer = ingressIdentityConsumer;
    }

    /**
     * Clears the registration (shutdown / tests).
     */
    public static void clear() {
        consumer = null;
    }

    /**
     * Forwards an ingress identity binding (no-op when nothing is registered).
     *
     * @param identity ingress identity (null-safe)
     */
    public static void bind(IngressIdentity identity) {
        IngressIdentityConsumer current = consumer;
        if (current != null && identity != null) {
            current.accept(identity);
        }
    }

    /**
     * Ingress identity to bind into the shared trace context carrier.
     *
     * @param contextId carrier key (resolved contextId, or taskId fallback for continuation)
     * @param traceId   upstream trace id (may be null; consumer then degrades-generates)
     * @param tenantId  tenant id (may be null)
     * @param channel   ingress channel (e.g. "bus")
     */
    public record IngressIdentity(String contextId, String traceId, String tenantId, String channel) {
    }

    /**
     * Consumer of ingress identity bindings (installed by the trajectory assembly).
     */
    @FunctionalInterface
    public interface IngressIdentityConsumer {
        /**
         * Accepts an ingress identity binding.
         *
         * @param identity identity (never null)
         */
        void accept(IngressIdentity identity);
    }
}
