/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Shared JSON utilities for the {@code swarm.common} package.
 *
 * <p>Holds a single class-level {@link ObjectMapper} singleton (per the project's JSON convention: Jackson is the
 * only JSON library; mappers are {@code private static final}).
 *
 * @since 0.2.0
 */
public final class Json {

    /** The shared mapper instance. */
    public static final ObjectMapper MAPPER = new ObjectMapper();

    /** Reusable {@code Map<String,Object>} type reference. */
    public static final TypeReference<java.util.Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /** Reusable {@code List<Map<String,Object>>} type reference. */
    public static final TypeReference<java.util.List<java.util.Map<String, Object>>> LIST_TYPE = new TypeReference<>() {
    };

    private Json() {
    }

    /**
     * Serialize an object to a JSON string.
     *
     * @param value value
     * @return JSON string
     * @since 0.2.0
     */
    public static String stringify(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new SwarmException("JSON serialization failed", e);
        }
    }

    /**
     * Parse a JSON string into a {@link java.util.Map}.
     *
     * @param json json
     * @return parsed map (empty on null/blank input)
     * @since 0.2.0
     */
    public static java.util.Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return new java.util.LinkedHashMap<>();
        }
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new SwarmException("JSON parse failed: " + e.getMessage(), e);
        }
    }

    /**
     * Parse a JSON string into a {@link java.util.List} of maps.
     *
     * @param json json
     * @return parsed list (empty on null/blank input)
     * @since 0.2.5
     */
    public static java.util.List<java.util.Map<String, Object>> parseList(String json) {
        if (json == null || json.isBlank()) {
            return new java.util.ArrayList<>();
        }
        try {
            return MAPPER.readValue(json, LIST_TYPE);
        } catch (JsonProcessingException e) {
            throw new SwarmException("JSON parse failed: " + e.getMessage(), e);
        }
    }

    /**
     * Pretty-print an object to a JSON string.
     *
     * @param value value
     * @return indented JSON string
     * @since 0.2.5
     */
    public static String stringifyPretty(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new SwarmException("JSON serialization failed", e);
        }
    }
}
