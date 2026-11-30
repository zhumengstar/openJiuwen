/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

/**
 * Re-export facade for the memory system, translating {@code memory/__init__.py}.
 *
 * <p>Python's package {@code __init__} re-exports names from submodules so
 * callers do {@code from jiuwenswarm.agents.harness.common.memory import X}.
 * In Java the same effect is achieved by importing the concrete classes
 * directly, so this class only documents the public surface. Callers should
 * import from the concrete classes:
 *
 * <ul>
 *   <li>{@link MemoryTypes} — data records
 *   <li>{@link MemoryConfig} — config / settings / embed config
 *   <li>{@link EmbeddingProvider} — embedding provider factory
 *   <li>{@link MemoryInternals} — internal helpers
 *   <li>{@link MemoryForbidden} — forbidden-content filters
 *   <li>{@link ExternalMemoryConfig} — external memory engine config
 *   <li>{@link ExternalMemoryBuilder} — builds the external memory rail
 *   <li>{@link com.openjiuwen.swarm.agents.harness.common.memory.dreaming.Dreaming} — dreaming pipeline
 * </ul>
 *
 * <p><b>Not translated</b> (Risk 2 decision): {@code manager.py}
 * ({@code MemoryIndexManager} / {@code get_memory_manager} /
 * {@code clear_memory_manager_cache}). SQLite + vector + FTS5 are not ported to
 * Java in this phase.
 *
 * @since 0.2.5
 */
public final class Memory {

    private Memory() {
    }
}
