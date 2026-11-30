/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.registration;

import com.openjiuwen.service.app.directregistry.config.RegistryProperties;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Unified API registration-face client: A1 instance registration (upsert),
 * A2 heartbeat keep-alive, and A3 instance deregistration over plain HTTP
 * (FEAT-048 L2 §2.1/§2.2, zero SDK). Every call carries the
 * {@code X-Tenant-ID} header and the resolved Bearer token (the configured
 * {@code registry.token} is ciphertext, FEAT-062 L2 §6.1, resolved by the
 * assembly layer through the {@code CredentialDecryptor} SPI).
 *
 * <p>Failures are translated into {@link UnifiedRegistryApiException}; the
 * 404 heartbeat answer is the dedicated re-registration signal expressed as
 * {@link InstanceGoneException}.</p>
 *
 * @since 0.1.4
 */
public class UnifiedRegistryRegistrationClient {
    private static final Logger log = LoggerFactory.getLogger(UnifiedRegistryRegistrationClient.class);

    private static final Pattern TRAILING_SLASH = Pattern.compile("/$");

    private static final String AGENTS_PATH = "/v2/agents";

    private static final int CONNECT_TIMEOUT_SECONDS = 3;

    private static final int REQUEST_TIMEOUT_SECONDS = 5;

    private final RegistryProperties properties;

    private final String authorizationToken;

    private final String baseUrl;

    private final RestClient restClient;

    /**
     * Constructs the registration client with bounded HTTP timeouts.
     *
     * @param properties the registry access configuration
     * @param authorizationToken the resolved plaintext access token; the
     *        configured {@code registry.token} is ciphertext (FEAT-062 L2
     *        §6.1) and is resolved by the assembly layer through the
     *        {@code CredentialDecryptor} SPI, never re-entering the
     *        configuration object
     */
    public UnifiedRegistryRegistrationClient(RegistryProperties properties, String authorizationToken) {
        this.properties = properties;
        this.authorizationToken = requiredToken(authorizationToken);
        this.baseUrl = TRAILING_SLASH.matcher(requiredBaseUrl(properties.getBaseUrl())).replaceAll("");
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_SECONDS * 1000);
        factory.setReadTimeout(REQUEST_TIMEOUT_SECONDS * 1000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * Registers (or idempotently refreshes) one instance via A1.
     *
     * @param agentId the local agent identifier
     * @param command the registration command body
     * @return the registration response carrying the derived instanceId and heartbeat policy
     * @throws UnifiedRegistryApiException on any HTTP, protocol, or network failure
     */
    public RegistrationResponse register(String agentId, RegistrationCommand command) {
        String url = instancesUrl(agentId);
        try {
            String body = restClient.post().uri(url).headers(this::applyHeaders)
                    .contentType(MediaType.APPLICATION_JSON).body(toJson(command))
                    .retrieve().body(String.class);
            return parse(url, body, RegistrationResponse.class);
        } catch (HttpStatusCodeException e) {
            throw translate(url, e);
        } catch (RestClientException e) {
            throw new UnifiedRegistryApiException(url, "Failed to reach the unified registry: " + e.getMessage(), e);
        }
    }

    /**
     * Sends one A2 heartbeat for a registered instance.
     *
     * @param agentId the registered agent identifier
     * @param instanceId the registered instance identifier
     * @return the heartbeat response carrying the possibly adjusted policy
     * @throws InstanceGoneException on 404 INSTANCE_NOT_FOUND (the re-registration signal)
     * @throws UnifiedRegistryApiException on any other failure
     */
    public HeartbeatResponse heartbeat(String agentId, String instanceId) {
        String url = heartbeatUrl(agentId, instanceId);
        try {
            String body = restClient.put().uri(url).headers(this::applyHeaders)
                    .retrieve().body(String.class);
            return parse(url, body == null ? "{}" : body, HeartbeatResponse.class);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 404) {
                throw new InstanceGoneException(url, "Instance '" + instanceId + "' of agent '" + agentId
                        + "' is gone server-side (404): " + e.getResponseBodyAsString());
            }
            throw translate(url, e);
        } catch (RestClientException e) {
            throw new UnifiedRegistryApiException(url, "Failed to reach the unified registry: " + e.getMessage(), e);
        }
    }

    /**
     * Deregisters one instance via A3 (idempotent, 204 expected). Shutdown is
     * best-effort: every failure is logged, none is propagated.
     *
     * @param agentId the registered agent identifier
     * @param instanceId the registered instance identifier
     */
    public void deregister(String agentId, String instanceId) {
        String url = instanceUrl(agentId, instanceId);
        try {
            restClient.delete().uri(url).headers(this::applyHeaders).retrieve().toBodilessEntity();
            log.info("Deregistered instance '{}' of agent '{}'", instanceId, agentId);
        } catch (HttpStatusCodeException e) {
            log.warn("Deregister of agent '{}' instance '{}' answered status {}, kept best-effort: {}", agentId,
                    instanceId, e.getStatusCode().value(), e.getMessage());
        } catch (RestClientException e) {
            log.warn("Deregister of agent '{}' instance '{}' failed, kept best-effort: {}", agentId, instanceId,
                    e.getMessage());
        }
    }

