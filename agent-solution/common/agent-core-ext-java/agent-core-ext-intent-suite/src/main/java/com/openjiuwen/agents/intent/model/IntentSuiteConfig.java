/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Static configuration for an IntentSuite.
 *
 * @param matchThreshold minimum accepted reranker score
 * @param ambiguityMargin minimum top-two score gap for an unambiguous reranker match
 * @param prompt model-visible intent prompt configuration
 * @param maxCandidates maximum accepted candidate count, at least two
 * @param disambiguationStrategy who selects among multiple candidates
 * @param extensionOptions immutable options for custom SPI implementations
 *
 * @since 0.1.0
 */
public record IntentSuiteConfig(double matchThreshold, double ambiguityMargin, IntentPromptConfig prompt,
        Map<String, Object> extensionOptions, int maxCandidates, DisambiguationStrategy disambiguationStrategy) {
    /** Choice owner for ambiguous matches. */
    public enum DisambiguationStrategy {
        /** Wait for a user choice through the interrupted tool call. */
        USER,
        /** Let the current Agent Loop choose, then ask the user if it cannot select. */
        MODEL
    }

    private static final double DEFAULT_MATCH_THRESHOLD = 0.65D;

    /**
     * Creates an immutable validated config.
     */
    public IntentSuiteConfig {
        if (!Double.isFinite(matchThreshold) || matchThreshold < 0.0D || matchThreshold > 1.0D) {
            throw new IllegalArgumentException("matchThreshold must be finite and within [0, 1]");
        }
        if (maxCandidates < 2) {
            throw new IllegalArgumentException("maxCandidates must be at least 2");
        }
        if (!Double.isFinite(ambiguityMargin) || ambiguityMargin < 0.0D || ambiguityMargin > 1.0D) {
            throw new IllegalArgumentException("ambiguityMargin must be finite and within [0, 1]");
        }
        Objects.requireNonNull(disambiguationStrategy, "disambiguationStrategy");
        prompt = Objects.requireNonNull(prompt, "prompt");
        extensionOptions = Map
                .copyOf(new LinkedHashMap<>(Objects.requireNonNull(extensionOptions, "extensionOptions")));
    }

    /**
     * Creates a configuration using MODEL selection and a five-candidate limit.
     *
     * @param matchThreshold minimum accepted reranker score
     * @param prompt model-visible prompt configuration
     * @param extensionOptions custom SPI options
     */
    public IntentSuiteConfig(double matchThreshold, IntentPromptConfig prompt, Map<String, Object> extensionOptions) {
        this(matchThreshold, 0.05D, prompt, extensionOptions, 5, DisambiguationStrategy.MODEL);
    }

    /**
     * Creates a configuration using the default reranker ambiguity margin.
     *
     * @param matchThreshold minimum accepted reranker score
     * @param prompt model-visible prompt configuration
     * @param extensionOptions custom SPI options
     * @param maxCandidates maximum accepted candidate count
     * @param disambiguationStrategy candidate selection policy
     */
    public IntentSuiteConfig(double matchThreshold, IntentPromptConfig prompt, Map<String, Object> extensionOptions,
            int maxCandidates, DisambiguationStrategy disambiguationStrategy) {
        this(matchThreshold, 0.05D, prompt, extensionOptions, maxCandidates, disambiguationStrategy);
    }

    /**
     * Returns the default static configuration.
     *
     * @return default suite configuration
     */
    public static IntentSuiteConfig defaults() {
        return builder().build();
    }

    /**
     * Creates a configuration builder.
     *
     * @return new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for IntentSuiteConfig.
     */
    public static final class Builder {
        private int maxCandidates = 5;
        private DisambiguationStrategy disambiguationStrategy = DisambiguationStrategy.MODEL;
        private double ambiguityMargin = 0.05D;
        private double matchThreshold = DEFAULT_MATCH_THRESHOLD;
        private IntentPromptConfig prompt = IntentPromptConfig.defaults();
        private Map<String, Object> extensionOptions = Map.of();

        /**
         * Sets the maximum accepted list size. Oversized results fail without truncation.
         *
         * @param value limit, at least two
         * @return this builder
         */
        public Builder maxCandidates(int value) {
            maxCandidates = value;
            return this;
        }

        /**
         * Selects who resolves an ambiguous match.
         *
         * @param value USER or MODEL
         * @return this builder
         */
        public Builder disambiguationStrategy(DisambiguationStrategy value) {
            disambiguationStrategy = value;
            return this;
        }

        /**
         * Sets the match threshold.
         *
         * @param value threshold
         * @return this builder
         */
        public Builder matchThreshold(double value) {
            matchThreshold = value;
            return this;
        }

        /**
         * Sets the default reranker's minimum unambiguous top-two score gap.
         *
         * @param value finite margin within [0, 1]
         * @return this builder
         */
        public Builder ambiguityMargin(double value) {
            ambiguityMargin = value;
            return this;
        }

        /**
         * Sets the prompt configuration.
         *
         * @param value prompt configuration
         * @return this builder
         */
        public Builder prompt(IntentPromptConfig value) {
            prompt = value;
            return this;
        }

        /**
         * Sets custom SPI options.
         *
         * @param value extension options
         * @return this builder
         */
        public Builder extensionOptions(Map<String, Object> value) {
            extensionOptions = value;
            return this;
        }

        /**
         * Builds a validated configuration.
         *
         * @return suite configuration
         */
        public IntentSuiteConfig build() {
            return new IntentSuiteConfig(matchThreshold, ambiguityMargin, prompt, extensionOptions, maxCandidates,
                    disambiguationStrategy);
        }
    }
}
