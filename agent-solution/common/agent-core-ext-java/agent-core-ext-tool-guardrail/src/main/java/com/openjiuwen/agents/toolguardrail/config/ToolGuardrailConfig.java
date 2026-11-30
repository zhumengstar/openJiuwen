/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything this module reads out of a host's configuration, as a typed object.
 *
 * <p>This class is the configuration contract. A host fills in field names and gets a compile
 * error when it gets one wrong, instead of the silent no-op a free-form map produces. The engine's
 * own wire shape — snake_case keys, path lists, the fixed {@code schema} and {@code permission_mode}
 * fields — never appears here: translating to it is this module's job, done once, rather than
 * something every host re-derives (see {@link EngineConfigTranslator}).</p>
 *
 * <p>Layering and strictness are not here either. A host may assemble this object from any number
 * of configuration layers; by the time it arrives there is one configuration, and this module does
 * not know or check how it was composed.</p>
 *
 * @since 0.1.2
 */
public final class ToolGuardrailConfig {
    private final boolean enabled;

    private final List<String> allowedTools;

    private final String defaults;

    private final Map<String, String> tools;

    private final List<RuleConfig> rules;

    private final List<FileGuardConfig> fileGuard;

    private ToolGuardrailConfig(Builder builder) {
        this.enabled = builder.enabled;
        this.allowedTools = List.copyOf(builder.allowedTools);
        this.defaults = builder.defaults;
        this.tools = Map.copyOf(builder.tools);
        this.rules = List.copyOf(builder.rules);
        this.fileGuard = List.copyOf(builder.fileGuard);
    }

    /**
     * Starts building a configuration.
     *
     * @return a builder
     * @since 0.1.2
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reports whether the host declared the guardrail active.
     *
     * @return true when active
     * @since 0.1.2
     */
    public boolean enabled() {
        return enabled;
    }

    /**
     * Returns the tools this agent may call at all.
     *
     * @return allowed tool names; empty means no whitelist constraint
     * @since 0.1.2
     */
    public List<String> allowedTools() {
        return allowedTools;
    }

    /**
     * Returns the decision for tools that match no rule and carry no per-tool entry.
     *
     * @return decision, null when unset (the engine falls back to ask)
     * @since 0.1.2
     */
    public String defaults() {
        return defaults;
    }

    /**
     * Returns the per-tool baseline decisions.
     *
     * @return tool name to decision
     * @since 0.1.2
     */
    public Map<String, String> tools() {
        return tools;
    }

    /**
     * Returns the command-level rules, in declaration order.
     *
     * @return rules
     * @since 0.1.2
     */
    public List<RuleConfig> rules() {
        return rules;
    }

    /**
     * Returns the guarded path prefixes.
     *
     * @return file guard entries, in declaration order
     * @since 0.1.2
     */
    public List<FileGuardConfig> fileGuard() {
        return fileGuard;
    }

    /** Builder for {@link ToolGuardrailConfig}. */
    public static final class Builder {
        private boolean enabled;

        private List<String> allowedTools = List.of();

        private String defaults;

        private Map<String, String> tools = Map.of();

        private List<RuleConfig> rules = List.of();

        private List<FileGuardConfig> fileGuard = List.of();

        private Builder() {
        }

        /**
         * Declares the guardrail active. Installation refuses a configuration that does not.
         *
         * @param value true to activate
         * @return this builder
         * @since 0.1.2
         */
        public Builder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        /**
         * Sets the tools this agent may call.
         *
         * @param value tool names; null or empty means no whitelist constraint
         * @return this builder
         * @since 0.1.2
         */
        public Builder allowedTools(List<String> value) {
            this.allowedTools = value == null ? List.of() : List.copyOf(value);
            return this;
        }

        /**
         * Sets the fallback decision.
         *
         * @param value allow, ask or deny; null leaves it to the engine
         * @return this builder
         * @throws IllegalArgumentException when the value is not one of the three
         * @since 0.1.2
         */
        public Builder defaults(String value) {
            this.defaults = value == null ? null : GuardrailLevels.require(value, "defaults");
            return this;
        }

        /**
         * Sets the per-tool baseline decisions.
         *
         * @param value tool name to decision; null clears
         * @return this builder
         * @throws IllegalArgumentException when any decision is not one of the three
         * @since 0.1.2
         */
        public Builder tools(Map<String, String> value) {
            if (value == null) {
                this.tools = Map.of();
                return this;
            }
            Map<String, String> normalized = new LinkedHashMap<>();
            value.forEach((tool, level) -> normalized.put(tool, GuardrailLevels.require(level, "tools." + tool)));
            this.tools = normalized;
            return this;
        }

        /**
         * Sets the command-level rules.
         *
         * @param value rules in evaluation order; null clears
         * @return this builder
         * @throws IllegalArgumentException when two rules share an id
         * @since 0.1.2
         */
        public Builder rules(List<RuleConfig> value) {
            if (value == null) {
                this.rules = List.of();
                return this;
            }
            Set<String> seen = new LinkedHashSet<>();
            List<RuleConfig> copy = new ArrayList<>(value.size());
            for (RuleConfig rule : value) {
                if (!seen.add(rule.id())) {
                    throw new IllegalArgumentException("rules[" + rule.id() + "]: duplicate rule id");
                }
                copy.add(rule);
            }
            this.rules = copy;
            return this;
        }

        /**
         * Sets the guarded path prefixes.
         *
         * @param value file guard entries; null clears
         * @return this builder
         * @since 0.1.2
         */
        public Builder fileGuard(List<FileGuardConfig> value) {
            this.fileGuard = value == null ? List.of() : List.copyOf(value);
            return this;
        }

        /**
         * Builds the configuration.
         *
         * @return immutable configuration
         * @since 0.1.2
         */
        public ToolGuardrailConfig build() {
            return new ToolGuardrailConfig(this);
        }
    }
}
