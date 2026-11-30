/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import java.util.Optional;

/**
 * Memory system type definitions.
 *
 * <p>Corresponds to Python {@code memory/types.py}.
 */
public final class MemoryTypes {

    private MemoryTypes() {
    }

    public static final String MEMORY_SOURCE_MEMORY = "memory";
    public static final String MEMORY_SOURCE_SESSIONS = "sessions";

    /** Result from memory search. */
    public record MemorySearchResult(
            String id,
            String path,
            String source,
            int startLine,
            int endLine,
            String snippet,
            double score,
            String citation) {

        public MemorySearchResult {
            if (citation != null && citation.isEmpty()) {
                citation = null;
            }
        }
    }

    /** Status of embedding provider. */
    public record MemoryProviderStatus(
            boolean available,
            String provider,
            String model,
            String error) {
    }

    /** Progress update during memory sync. */
    public record MemorySyncProgressUpdate(
            String phase,
            int current,
            int total,
            String message) {
    }

    /** Entry representing a file (memory or session). */
    public record FileEntry(
            String path,
            String absPath,
            String hash,
            long mtimeMs,
            long size) {
    }

    /** A chunk of memory content. */
    public record MemoryChunk(
            String text,
            int startLine,
            int endLine) {
    }

    /** Status of FTS5 full-text search. */
    public record FtsStatus(
            boolean enabled,
            boolean available,
            String error) {
    }

    /** Status of vector search. */
    public record VectorStatus(
            boolean enabled,
            boolean available,
            String error,
            Integer dims) {
    }
}
