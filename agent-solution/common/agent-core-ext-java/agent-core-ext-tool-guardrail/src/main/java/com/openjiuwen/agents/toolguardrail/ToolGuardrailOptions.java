/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver;

import java.util.Map;
import java.util.Objects;

/**
 * What a host supplies when installing the tool guardrail.
 *
 * <p>Everything here is host-specific by nature: where the permission policy came from, how the
 * confirmation prompt is worded, where audit records land. Everything that must be identical
 * across hosts — rail wiring, priorities, interrupt shape, resume semantics — is not here, because
 * the plugin owns it.</p>
 *
 * <p>Built through a builder so later additions never break existing call sites.</p>
 *
 * @since 0.1.1
 */
public final class ToolGuardrailOptions {
    private final ToolGuardrailConfig config;

    private final Map<String, Object> permissionsSnapshot;

    private final GuardrailAuditListener auditListener;

    private final RiskHintResolver riskHintResolver;

    private final boolean enrichAllowDecisions;

    private ToolGuardrailOptions(Builder builder) {
        this.config = builder.config;
        // Translated once, here: the rails and the engine read the engine-shaped view, and it is
        // built from an immutable configuration object, so it cannot drift while the agent runs.
        this.permissionsSnapshot = EngineConfigTranslator.toSnapshot(builder.config);
        this.auditListener = builder.auditListener == null ? GuardrailAuditListener.noop() : builder.auditListener;
        this.riskHintResolver = builder.riskHintResolver == null ? RiskHintResolver.defaults()
                : builder.riskHintResolver;
        this.enrichAllowDecisions = builder.enrichAllowDecisions;
    }

    /**
     * Starts building options around a guardrail configuration.
     *
     * @param config typed configuration; the engine shape is derived from it here
     * @return a builder
     * @since 0.1.2
     */
    public static Builder builder(ToolGuardrailConfig config) {
        return new Builder(config);
    }

    /**
     * Returns the configuration the host supplied.
     *
     * @return configuration, never null
     * @since 0.1.2
     */
    public ToolGuardrailConfig config() {
        return config;
    }

    /**
     * Returns the engine-shaped view of the configuration.
     *
     * @return snapshot, immutable
     * @since 0.1.1
     */
    public Map<String, Object> permissionsSnapshot() {
        return permissionsSnapshot;
    }

    /**
     * Returns the audit listener.
     *
     * @return listener, never null
     * @since 0.1.1
     */
    public GuardrailAuditListener auditListener() {
        return auditListener;
    }

    /**
     * Returns the risk-hint resolver.
     *
     * @return resolver, never null
     * @since 0.1.1
     */
    public RiskHintResolver riskHintResolver() {
        return riskHintResolver;
    }

    /**
     * Reports whether allowed decisions should be enriched with their matched rule.
     *
     * @return true when enrichment is on
     * @since 0.1.1
     */
    public boolean enrichAllowDecisions() {
        return enrichAllowDecisions;
    }

    /** Builder for {@link ToolGuardrailOptions}. */
    public static final class Builder {
        private final ToolGuardrailConfig config;

        private GuardrailAuditListener auditListener;

        private RiskHintResolver riskHintResolver;

        private boolean enrichAllowDecisions;

        private Builder(ToolGuardrailConfig config) {
            this.config = Objects.requireNonNull(config, "config");
        }

        /**
         * Sets where decision summaries go.
         *
         * <p>The listener is called synchronously, on the thread running the tool call. A host that
         * needs request identity on its records must read it before returning from the callback:
         * thread-local context is not visible from whatever thread it later delivers on.</p>
         *
         * @param value host listener; null keeps the no-op default
         * @return this builder
         * @since 0.1.1
         */
        public Builder auditListener(GuardrailAuditListener value) {
            this.auditListener = value;
            return this;
        }

        /**
         * Sets the confirmation wording source.
         *
         * @param value host resolver; null keeps the generic default
         * @return this builder
         * @since 0.1.1
         */
        public Builder riskHintResolver(RiskHintResolver value) {
            this.riskHintResolver = value;
            return this;
        }

        /**
         * Enables matched-rule enrichment for allowed calls.
         *
         * <p>Off by default: it re-runs the decision function on every allowed call, which is the
         * hot path, and it buys audit completeness only.</p>
         *
         * @param value true to enable
         * @return this builder
         * @since 0.1.1
         */
        public Builder enrichAllowDecisions(boolean value) {
            this.enrichAllowDecisions = value;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return immutable options
         * @since 0.1.1
         */
        public ToolGuardrailOptions build() {
            return new ToolGuardrailOptions(this);
        }
    }
}
