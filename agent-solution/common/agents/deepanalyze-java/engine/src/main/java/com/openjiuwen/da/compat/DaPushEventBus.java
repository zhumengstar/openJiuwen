/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 全局推送事件总线——SSE 单协议推送通道的事件分发面。
 *
 * <p>职责：接收文档处理进度与工作流跟踪事件，按订阅键分发给 SSE 推送端点。
 * 与 per-task 的 DaTaskEventBuffer 分属两层：任务缓冲面向单任务 SSE 流，
 * 本总线面向全局推送 SSE 流（多任务/多实体聚合）。按键分发之外另设通配订阅
 * 观测缝（{@link #subscribeAll}）：审计与测试场景的全键事件旁路，不影响
 * 按键分发主路（无按键订阅者时事件对主路仍按丢弃处理）。</p>
 *
 * @since 0.1.3
 */
public final class DaPushEventBus {
    private static final DaPushEventBus INSTANCE = new DaPushEventBus();

    private final Map<String, CopyOnWriteArrayList<Subscriber>> subscribers = new ConcurrentHashMap<>();

    private final List<Subscriber> wildcardSubscribers = new CopyOnWriteArrayList<>();

    private DaPushEventBus() {
    }

    /**
     * 获取单例。
     *
     * @return 总线实例
     */
    public static DaPushEventBus getInstance() {
        return INSTANCE;
    }

    /**
     * 发布事件到指定键的所有订阅者。
     *
     * @param key 订阅键（如 "doc:{kbId}" 或 "workflow:{workflowId}"）
     * @param event 事件名
     * @param data 事件载荷
     */
    public void publish(final String key, final String event, final Object data) {
        List<Subscriber> subs = subscribers.get(key);
        DaEvent daEvent = new DaEvent(event, data);
        if (subs != null) {
            for (Subscriber sub : subs) {
                sub.onEvent(daEvent);
            }
        }
        for (Subscriber observer : wildcardSubscribers) {
            observer.onEvent(daEvent);
        }
    }

    /**
     * 订阅全部键的事件（通配观测缝——审计/观测/测试场景的旁路通道）。
     *
     * <p>按订阅键精确分发的主路不变：无按键订阅者时事件对主路按丢弃处理，
     * 通配订阅者仍会收到。订阅键运行期不可预知的事件（如工作流起止事件）
     * 只能经本通道观测。</p>
     *
     * @param subscriber 订阅者
     * @return 取消订阅句柄
     */
    public Unsubscribe subscribeAll(final Subscriber subscriber) {
        wildcardSubscribers.add(subscriber);
        return () -> wildcardSubscribers.remove(subscriber);
    }

    /**
     * 订阅指定键的事件。
     *
     * @param key 订阅键
     * @param subscriber 订阅者
     * @return 取消订阅句柄
     */
    public Unsubscribe subscribe(final String key, final Subscriber subscriber) {
        subscribers.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(subscriber);
        return () -> {
            List<Subscriber> subs = subscribers.get(key);
            if (subs != null) {
                subs.remove(subscriber);
                if (subs.isEmpty()) {
                    subscribers.remove(key);
                }
            }
        };
    }

    /** 取消订阅句柄（函数式——不抛检查异常）。 */
    @FunctionalInterface
    public interface Unsubscribe {
        /**
         * 取消此前注册的事件订阅。
         */
        void unsubscribe();
    }

    /** 接收指定订阅键所发布事件的回调。 */
    @FunctionalInterface
    public interface Subscriber {
        /**
         * 收到事件。
         *
         * @param event 事件
         */
        void onEvent(DaEvent event);
    }
}
