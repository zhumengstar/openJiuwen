/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.controller.a2a.client.A2AOutboundRequest;
import com.openjiuwen.service.app.controller.a2a.client.A2APropagationHeaderProvider;
import com.openjiuwen.service.app.controller.a2a.client.A2APropagationHeaderRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Propagates the verified caller identity onto each outbound A2A request, so the
 * delegated-to runtime authorizes the original user rather than the service.
 *
 * <p>The identity is read from the outbound JSON-RPC body the runtime already carries:
 * the batch coordinator writes {@code params.metadata.userId} server-side from the
 * verified ingress request, and the ingress header snapshot under
 * {@code params.metadata.headers} holds the space/tenant the entry filter injected
 * after token verification. The provider re-exports these as {@code x-user-id} /
 * {@code x-space-id} / {@code x-tenant-id} headers — propagation-style headers the
 * hook contract allows. The channel itself is authenticated separately by the service
 * token {@code Authorization} header from the {@code ExternalAuthenticator}.</p>
 *
 * <p>Body-derived identity (not a conversation registry) sidesteps the interrupt
 * protocol's scope gap: a delegation suspends the handler between two query legs and
 * the A2A send happens between them, after any per-query scope has closed.</p>
 *
 * @since 2026-10-21
 */
public class IdentityPropagationProvider implements A2APropagationHeaderProvider, InitializingBean, DisposableBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(IdentityPropagationProvider.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private A2APropagationHeaderRegistry.Registration registration;

    @Override
    public Map<String, String> headersFor(A2AOutboundRequest request) {
        Map<String, String> headers = identityOf(request.body());
        if (!headers.isEmpty()) {
            LOGGER.info("[authflow] A2A identity propagation {}", headers);
        }
        return headers;
    }

    private static Map<String, String> identityOf(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode metadata = MAPPER.readTree(body).path("params").path("metadata");
            JsonNode ingressHeaders = metadata.path("headers");
            Map<String, String> headers = new LinkedHashMap<>();
            putIfText(headers, "x-user-id", metadata.path("userId"));
            putIfText(headers, "x-space-id", ingressHeaders.path("x-space-id"));
            putIfText(headers, "x-tenant-id", ingressHeaders.path("x-tenant-id"));
            return headers;
        } catch (JsonProcessingException unreadable) {
            // Not a JSON-RPC message/send body (e.g. a card GET); nothing to propagate.
            return Map.of();
        }
    }

    private static void putIfText(Map<String, String> headers, String name, JsonNode value) {
        if (value.isTextual() && !value.asText().isBlank()) {
            headers.put(name, value.asText());
        }
    }

    @Override
    public void afterPropertiesSet() {
        registration = A2APropagationHeaderRegistry.registerProvider(this);
    }

    @Override
    public void destroy() {
        if (registration != null) {
            registration.close();
        }
    }
}
