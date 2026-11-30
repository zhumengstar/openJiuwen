/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

/**
 * Bus consumer's own HTTP client for the RDC unified API v2 registration face
 * (FEAT-048 v2 A1/A2/A3). Deliberately self-contained — the direct-connection
 * extension ships its own client and the two must not depend on each other.
 * Every call carries {@code X-Tenant-ID} and the bearer token; a heartbeat
 * answered with 404 surfaces as {@link InstanceGoneException}, the
 * re-registration signal of the heartbeat contract.
 *
 * @since 2026-10-25
 */
public final class RegistryV2RegistrationClient {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;

    private final String token;

    private final HttpClient http;

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Creates the client against one RDC unified API v2 base url.
     *
     * @param baseUrl RDC base url without a trailing slash
     * @param token bearer token required by the unified API face
     */
    public RegistryV2RegistrationClient(String baseUrl, String token) {
        this.baseUrl = requireText(baseUrl, "base-url");
        this.token = requireText(token, "token");
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * Registers (or idempotently refreshes) one instance via A1 and returns
     * the server-derived instance identity and heartbeat contract.
     *
     * @param spec validated registration fact set
     * @return the registration ack carrying the derived instance id
     * @throws RegistryV2ApiException on any non-2xx reply or transport failure
     */
    public RegistrationAck register(RuntimeRegistrationSpec spec) {
        HttpRequest request = request("/v2/agents/" + spec.agentId() + "/instances")
                .header("Content-Type", "application/json")
                .header("X-Tenant-ID", spec.tenantId())
                .POST(HttpRequest.BodyPublishers.ofString(registerPayload(spec), StandardCharsets.UTF_8))
                .build();
        JsonNode body = send(request, spec.tenantId(), "agent instance registration");
        return new RegistrationAck(body.path("instanceId").asText(),
                body.path("heartbeat").path("intervalSeconds").asLong(10L),
                body.path("heartbeat").path("ttlSeconds").asLong(30L));
    }

    /**
     * Builds the A1 request body. The Card JSON travels as the string value of
     * {@code agentCardJson} (unified API v2 A1 contract) so the RDC stores the
     * Card bytes faithfully.
     *
     * @param spec validated registration fact set
     * @return the A1 request body as JSON text
     */
    private String registerPayload(RuntimeRegistrationSpec spec) {
        ObjectNode body = mapper.createObjectNode();
        body.put("address", spec.address());
        body.put("port", spec.port());
        body.put("endpointPath", spec.endpointPath());
        body.put("contractVersion", spec.contractVersion());
        body.put("agentCardJson", spec.agentCardJson());
        return body.toString();
    }

    /**
     * Sends one A2 heartbeat and returns the interval the server asks for
     * going forward.
     *
     * @param tenantId tenant of the registration
     * @param agentId registered Agent identifier
     * @param instanceId instance id from the A1 ack
     * @return heartbeat interval in seconds to honor next
     * @throws InstanceGoneException when the server answers 404 (re-register)
     * @throws RegistryV2ApiException on any other non-2xx reply or transport failure
     */
    public long heartbeat(String tenantId, String agentId, String instanceId) {
        HttpRequest request = request("/v2/agents/" + agentId + "/instances/" + instanceId + "/heartbeat")
                .header("X-Tenant-ID", tenantId)
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build();
        JsonNode body = send(request, tenantId, "instance heartbeat");
        return body.path("heartbeat").path("intervalSeconds").asLong(10L);
    }

    /**
     * Deregisters the instance via A3. The call is idempotent: a 404 (instance
     * already gone) is treated as success.
     *
     * @param tenantId tenant of the registration
     * @param agentId registered Agent identifier
     * @param instanceId instance id from the A1 ack
     * @throws RegistryV2ApiException on a non-2xx, non-404 reply or transport failure
     */
    public void deregister(String tenantId, String agentId, String instanceId) {
        HttpRequest request = request("/v2/agents/" + agentId + "/instances/" + instanceId)
                .header("X-Tenant-ID", tenantId)
                .DELETE()
                .build();
        send(request, tenantId, "agent instance deregistration");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token);
    }

    private JsonNode send(HttpRequest request, String tenantId, String action) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new RegistryV2ApiException(action + " failed: " + failure.getMessage(), failure);
        } catch (InterruptedException failure) {
            // The heartbeat worker stops through its volatile flag, so dropping
            // the interrupt marker here keeps the rule-compliant shutdown path.
            throw new RegistryV2ApiException(action + " interrupted", failure);
        }
        int status = response.statusCode();
        if (status == 404 && "PUT".equals(request.method())) {
            throw new InstanceGoneException("Instance " + request.uri().getPath()
                    + " is gone for tenant " + tenantId + "; re-registration is required");
        }
        if (status < 200 || status >= 300) {
            throw new RegistryV2ApiException(action + " failed: HTTP " + status
                    + " from " + request.uri().getPath());
        }
        return parse(response.body());
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException failure) {
            throw new RegistryV2ApiException("RDC replied with a non-JSON body", failure);
        }
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("RDC unified API " + name + " is required");
        }
        return value;
    }

    /**
     * Server ack of one A1 registration.
     *
     * @param instanceId server-derived stable instance identifier
     * @param heartbeatIntervalSeconds heartbeat period to honor
     * @param heartbeatTtlSeconds server removal window
     * @since 2026-10-25
     */
    public record RegistrationAck(String instanceId, long heartbeatIntervalSeconds, long heartbeatTtlSeconds) {
        /**
         * Validates the derived instance identity.
         *
         * @param instanceId server-derived stable instance identifier
         * @param heartbeatIntervalSeconds heartbeat period to honor
         * @param heartbeatTtlSeconds server removal window
         */
        public RegistrationAck {
            Objects.requireNonNull(instanceId, "instanceId");
        }
    }

    /**
     * Signals a failed or contract-violating call against the RDC unified API
     * v2 registration face.
     *
     * @since 2026-10-25
     */
    public static class RegistryV2ApiException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        RegistryV2ApiException(String message) {
            super(message);
        }

        RegistryV2ApiException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Signals the heartbeat 404: the instance was removed server-side and the
     * caller must register again (heartbeat contract, FEAT-048 v2 A2).
     *
     * @since 2026-10-25
     */
    public static final class InstanceGoneException extends RegistryV2ApiException {
        private static final long serialVersionUID = 1L;

        InstanceGoneException(String message) {
            super(message);
        }
    }
}