    private void applyHeaders(HttpHeaders headers) {
        headers.set("X-Tenant-ID", properties.getTenantId());
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + authorizationToken);
    }

    private static String requiredToken(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Unified registry access token must not be null or blank");
        }
        return value;
    }

    private static <T> T parse(String url, String body, Class<T> type) {
        try {
            return JsonUtil.fromJson(body, type);
        } catch (JsonProcessingException e) {
            throw new UnifiedRegistryApiException(url, "Unexpected response payload from unified registry: "
                    + e.getMessage(), e);
        }
    }

    private static String toJson(Object value) {
        try {
            return JsonUtil.toJson(value);
        } catch (JsonProcessingException e) {
            throw new UnifiedRegistryApiException("request-body",
                    "Failed to serialize the registration request: " + e.getMessage(), e);
        }
    }

    private RuntimeException translate(String url, HttpStatusCodeException e) {
        int status = e.getStatusCode().value();
        String detail = "Unified registry call to " + url + " answered " + status + ": "
                + e.getResponseBodyAsString();
        if (status == 410) {
            return new UnifiedRegistryApiException(url, detail
                    + "; the push registration path is disabled server-side (REGISTRATION_DISABLED)", e, status);
        }
        return new UnifiedRegistryApiException(url, detail, e, status);
    }

    private static String requiredBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Unified registry base URL must not be null or blank");
        }
        return value;
    }

    private String instancesUrl(String agentId) {
        return baseUrl + AGENTS_PATH + "/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/instances";
    }

    private String instanceUrl(String agentId, String instanceId) {
        return instancesUrl(agentId) + "/" + URLEncoder.encode(instanceId, StandardCharsets.UTF_8);
    }

    private String heartbeatUrl(String agentId, String instanceId) {
        return instanceUrl(agentId, instanceId) + "/heartbeat";
    }

    /**
     * A1 registration command body (FEAT-048 L2 §5.1 RegistrationCommand);
     * absent optional fields default server-side (serviceId=agentId,
     * weight=100, maxConcurrency=10).
     *
     * @param address routing-fact address injected by the deployment plane
     * @param port real listening port of the instance
     * @param endpointPath JSON-RPC endpoint path the instance serves
     * @param serviceId service grouping identifier, or null to default to the agentId
     * @param weight routing weight, or null to default server-side
     * @param maxConcurrency per-instance concurrency ceiling, or null to default server-side
     * @param region deployment region, or null when not applicable
     * @param frameworkType framework identifier, or null when not applicable
     * @param contractVersion contract version, or null when not applicable
     * @param capabilityVersion capability version, or null when not applicable
     * @param agentCardJson the registered agent card JSON (card name must equal the agentId)
     */
    public record RegistrationCommand(String address, int port, String endpointPath, String serviceId,
            Integer weight, Integer maxConcurrency, String region, String frameworkType, String contractVersion,
            String capabilityVersion, String agentCardJson) {

        /**
         * Builds the minimal direct-mode command: identity and routing facts
         * only, every optional field left to the server default.
         *
         * @param address routing-fact address injected by the deployment plane
         * @param port real listening port of the instance
         * @param endpointPath JSON-RPC endpoint path the instance serves
         * @param agentCardJson the registered agent card JSON
         * @return the minimal registration command
         */
        public static RegistrationCommand minimal(String address, int port, String endpointPath,
                String agentCardJson) {
            return new RegistrationCommand(address, port, endpointPath, null, null, null, null, null, null, null,
                    agentCardJson);
        }
    }

    /**
     * Heartbeat parameters issued by the server on A1/A2 answers.
     *
     * @param intervalSeconds desired seconds between heartbeats
     * @param ttlSeconds server-side removal window in seconds
     */
    public record HeartbeatPolicy(int intervalSeconds, int ttlSeconds) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * A1 response body.
     *
     * @param agentId the registered agent identifier
     * @param serviceId the service grouping identifier
     * @param instanceId the derived stable instance identifier
     * @param heartbeat the heartbeat parameters to obey
     * @param registeredAt the server-side registration timestamp
     */
    public record RegistrationResponse(String agentId, String serviceId, String instanceId,
            HeartbeatPolicy heartbeat, String registeredAt) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * A2 response body.
     *
     * @param instanceId the acknowledged instance identifier
     * @param heartbeat the possibly adjusted heartbeat parameters
     * @param serverTime the server-side answer timestamp
     */
    public record HeartbeatResponse(String instanceId, HeartbeatPolicy heartbeat, String serverTime) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * Unified API failure carrying the target URL, the HTTP status (zero for
     * network and protocol failures), and the server error detail.
     */
    public static class UnifiedRegistryApiException extends RuntimeException {
        private final String url;

        private final int status;

        private UnifiedRegistryApiException(String url, String message, Throwable cause) {
            super(message, cause);
            this.url = url;
            this.status = 0;
        }

        private UnifiedRegistryApiException(String url, String message, Throwable cause, int status) {
            super(message, cause);
            this.url = url;
            this.status = status;
        }

        /**
         * Returns the target URL of the failed call.
         *
         * @return the failed URL
         */
        public String url() {
            return url;
        }

        /**
         * Returns the HTTP status of the failure, zero for network failures.
         *
         * @return the HTTP status, or zero when the call never got an answer
         */
        public int status() {
            return status;
        }
    }

    /**
     * 404 INSTANCE_NOT_FOUND heartbeat answer: the re-registration signal.
     */
    public static class InstanceGoneException extends UnifiedRegistryApiException {
        private InstanceGoneException(String url, String message) {
            super(url, message, null, 404);
        }
    }
}
