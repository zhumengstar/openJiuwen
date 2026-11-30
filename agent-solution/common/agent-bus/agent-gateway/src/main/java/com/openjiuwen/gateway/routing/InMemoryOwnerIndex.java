/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-process {@link OwnerIndex} — the {@code (tenantId, taskId) -> owner}
 * binding table (FEAT-011 L2 §4.3 M1-1, decision D1=a; reworked from the
 * former StickyIndex with unchanged key/TTL/sweeper semantics). Written by the
 * create path on first taskId, read (only) by the resume / GetTask /
 * SubscribeToTask path to route back to the original Task owner.
 *
 * <p>v0830 semantics kept: entries expire after {@code gateway.routing.sticky-ttl-ms}
 * (default 1h; the deployment aligns the value with the FEAT-003 TaskStore TTL)
 * and a background sweeper evicts expired entries every
 * {@code gateway.routing.sticky-cleanup-interval-ms} (default 5min). Owner-hit
 * read paths renew the TTL via {@link #touch(String, String)} (§8 #4) so the
 * retention window slides with the last query.
 *
 * <p>In-memory single-process (decision D1=a); multi-replica Gateway sharing
 * (Redis, FEAT-003) is a later concern — the {@link OwnerIndex} interface is
 * the reserved extension point, NOT this class.
 *
 * @since 0.2.0
 */
@Component
public class InMemoryOwnerIndex implements OwnerIndex {
    private static final Logger log = LoggerFactory.getLogger(InMemoryOwnerIndex.class);

    private final ConcurrentHashMap<Key, Entry> index = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final ScheduledExecutorService sweeper;

    /**
     * No-arg constructor with default TTL (1h) and cleanup interval (5min).
     * Used by tests and when Spring wiring is unavailable.
     */
    public InMemoryOwnerIndex() {
        this(3_600_000L, 300_000L);
    }

    /**
     * Construct with TTL and cleanup interval from config (keys kept from the
     * former sticky-ttl naming to avoid a deployment break, L2 §4.3).
     *
     * @param ttlMillis entry TTL (default 3600000 = 1h)
     * @param cleanupIntervalMillis sweeper interval (default 300000 = 5min)
     */
    public InMemoryOwnerIndex(
            @Value("${gateway.routing.sticky-ttl-ms:3600000}") long ttlMillis,
            @Value("${gateway.routing.sticky-cleanup-interval-ms:300000}") long cleanupIntervalMillis) {
        this.ttlMillis = ttlMillis;
        this.sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = Executors.defaultThreadFactory().newThread(r);
            t.setName("owner-index-sweeper");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, ex) ->
                    log.error("Uncaught exception in owner-index sweeper thread", ex));
            return t;
        });
        if (cleanupIntervalMillis > 0) {
            sweeper.scheduleAtFixedRate(this::evictExpired, cleanupIntervalMillis,
                    cleanupIntervalMillis, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void put(String tenantId, String taskId, String routeHandle, String targetServiceId) {
        index.put(new Key(tenantId, taskId),
                new Entry(routeHandle, targetServiceId, System.currentTimeMillis() + ttlMillis));
    }

    @Override
    public Optional<OwnerBinding> find(String tenantId, String taskId) {
        Key key = new Key(tenantId, taskId);
        Entry e = index.get(key);
        if (e == null) {
            return Optional.empty();
        }
        if (e.expireAt() < System.currentTimeMillis()) {
            index.remove(key, e);
            return Optional.empty();
        }
        return Optional.of(new OwnerBinding(e.routeHandle(), e.targetServiceId()));
    }

    @Override
    public void touch(String tenantId, String taskId) {
        Key key = new Key(tenantId, taskId);
        Entry current = index.get(key);
        if (current == null || current.expireAt() < System.currentTimeMillis()) {
            return;
        }
        Entry renewed = new Entry(current.routeHandle(), current.targetServiceId(),
                System.currentTimeMillis() + ttlMillis);
        index.replace(key, current, renewed);
    }

    @Override
    public void clear() {
        index.clear();
    }

    /**
     * Evict all expired entries (background sweeper).
     */
    private void evictExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<Key, Entry>> it = index.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Entry> en = it.next();
            if (en.getValue().expireAt() < now) {
                it.remove();
            }
        }
    }

    record Entry(String routeHandle, String targetServiceId, long expireAt) {
    }

    /**
     * Composite owner key (FEAT-011 §8.1 #1): {@code tenantId + taskId}. The
     * tenant dimension prevents cross-tenant leakage and survives same-taskId
     * collisions across tenants.
     */
    record Key(String tenantId, String taskId) {
    }
}
