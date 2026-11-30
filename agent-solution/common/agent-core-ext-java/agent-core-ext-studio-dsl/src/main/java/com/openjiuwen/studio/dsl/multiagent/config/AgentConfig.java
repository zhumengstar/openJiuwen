/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.config;

import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Member agent configuration (L2 §4.9/§5.2), mirroring the fields of the Python oracle's
 * {@code jiuwen.controller.common.config.AgentConfig} that the multi-agent runtime consumes:
 * {@code metadata.id}, {@code task_id}, {@code ir_path}, {@code is_published}.
 *
 * <p>Instances are constructed by the caller via the Java API (D14) — the IR→config assembly is
 * OUT of this slice. The runtime reads the four parity fields plus the optional {@code factory}
 * used by {@code MemberInstanceManager} to build the underlying agent lazily (the Java equivalent
 * of the Python {@code member_class(config)} construction; typed as a JDK {@link Function} to
 * keep the config package free of instance-package imports).</p>
 *
 * @since 0.1.1
 */
public final class AgentConfig {
    private final String id;
    private final String taskId;
    private final String irPath;
    private final boolean published;
    private final Map<String, Object> extraFields;
    private final transient Function<AgentConfig, MemberAgent> factory;
    private final ControllerConfig controllerConfig;
    private final ControllerAgentRuntimeConfig agentRuntimeConfig;

    private AgentConfig(Builder builder) {
        this.id = builder.id;
        this.taskId = builder.taskId;
        this.irPath = builder.irPath;
        this.published = builder.published;
        this.extraFields = builder.extraFields == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(builder.extraFields);
        this.factory = builder.factory;
        this.controllerConfig = builder.controllerConfig;
        this.agentRuntimeConfig = builder.agentRuntimeConfig;
    }

    /**
     * factory.
     *
     * @return agent factory, may be null (lazy load then fails with a distinguishable error)
     * @since 0.1.1
     */
    public Function<AgentConfig, MemberAgent> getFactory() {
        return factory;
    }

    /**
     * controllerConfig.
     *
     * @return 控制器计划配置，可能为 null（直接 Java builder 路径不设）
     * @since 0.1.1
     */
    public ControllerConfig getControllerConfig() {
        return controllerConfig;
    }

    /**
     * agentRuntimeConfig.
     *
     * @return 装配期保留的 Agent 配置投影，可能为 null
     * @since 0.1.1
     */
    public ControllerAgentRuntimeConfig getAgentRuntimeConfig() {
        return agentRuntimeConfig;
    }

    /**
     * Python {@code AgentConfig.metadata.id} parity.
     *
     * @return member id
     * @since 0.1.1
     */
    public String getId() {
        return id;
    }

    /**
     * Python {@code AgentConfig.task_id} parity.
     *
     * @return task id, may be null
     * @since 0.1.1
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * Python {@code AgentConfig.ir_path} parity; cache key when {@code AGENT_CACHE_ENABLE} is on.
     *
     * @return IR path, may be null
     * @since 0.1.1
     */
    public String getIrPath() {
        return irPath;
    }

    /**
     * Python {@code AgentConfig.is_published} parity; instance caching only applies to
     * published configs (L2 §6.4).
     *
     * @return true when published
     * @since 0.1.1
     */
    public boolean isPublished() {
        return published;
    }

    /**
     * Host/assembly extension fields beyond the four parity fields; never read by the runtime.
     *
     * @return extra fields map
     * @since 0.1.1
     */
    public Map<String, Object> getExtraFields() {
        return extraFields;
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
     * Builder for {@link AgentConfig}.
     *
     * @since 0.1.1
     */
    public static final class Builder {
        private String id;
        private String taskId;
        private String irPath;
        private boolean published;
        private Map<String, Object> extraFields;
        private Function<AgentConfig, MemberAgent> factory;
        private ControllerConfig controllerConfig;
        private ControllerAgentRuntimeConfig agentRuntimeConfig;

        private Builder() {
        }

        /**
         * factory.
         *
         * @param factory agent factory building the underlying {@link MemberAgent}
         * @return this builder
         * @since 0.1.1
         */
        public Builder factory(Function<AgentConfig, MemberAgent> factory) {
            this.factory = factory;
            return this;
        }

        /**
         * controllerConfig.
         *
         * @param controllerConfig 控制器计划/元数据/Workflow 挂载配置（IR 装配产物；直接 Java 路径可不设）
         * @return this builder
         * @since 0.1.1
         */
        public Builder controllerConfig(ControllerConfig controllerConfig) {
            this.controllerConfig = controllerConfig;
            return this;
        }

        /**
         * agentRuntimeConfig.
         *
         * @param agentRuntimeConfig 装配期保留的 Agent 配置投影（IR 装配产物；直接 Java 路径可不设）
         * @return this builder
         * @since 0.1.1
         */
        public Builder agentRuntimeConfig(ControllerAgentRuntimeConfig agentRuntimeConfig) {
            this.agentRuntimeConfig = agentRuntimeConfig;
            return this;
        }

        /**
         * id.
         *
         * @param id member id ({@code metadata.id} parity)
         * @return this builder
         * @since 0.1.1
         */
        public Builder id(String id) {
            this.id = id;
            return this;
        }

        /**
         * taskId.
         *
         * @param taskId task id
         * @return this builder
         * @since 0.1.1
         */
        public Builder taskId(String taskId) {
            this.taskId = taskId;
            return this;
        }

        /**
         * irPath.
         *
         * @param irPath IR path
         * @return this builder
         * @since 0.1.1
         */
        public Builder irPath(String irPath) {
            this.irPath = irPath;
            return this;
        }

        /**
         * published.
         *
         * @param published published flag
         * @return this builder
         * @since 0.1.1
         */
        public Builder published(boolean published) {
            this.published = published;
            return this;
        }

        /**
         * extraFields.
         *
         * @param extraFields host extension fields
         * @return this builder
         * @since 0.1.1
         */
        public Builder extraFields(Map<String, Object> extraFields) {
            this.extraFields = extraFields;
            return this;
        }

        /**
         * build.
         *
         * @return immutable agent config
         * @since 0.1.1
         */
        public AgentConfig build() {
            return new AgentConfig(this);
        }
    }
}
