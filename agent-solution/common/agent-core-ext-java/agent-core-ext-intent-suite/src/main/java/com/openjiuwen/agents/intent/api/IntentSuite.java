/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.api;

import com.openjiuwen.agents.intent.exception.IntentInitializationException;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentCatalogSnapshot;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.spi.IntentInitializer;
import com.openjiuwen.agents.intent.spi.IntentMatcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Public entry point for intent catalog replacement and single-intent resolution.
 *
 * @since 0.1.0
 */
public final class IntentSuite {
    /** Tool kwargs key carrying the active session identifier for diagnostics. */
    public static final String SESSION_ID_KWARG = "sessionId";

    private static final Logger log = LoggerFactory.getLogger(IntentSuite.class);

    private final IntentSuiteConfig config;
    private final IntentInitializer initializer;
    private final IntentMatcher matcher;
    private final AtomicReference<IntentCatalogSnapshot> current;
    private final ReentrantLock updateLock = new ReentrantLock();

    private IntentSuite(IntentSuiteConfig config, IntentInitializer initializer, IntentMatcher matcher,
            InitializedIntents initialIntents) {
        this.config = config;
        this.initializer = initializer;
        this.matcher = matcher;
        current = new AtomicReference<>(new IntentCatalogSnapshot(0L, initialIntents));
    }

    /**
     * Creates a strict suite builder.
     *
     * @param config static suite configuration
     * @return suite builder
     */
    public static Builder builder(IntentSuiteConfig config) {
        return new Builder(config);
    }

    /**
     * Returns the static suite configuration.
     *
     * @return suite configuration
     */
    public IntentSuiteConfig config() {
        return config;
    }

    /**
     * Creates an independent empty catalog using this suite's configuration,
     * initializer and matcher. Subsequent catalog replacements do not affect this suite.
     *
     * @return suite with independent catalog state and the same matching behavior
     */
    public IntentSuite fork() {
        return builder(config).initializer(initializer).matcher(matcher).build();
    }

    /**
     * Resolves one intent and executes its bound result function.
     *
     * @param inputs intent Tool inputs
     * @param kwargs Tool execution kwargs
     * @return decision
     */
    public IntentDecision resolve(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return new IntentResolutionKernel().resolve(config, current.get(), matcher, inputs, kwargs);
    }

    /**
     * Replaces the complete dynamic catalog atomically.
     *
     * @param catalog complete catalog input
     * @return new suite catalog version
     */
    public long replaceCatalog(IntentCatalogInput catalog) {
        Objects.requireNonNull(catalog, "catalog");
        updateLock.lock();
        try {
            InitializedIntents initialized = initializer.initialize(config, catalog);
            validateInitialized(initialized, false);
            long nextVersion = current.get().version() + 1L;
            current.set(new IntentCatalogSnapshot(nextVersion, initialized));
            log.info("Intent catalog replaced version={} matchableIntents={} fallback={}", nextVersion,
                    initialized.matchableIntents().size(), initialized.fallback() != null);
            return nextVersion;
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Returns the current immutable catalog snapshot.
     *
     * @return catalog snapshot
     */
    public IntentCatalogSnapshot snapshot() {
        return current.get();
    }

    private static void validateInitialized(InitializedIntents initialized, boolean initialCatalog) {
        if (initialized == null) {
            throw new IntentInitializationException("initializer returned null");
        }
        if (initialCatalog && (!initialized.matchableIntents().isEmpty() || initialized.fallback() != null)) {
            throw new IntentInitializationException("initial catalog must be empty");
        }
        Set<String> ids = new HashSet<>();
        for (IntentDefinition intent : initialized.matchableIntents()) {
            validateIntent(intent, true, ids);
        }
        if (initialized.fallback() != null) {
            validateIntent(initialized.fallback(), false, ids);
        }
    }

    private static void validateIntent(IntentDefinition intent, boolean matchable, Set<String> ids) {
        if (intent == null || intent.id() == null || intent.id().isBlank()) {
            throw new IntentInitializationException("intent id must not be blank");
        }
        if (!ids.add(intent.id())) {
            throw new IntentInitializationException("duplicate intent id: " + intent.id());
        }
        if (matchable && (intent.description() == null || intent.description().isBlank())) {
            throw new IntentInitializationException("matchable intent description must not be blank: " + intent.id());
        }
        if (intent.resultFunction() == null || intent.resultArguments() == null) {
            throw new IntentInitializationException("intent result binding is incomplete: " + intent.id());
        }
    }

    /**
     * Strict builder requiring explicit initializer and matcher instances.
     */
    public static final class Builder {
        private final IntentSuiteConfig config;

        private IntentInitializer initializer;
        private IntentMatcher matcher;

        private Builder(IntentSuiteConfig config) {
            this.config = Objects.requireNonNull(config, "config");
        }

        /**
         * Sets the initializer.
         *
         * @param value initializer
         * @return this builder
         */
        public Builder initializer(IntentInitializer value) {
            initializer = value;
            return this;
        }

        /**
         * Sets the matcher.
         *
         * @param value matcher
         * @return this builder
         */
        public Builder matcher(IntentMatcher value) {
            matcher = value;
            return this;
        }

        /**
         * Builds a suite with an initialized version-zero empty catalog.
         *
         * @return suite
         */
        public IntentSuite build() {
            IntentInitializer requiredInitializer = Objects.requireNonNull(initializer, "initializer");
            IntentMatcher requiredMatcher = Objects.requireNonNull(matcher, "matcher");
            InitializedIntents initial = requiredInitializer.initialize(config, IntentCatalogInput.empty());
            validateInitialized(initial, true);
            log.info("Intent suite initialized with empty catalog matchThreshold={}", config.matchThreshold());
            return new IntentSuite(config, requiredInitializer, requiredMatcher, initial);
        }
    }
}
