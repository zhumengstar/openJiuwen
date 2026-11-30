/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.Json;

/**
 * Verifies {@link IdentityOrigin} wire serialization matches Python's
 * {@code str, Enum} semantics: the wire form is the lowercase {@code value}
 * (e.g. {@code "user"}), not the enum {@code name()} (e.g. {@code "USER"}).
 *
 * <p>This is a regression test for the Jackson {@code @JsonValue} fix.
 *
 * @since 0.2.0
 */
class IdentityOriginTest {

    @Test
    void valueReturnsLowercaseWireForm() {
        assertEquals("system", IdentityOrigin.SYSTEM.value());
        assertEquals("user", IdentityOrigin.USER.value());
        assertEquals("agent", IdentityOrigin.AGENT.value());
        assertEquals("service", IdentityOrigin.SERVICE.value());
    }

    @Test
    void jsonSerialize_emitsLowercaseValueNotName() {
        // A scalar enum with @JsonValue serializes to its value string.
        String json = Json.stringify(IdentityOrigin.AGENT);
        assertEquals("\"agent\"", json);
    }

    @Test
    void envelopeToDict_serializesIdentityOriginAsLowercaseValue() {
        E2AEnvelope env = new E2AEnvelope();
        env.setRequestId("r-1");
        env.setIdentityOrigin(IdentityOrigin.AGENT);
        env.ensureTimestamp();

        Map<String, Object> dict = env.toDict();
        assertEquals("agent", dict.get("identity_origin"),
                "identity_origin must serialize as the lowercase value, not the enum NAME");
    }

    @Test
    void envelopeRoundTrip_preservesIdentityOriginValue() {
        E2AEnvelope env = new E2AEnvelope();
        env.setRequestId("r-2");
        env.setIdentityOrigin(IdentityOrigin.SERVICE);
        env.ensureTimestamp();

        Map<String, Object> dict = env.toDict();
        E2AEnvelope rebuilt = E2AEnvelope.fromDict(dict);
        assertEquals(IdentityOrigin.SERVICE, rebuilt.getIdentityOrigin());
    }

    @Test
    void fromRaw_acceptsValueString() {
        assertEquals(IdentityOrigin.SYSTEM, IdentityOrigin.fromRaw("system"));
        assertEquals(IdentityOrigin.USER, IdentityOrigin.fromRaw("user"));
        assertEquals(IdentityOrigin.AGENT, IdentityOrigin.fromRaw("agent"));
        assertEquals(IdentityOrigin.SERVICE, IdentityOrigin.fromRaw("service"));
    }

    @Test
    void fromRaw_unknownFallsBackToUser() {
        assertEquals(IdentityOrigin.USER, IdentityOrigin.fromRaw("unknown"));
        assertEquals(IdentityOrigin.USER, IdentityOrigin.fromRaw(null));
        assertEquals(IdentityOrigin.USER, IdentityOrigin.fromRaw(""));
        assertEquals(IdentityOrigin.USER, IdentityOrigin.fromRaw("  "));
    }

    @Test
    void fromRaw_withExplicitFallback() {
        assertEquals(IdentityOrigin.AGENT, IdentityOrigin.fromRaw("nope", IdentityOrigin.AGENT));
        assertEquals(IdentityOrigin.SYSTEM, IdentityOrigin.fromRaw("system", IdentityOrigin.AGENT));
    }

    @Test
    void jacksonDeserialize_acceptsValueStringViaForValue() {
        // Build a raw map with the lowercase value and round-trip through the envelope.
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("protocol_version", "1.0");
        raw.put("request_id", "r-3");
        raw.put("identity_origin", "agent");
        raw.put("timestamp", E2AModels.utcNowIso());

        E2AEnvelope env = E2AEnvelope.fromDict(raw);
        assertEquals(IdentityOrigin.AGENT, env.getIdentityOrigin());
    }
}
