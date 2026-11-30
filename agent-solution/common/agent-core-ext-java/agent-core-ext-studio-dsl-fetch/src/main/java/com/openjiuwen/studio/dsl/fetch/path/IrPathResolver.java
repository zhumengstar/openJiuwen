/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.path;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * Resolves export-row OBS {@code ir_path} from {@code metadata} / {@code release_version}.
 *
 * <p>FEAT-031 §4: boolean {@code release} (default {@code false}) selects exactly one field —
 * no cross-fallback.
 *
 * <ul>
 *   <li>{@code release=false} → only {@code metadata.ir_path}
 *   <li>{@code release=true} → only {@code release_version.ir_path}
 * </ul>
 *
 * <p>Missing/blank selected field returns empty {@link Optional}; caller maps to a diagnosable
 * fetch failure.
 *
 * @since 0.1.1
 */
public final class IrPathResolver {
    /**
     * Creates a new IrPathResolver instance.
     */
    private IrPathResolver() {
        throw new AssertionError("no IrPathResolver instances");
    }

    /**
     * resolve.
     *
     * @param metadata JsonNode value
     * @param releaseVersion JsonNode value
     * @param release boolean value
     * @return {@code Optional<String>} result
     */
    public static Optional<String> resolve(JsonNode metadata, JsonNode releaseVersion, boolean release) {
        if (release) {
            return pathFrom(releaseVersion);
        }
        return pathFrom(metadata);
    }

    /**
     * path from.
     *
     * @param container JsonNode value
     * @return Optional<String> result
     */
    private static Optional<String> pathFrom(JsonNode container) {
        if (container == null || !container.isObject()) {
            return Optional.empty();
        }
        JsonNode ir = container.get("ir_path");
        if (ir == null || ir.isNull()) {
            return Optional.empty();
        }
        String v = ir.asText(null);
        if (v == null) {
            return Optional.empty();
        }
        String trimmed = v.trim();
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }
}
