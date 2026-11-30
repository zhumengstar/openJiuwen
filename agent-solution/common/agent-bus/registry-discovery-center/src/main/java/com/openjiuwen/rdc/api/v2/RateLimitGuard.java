/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-tenant fixed-window rate limit of the unified API (FEAT-048 L2 §3.4):
 * counts requests per tenant per minute bucket and answers 429 RATE_LIMITED
 * beyond the configured ceiling. Disabled mode passes everything through.
 *
 * @since 0.1.0 (2026)
 */
public class RateLimitGuard implements Filter {
    private static final long MINUTE_MILLIS = 60_000L;

    private static final int MAX_TRACKED_TENANTS = 10_000;

    private final boolean enabled;

    private final int limitPerMinute;

    private final Map<String, long[]> counters = new ConcurrentHashMap<>();

    private final AtomicLong totalRejected = new AtomicLong();

    /**
     * Builds the guard.
     *
     * @param enabled whether the limit is enforced
     * @param limitPerMinute allowed requests per tenant per minute
     */
    public RateLimitGuard(boolean enabled, int limitPerMinute) {
        this.enabled = enabled;
        this.limitPerMinute = limitPerMinute;
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        if (!enabled) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        if (!(servletRequest instanceof HttpServletRequest request)
                || !(servletResponse instanceof HttpServletResponse response)) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        Object rawTenantId = request.getAttribute(TenantContextFilter.ATTR_TENANT_ID);
        String tenantId = rawTenantId instanceof String value ? value : null;
        if (exceedsLimit(tenantId)) {
            totalRejected.incrementAndGet();
            ApiErrorWriter.write(response, 429, "RATE_LIMITED",
                    "tenant '" + tenantId + "' exceeded the unified API rate limit of "
                            + limitPerMinute + " requests/minute");
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * Reports how many requests the guard has rejected (observability hook).
     *
     * @return the cumulative rejection count
     */
    public long rejectedTotal() {
        return totalRejected.get();
    }

    private boolean exceedsLimit(String tenantId) {
        evictStaleBuckets();
        long minute = System.currentTimeMillis() / MINUTE_MILLIS;
        long[] slot = counters.computeIfAbsent(tenantId, key -> new long[2]);
        synchronized (slot) {
            if (slot[0] != minute) {
                slot[0] = minute;
                slot[1] = 0;
            }
            slot[1]++;
            return slot[1] > limitPerMinute;
        }
    }

    /**
     * Drops stale minute buckets when the tracked-tenant map grows beyond its
     * bound (defence against unbounded tenant cardinality).
     */
    private void evictStaleBuckets() {
        if (counters.size() <= MAX_TRACKED_TENANTS) {
            return;
        }
        long minute = System.currentTimeMillis() / MINUTE_MILLIS;
        counters.entrySet().removeIf(entry -> entry.getValue()[0] != minute);
    }
}
