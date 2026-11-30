/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentInterface;

import java.util.List;

/**
 * Released Cards keep interface metadata but use a non-routable placeholder
 * URL so service discovery never treats card static addresses as live
 * candidates (moved up from agent-registry-nacos).
 *
 * @since 0.1.0 (2026)
 */
final class NacosCardRouting {
    /**
     * Placeholder URL written into released Cards instead of instance-bound addresses.
     */
    static final String NON_ROUTABLE_URL = "http://agent-registry.invalid/";

    private NacosCardRouting() {
        throw new AssertionError("utility class");
    }

    /**
     * Returns whether a discovery URL is a live, routable endpoint address.
     *
     * @param url candidate URL
     * @return {@code true} when the URL can be used for routing
     */
    static boolean isRoutable(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String trimmed = url.trim();
        return !trimmed.startsWith(NON_ROUTABLE_URL) && !trimmed.contains("agent-registry.invalid");
    }

    /**
     * Replaces instance-bound Card URLs with {@link #NON_ROUTABLE_URL} so Nacos
     * identity stays instance-independent while SDK required interface fields remain.
     *
     * @param card card to scrub (mutated in place)
     */
    static void scrubInstanceBoundUrls(AgentCard card) {
        if (card == null) {
            return;
        }
        if (card.getUrl() != null && !card.getUrl().isBlank()) {
            card.setUrl(NON_ROUTABLE_URL);
        }
        scrubInterfaces(card.getSupportedInterfaces());
        scrubInterfaces(card.getAdditionalInterfaces());
    }

    private static void scrubInterfaces(List<AgentInterface> interfaces) {
        if (interfaces == null || interfaces.isEmpty()) {
            return;
        }
        for (AgentInterface iface : interfaces) {
            if (iface == null) {
                continue;
            }
            if (iface.getUrl() != null && !iface.getUrl().isBlank()) {
                iface.setUrl(NON_ROUTABLE_URL);
            }
        }
    }
}
