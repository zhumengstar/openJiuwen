/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.core.env.Environment;

import java.util.Objects;

/**
 * Builds a registration fact set from deployment settings and the complete
 * runtime Card (FEAT-048 v2 A1); the RDC derives the instance identifier
 * server-side, so only routing facts and the Card travel here.
 *
 * @since 2026-09-20
 */
public final class RuntimeAgentRegistrationFactory {
    private static final String ACCESS_PREFIX = "openjiuwen.service.registry.";

    private static final String REGISTRATION_PREFIX = ACCESS_PREFIX + "registration.";

    private final Environment environment;

    private final ObjectMapper mapper;

    /**
     * Creates the factory without depending on any registry implementation.
     *
     * @param environment deployment properties
     * @param mapper JSON validator; the original Card JSON is preserved
     */
    public RuntimeAgentRegistrationFactory(Environment environment, ObjectMapper mapper) {
        this.environment = Objects.requireNonNull(environment);
        this.mapper = Objects.requireNonNull(mapper);
    }

    /**
     * Builds the default local-Card registration.
     *
     * @return validated registration fact set for this process
     */
    public RuntimeRegistrationSpec create() {
        if (!"local".equals(environment.getProperty(REGISTRATION_PREFIX + "card-source"))) {
            throw new IllegalStateException("Runtime registration requires "
                    + REGISTRATION_PREFIX + "card-source=local");
        }
        RuntimeRegistrationSpec spec = new RuntimeRegistrationSpec(
                required(ACCESS_PREFIX + "tenant-id"),
                required("openjiuwen.service.service-id"),
                required(REGISTRATION_PREFIX + "address"),
                Integer.parseInt(required(REGISTRATION_PREFIX + "port")),
                environment.getProperty(REGISTRATION_PREFIX + "endpoint-path", "/a2a"),
                required(REGISTRATION_PREFIX + "contract-version"),
                required(REGISTRATION_PREFIX + "card-json"));
        validate(spec);
        return spec;
    }

    /**
     * Validates registrations from either configuration or a host supplier.
     *
     * @param registration registration to publish
     */
    public void validate(RuntimeRegistrationSpec registration) {
        Objects.requireNonNull(registration, "agentRegistrationSupplier returned no registration");
        if (!required("openjiuwen.service.service-id").equals(registration.agentId())) {
            throw new IllegalStateException("Registration agentId must equal openjiuwen.service.service-id");
        }
        if (!required(ACCESS_PREFIX + "tenant-id").equals(registration.tenantId())) {
            throw new IllegalStateException("Registration tenant must equal openjiuwen.service.registry.tenant-id");
        }
        boolean busEnabled = environment.getProperty("openjiuwen.service.bus.consumer.enabled", Boolean.class, false);
        if (busEnabled && !required("agent-bus.tenant").equals(registration.tenantId())) {
            throw new IllegalStateException("Registration tenant must equal agent-bus.tenant");
        }
        String path = registration.endpointPath();
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            throw new IllegalStateException("Registration endpointPath must be an absolute HTTP path");
        }
        if (registration.address().contains("://") || registration.address().contains("/")) {
            throw new IllegalStateException("Registration address must be a host, not a URL");
        }
        if (registration.contractVersion() == null || registration.contractVersion().isBlank()) {
            throw new IllegalStateException("Registration contractVersion is required");
        }
        validateCard(registration.agentCardJson());
    }

    private void validateCard(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("A complete runtime Agent Card JSON is required");
        }
        try {
            JsonNode card = mapper.readTree(json);
            if (!card.isObject() || !nonBlankText(card, "name") || !nonBlankText(card, "version")) {
                throw new IllegalStateException("Runtime Agent Card must be an object with name and version");
            }
        } catch (JsonProcessingException failure) {
            // Do not include the Card body or Jackson's source excerpt in startup diagnostics.
            throw new IllegalStateException("Runtime Agent Card must contain valid JSON");
        }
    }

    private static boolean nonBlankText(JsonNode card, String field) {
        return card.path(field).isTextual() && !card.path(field).asText().isBlank();
    }

    private String required(String name) {
        String value = environment.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for runtime registration");
        }
        return value;
    }
}
