/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Runtime group configuration (L2 §4.9), mirroring Python
 * {@code multi_agent/agent_group/config.py:AgentGroupConfig}: {@code group_id}, {@code group_name},
 * {@code description}, {@code main_agent}, {@code agents}, {@code group_settings},
 * {@code max_agent_calls = 10}.
 *
 * <p>Named {@code AgentGroupConfig} deliberately — distinct from the deprecated
 * {@code agent-core-java} {@code core.multiagent.legacy.AgentGroupConfig} (different shape,
 * groupId/maxAgents only). Constructed by the caller via the Java API (D14); the IR→config
 * assembly is OUT of this slice. When {@code maxAgentCalls} is not set explicitly, the builder
 * falls back to the system property / environment variable
 * {@code STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS} (hosts binding the YAML key
 * {@code studio.dsl.multi-agent.max-agent-calls} should pass the value through the builder
 * explicitly, which takes precedence); a value that cannot be parsed or is {@code <= 0} falls
 * back to the default {@code 10} with a WARN log. An explicitly set {@code maxAgentCalls} must
 * be {@code >= 1}, otherwise {@link #builder()} {@code build()} fails with
 * {@link IllegalArgumentException}.</p>
 *
 * @since 0.1.1
 */
public final class AgentGroupConfig {
    private final String groupId;
    private final String groupName;
    private final String description;
    private final AgentConfig mainAgent;
    private final List<AgentConfig> agents;
    private final GroupSettings groupSettings;
    private final int maxAgentCalls;

    private AgentGroupConfig(Builder builder) {
        this.groupId = builder.groupId;
        this.groupName = builder.groupName;
        this.description = builder.description;
        this.mainAgent = builder.mainAgent;
        this.agents = builder.agents == null ? new ArrayList<>() : List.copyOf(builder.agents);
        this.groupSettings = builder.groupSettings == null ? GroupSettings.defaults() : builder.groupSettings;
        this.maxAgentCalls = builder.maxAgentCalls;
    }

    /**
     * builder.
     *
     * @return new builder
     * @since 0.1.1
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Python {@code group_id} parity.
     *
     * @return group id
     * @since 0.1.1
     */
    public String getGroupId() {
        return groupId;
    }

    /**
     * Python {@code group_name} parity.
     *
     * @return group name
     * @since 0.1.1
     */
    public String getGroupName() {
        return groupName;
    }

    /**
     * Python {@code description} parity.
     *
     * @return description
     * @since 0.1.1
     */
    public String getDescription() {
        return description;
    }

    /**
     * Python {@code main_agent} parity — the fallback agent of the selection priority (§3.5).
     *
     * @return main agent config
     * @since 0.1.1
     */
    public AgentConfig getMainAgent() {
        return mainAgent;
    }

    /**
     * Python {@code agents} parity — sub agent config list; the main agent is typically also
     * present in this list (the Python converter appends it last).
     *
     * @return sub agent configs
     * @since 0.1.1
     */
    public List<AgentConfig> getAgents() {
        return agents;
    }

    /**
     * Python {@code group_settings} parity.
     *
     * @return group settings
     * @since 0.1.1
     */
    public GroupSettings getGroupSettings() {
        return groupSettings;
    }

    /**
     * Python {@code max_agent_calls} parity (default 10); upper bound of the control loop plus
     * the trigger of cycle detection (§3.6). When the builder did not receive an explicit value,
     * the system property / environment variable {@code STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS}
     * is consulted first.
     *
     * @return call upper bound
     * @since 0.1.1
     */
    public int getMaxAgentCalls() {
        return maxAgentCalls;
    }

    /**
     * Builder for {@link AgentGroupConfig}.
     *
     * @since 0.1.1
     */
    public static final class Builder {
        private static final Logger LOG = Logger.getLogger(AgentGroupConfig.Builder.class.getName());
        private static final String MAX_AGENT_CALLS_KEY = "STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS";
        private static final int DEFAULT_MAX_AGENT_CALLS = 10;

        private String groupId;
        private String groupName;
        private String description;
        private AgentConfig mainAgent;
        private List<AgentConfig> agents;
        private GroupSettings groupSettings;
        private int maxAgentCalls = DEFAULT_MAX_AGENT_CALLS;
        private boolean maxAgentCallsExplicit;

        private Builder() {
        }

        /**
         * groupId.
         *
         * @param groupId group id
         * @return this builder
         * @since 0.1.1
         */
        public Builder groupId(String groupId) {
            this.groupId = groupId;
            return this;
        }

        /**
         * groupName.
         *
         * @param groupName group name
         * @return this builder
         * @since 0.1.1
         */
        public Builder groupName(String groupName) {
            this.groupName = groupName;
            return this;
        }

        /**
         * description.
         *
         * @param description description
         * @return this builder
         * @since 0.1.1
         */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * mainAgent.
         *
         * @param mainAgent main agent config
         * @return this builder
         * @since 0.1.1
         */
        public Builder mainAgent(AgentConfig mainAgent) {
            this.mainAgent = mainAgent;
            return this;
        }

        /**
         * agents.
         *
         * @param agents sub agent configs
         * @return this builder
         * @since 0.1.1
         */
        public Builder agents(List<AgentConfig> agents) {
            this.agents = agents;
            return this;
        }

        /**
         * groupSettings.
         *
         * @param groupSettings group settings
         * @return this builder
         * @since 0.1.1
         */
        public Builder groupSettings(GroupSettings groupSettings) {
            this.groupSettings = groupSettings;
            return this;
        }

        /**
         * maxAgentCalls — explicit call upper bound; takes precedence over the
         * {@code STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS} system property / environment variable.
         * The explicit value must be {@code >= 1} (validated by {@link #build()}).
         *
         * @param maxAgentCalls call upper bound
         * @return this builder
         * @since 0.1.1
         */
        public Builder maxAgentCalls(int maxAgentCalls) {
            this.maxAgentCalls = maxAgentCalls;
            this.maxAgentCallsExplicit = true;
            return this;
        }

        /**
         * build.
         *
         * @return immutable group config
         * @throws IllegalArgumentException when {@code groupId} or {@code mainAgent} is missing, or
         *                                  when an explicit {@code maxAgentCalls} is {@code < 1}
         * @since 0.1.1
         */
        public AgentGroupConfig build() {
            if (groupId == null || groupId.isBlank()) {
                throw new IllegalArgumentException("AgentGroupConfig.groupId must not be blank");
            }
            if (mainAgent == null) {
                throw new IllegalArgumentException("AgentGroupConfig.mainAgent must not be null");
            }
            if (maxAgentCallsExplicit && maxAgentCalls < 1) {
                throw new IllegalArgumentException(
                        "AgentGroupConfig.maxAgentCalls must be >= 1: " + maxAgentCalls);
            }
            if (!maxAgentCallsExplicit) {
                maxAgentCalls = resolveMaxAgentCalls();
            }
            return new AgentGroupConfig(this);
        }

        private static int resolveMaxAgentCalls() {
            Optional<String> valueOpt = readConfig(MAX_AGENT_CALLS_KEY);
            if (valueOpt.isEmpty()) {
                return DEFAULT_MAX_AGENT_CALLS;
            }
            String value = valueOpt.get();
            int parsed;
            try {
                parsed = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                return fallbackInvalidMaxAgentCalls(value);
            }
            if (parsed < 1) {
                return fallbackInvalidMaxAgentCalls(value);
            }
            return parsed;
        }

        private static int fallbackInvalidMaxAgentCalls(String value) {
            LOG.warning("Invalid " + MAX_AGENT_CALLS_KEY + " value '" + value + "', falling back to "
                    + DEFAULT_MAX_AGENT_CALLS);
            return DEFAULT_MAX_AGENT_CALLS;
        }

        private static Optional<String> readConfig(String name) {
            String property = System.getProperty(name);
            if (property != null && !property.isBlank()) {
                return Optional.of(property);
            }
            String env = System.getenv(name);
            return (env == null || env.isBlank()) ? Optional.empty() : Optional.of(env);
        }
    }
}
