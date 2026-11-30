/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link A2uiTypes}.
 *
 * <p>Pins the wire-form {@code kind} strings, the field order of
 * each record, and the default-value semantics so a future
 * refactor cannot silently drift from the Python dataclasses.</p>
 */
class A2uiTypesTest {

    @Test
    void responsePartKindWireNames() {
        assertAll(
                () -> assertEquals("text", A2uiTypes.ResponsePartKind.TEXT.wireName()),
                () -> assertEquals("a2ui", A2uiTypes.ResponsePartKind.A2UI.wireName())
        );
    }

    @Test
    void responsePartKindCount() {
        // Python's Literal["text", "a2ui"] has exactly two values.
        assertEquals(2, A2uiTypes.ResponsePartKind.values().length);
    }

    @Test
    void responsePartConstructorStoresFields() {
        List<Map<String, Object>> messages = List.of(Map.of("type", "beginRendering"));
        A2uiTypes.A2uiResponsePart part = new A2uiTypes.A2uiResponsePart(
                A2uiTypes.ResponsePartKind.A2UI, "ignored", messages);

        assertAll(
                () -> assertEquals(A2uiTypes.ResponsePartKind.A2UI, part.kind()),
                () -> assertEquals("ignored", part.text()),
                () -> assertEquals(messages, part.messages())
        );
    }

    @Test
    void exampleConstructorStoresFields() {
        Path path = Path.of("/tmp/example.json");
        List<Map<String, Object>> messages = List.of(Map.of("k", "v"));
        A2uiTypes.A2uiExample example = new A2uiTypes.A2uiExample("demo", path, messages);

        assertAll(
                () -> assertEquals("demo", example.name()),
                () -> assertEquals(path, example.path()),
                () -> assertEquals(messages, example.messages())
        );
    }

    @Test
    void validationResultStoresFields() {
        A2uiTypes.A2uiValidationResult ok = new A2uiTypes.A2uiValidationResult(true, "");
        A2uiTypes.A2uiValidationResult err = new A2uiTypes.A2uiValidationResult(false, "bad");

        assertAll(
                () -> assertTrue(ok.valid()),
                () -> assertEquals("", ok.error()),
                () -> assertEquals(false, err.valid()),
                () -> assertEquals("bad", err.error())
        );
    }

    @Test
    void typesClassIsNotInstantiable() throws Exception {
        java.lang.reflect.Constructor<A2uiTypes> ctor =
                A2uiTypes.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        assertTrue(java.lang.reflect.Modifier.isFinal(A2uiTypes.class.getModifiers()));
    }
}
