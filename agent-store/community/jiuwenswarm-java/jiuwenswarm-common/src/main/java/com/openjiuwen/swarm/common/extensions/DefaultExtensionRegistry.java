/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Thread-safe default registry with stable priority ordering. */
public final class DefaultExtensionRegistry implements ExtensionRegistry {
    private final ExtensionConfig config;
    private final Map<String, BaseExtension> extensions = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<RegisteredHook>> hooks = new ConcurrentHashMap<>();
    private final AtomicLong registrationSequence = new AtomicLong();

    public DefaultExtensionRegistry(ExtensionConfig config) {
        this.config = config;
    }

    @Override
    public ExtensionConfig getConfig() {
        return config;
    }

    @Override
    public void registerExtension(BaseExtension extension) {
        if (extension == null) throw new IllegalArgumentException("extension cannot be null");
        extension.getMetadata().validate();
        String id = extension.getMetadata().getId();
        BaseExtension previous = extensions.putIfAbsent(id, extension);
        if (previous != null && previous != extension) {
            throw new IllegalStateException("extension already registered: " + id);
        }
    }

    @Override
    public Optional<BaseExtension> unregisterExtension(String extensionId) {
        return Optional.ofNullable(extensions.remove(extensionId));
    }

    @Override
    public List<BaseExtension> getExtensions() {
        return extensions.values().stream()
                .sorted(Comparator.comparing(item -> item.getMetadata().getId())).toList();
    }

    @Override
    public <T extends BaseExtension> Optional<T> findExtension(Class<T> type) {
        return getExtensions().stream().filter(type::isInstance).map(type::cast).findFirst();
    }

    @Override
    public void registerHook(String event, HookHandler handler, int priority) {
        if (event == null || event.isBlank()) throw new IllegalArgumentException("event cannot be blank");
        if (handler == null) throw new IllegalArgumentException("handler cannot be null");
        var eventHooks = hooks.computeIfAbsent(event, ignored -> new CopyOnWriteArrayList<>());
        eventHooks.add(new RegisteredHook(handler, priority, registrationSequence.getAndIncrement()));
        eventHooks.sort(Comparator.comparingInt(RegisteredHook::priority)
                .thenComparingLong(RegisteredHook::sequence));
    }

    @Override
    public void unregisterHook(String event, HookHandler handler) {
        var eventHooks = hooks.get(event);
        if (eventHooks == null) return;
        eventHooks.removeIf(item -> item.handler() == handler);
        if (eventHooks.isEmpty()) hooks.remove(event, eventHooks);
    }

    @Override
    public CompletableFuture<Void> trigger(String event, Object context) {
        List<RegisteredHook> snapshot = new ArrayList<>(
                hooks.getOrDefault(event, new CopyOnWriteArrayList<>()));
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (RegisteredHook registered : snapshot) {
            chain = chain.thenCompose(ignored -> {
                CompletableFuture<Void> result = registered.handler().handle(context);
                return result == null ? CompletableFuture.completedFuture(null) : result;
            });
        }
        return chain;
    }

    private record RegisteredHook(HookHandler handler, int priority, long sequence) { }
}
