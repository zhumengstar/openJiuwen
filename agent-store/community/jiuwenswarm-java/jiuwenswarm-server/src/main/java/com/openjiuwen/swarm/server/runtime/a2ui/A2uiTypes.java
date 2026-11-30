/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Shared A2UI runtime data structures.
 *
 * <p>Mirrors the three frozen dataclasses at the top of Python's
 * {@code jiuwenswarm/server/runtime/a2ui/types.py}: a parsed response
 * segment, a loaded example, and a validation outcome. Each Java
 * record is immutable and exposes the same shape as the Python
 * counterpart so adapters can pass them across the boundary without
 * adapter-level conversions.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link A2uiResponsePart}, {@link A2uiExample},
 *       {@link A2uiValidationResult}: migrated.</li>
 *   <li>The rest of the A2UI module (protocol adapter, parser,
 *       text formatter, stream guard, validator): blocked — depends
 *       on the A2UI SDK packages that have not been ported to the
 *       Java runtime yet.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiTypes {

    private A2uiTypes() {
    }

    /** What kind of segment a parsed response contains. */
    public enum ResponsePartKind {
        /** Plain conversational text segment. */
        TEXT("text"),
        /** A2UI message block segment. */
        A2UI("a2ui");

        private final String wireName;

        ResponsePartKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /**
     * One parsed segment from a mixed text + A2UI assistant response.
     * Mirrors Python's {@code A2UIResponsePart} (kind / text / messages).
     */
    public record A2uiResponsePart(ResponsePartKind kind,
                                   String text,
                                   List<Map<String, Object>> messages) {
    }

    /**
     * Loaded A2UI example used to ground prompt instructions.
     * Mirrors Python's {@code A2UIExample} (name / path / messages).
     */
    public record A2uiExample(String name,
                              Path path,
                              List<Map<String, Object>> messages) {
    }

    /**
     * Validation outcome for model-emitted A2UI content.
     * Mirrors Python's {@code A2UIValidationResult} (valid / error).
     */
    public record A2uiValidationResult(boolean valid, String error) {
    }
}
