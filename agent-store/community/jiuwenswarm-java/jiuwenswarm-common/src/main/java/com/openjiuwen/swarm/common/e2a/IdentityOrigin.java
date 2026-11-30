/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Identity origin: who triggered the request to the Agent.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.IdentityOrigin(str, Enum)}.
 * The {@code value} field is used as the wire form (both serialization and
 * deserialization), matching Python's {@code str, Enum} semantics.
 *
 * @since 0.2.0
 */
public enum IdentityOrigin {
    SYSTEM("system"),
    USER("user"),
    AGENT("agent"),
    SERVICE("service");

    private final String value;

    IdentityOrigin(String value) {
        this.value = value;
    }

    /**
     * @return wire string value
     * @since 0.2.0
     */
    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Jackson single-arg deserialization constructor: accepts a name or value.
     * Unknown values fall back to {@link #USER}.
     *
     * @param raw raw string (wire value or enum name)
     * @return the resolved origin
     * @since 0.2.0
     */
    @JsonCreator
    public static IdentityOrigin forValue(String raw) {
        return fromRaw(raw, USER);
    }

    /**
     * Resolve from a raw wire string; unknown values map to {@link #USER}.
     *
     * @param raw raw string
     * @param defaultOrigin fallback (nullable → {@link #USER})
     * @return the resolved origin
     * @since 0.2.0
     */
    public static IdentityOrigin fromRaw(String raw, IdentityOrigin defaultOrigin) {
        IdentityOrigin fallback = defaultOrigin != null ? defaultOrigin : USER;
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        for (IdentityOrigin o : values()) {
            if (o.value.equals(raw)) {
                return o;
            }
        }
        return fallback;
    }

    /**
     * Convenience overload defaulting to {@link #USER}.
     *
     * @param raw raw string
     * @return the resolved origin
     * @since 0.2.0
     */
    public static IdentityOrigin fromRaw(String raw) {
        return fromRaw(raw, USER);
    }
}
