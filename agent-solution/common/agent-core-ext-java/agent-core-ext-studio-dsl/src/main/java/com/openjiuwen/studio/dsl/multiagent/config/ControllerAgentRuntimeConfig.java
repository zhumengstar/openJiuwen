/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.config;

import java.util.List;
import java.util.Map;

/**
 * 控制器 IR 装配期保留的 Agent 配置投影（§7 §5.2），挂在 {@link AgentConfig#getAgentRuntimeConfig()} 上。
 * §5 运行时不得依赖本对象；字段由装配器填充，全部可空（必填由 schema 校验前置保证）。
 *
 * @since 0.1.1
 */
public final class ControllerAgentRuntimeConfig {
    private final String agentVersion;
    private final String systemPromptTemplate;
    private final Object context;
    private final Object memory;
    private final List<Object> plugins;
    private final List<Object> mcps;
    private final String skillDir;
    private final List<Map<String, Object>> skillInfos;

    private ControllerAgentRuntimeConfig(Builder builder) {
        this.agentVersion = builder.agentVersion;
        this.systemPromptTemplate = builder.systemPromptTemplate;
        this.context = builder.context;
        this.memory = builder.memory;
        this.plugins = builder.plugins == null ? null : List.copyOf(builder.plugins);
        this.mcps = builder.mcps == null ? null : List.copyOf(builder.mcps);
        this.skillDir = builder.skillDir;
        this.skillInfos = builder.skillInfos == null ? null : List.copyOf(builder.skillInfos);
    }

    /**
     * builder.
     *
     * @return 新的 Builder
     * @since 0.1.1
     */
    public static Builder builder() {
        return new Builder();
    }

    public String agentVersion() {
        return agentVersion;
    }

    public String systemPromptTemplate() {
        return systemPromptTemplate;
    }

    public Object context() {
        return context;
    }

    public Object memory() {
        return memory;
    }

    public List<Object> plugins() {
        return plugins;
    }

    public List<Object> mcps() {
        return mcps;
    }

    public String skillDir() {
        return skillDir;
    }

    public List<Map<String, Object>> skillInfos() {
        return skillInfos;
    }

    /**
     * {@link ControllerAgentRuntimeConfig} 的 Builder（装配器逐个填充 IR 投影字段）。
     *
     * @since 0.1.1
     */
    public static final class Builder {
        private String agentVersion;
        private String systemPromptTemplate;
        private Object context;
        private Object memory;
        private List<Object> plugins;
        private List<Object> mcps;
        private String skillDir;
        private List<Map<String, Object>> skillInfos;

        private Builder() {
        }

        /**
         * agentVersion.
         *
         * @param agentVersion IR agentVersion 原样保留
         * @return this builder
         * @since 0.1.1
         */
        public Builder agentVersion(String agentVersion) {
            this.agentVersion = agentVersion;
            return this;
        }

        /**
         * systemPromptTemplate.
         *
         * @param systemPromptTemplate configs.sysPromptTemplate 解析产物
         * @return this builder
         * @since 0.1.1
         */
        public Builder systemPromptTemplate(String systemPromptTemplate) {
            this.systemPromptTemplate = systemPromptTemplate;
            return this;
        }

        /**
         * context.
         *
         * @param context configs.context 原样保留
         * @return this builder
         * @since 0.1.1
         */
        public Builder context(Object context) {
            this.context = context;
            return this;
        }

        /**
         * memory.
         *
         * @param memory configs.memory 原样保留
         * @return this builder
         * @since 0.1.1
         */
        public Builder memory(Object memory) {
            this.memory = memory;
            return this;
        }

        /**
         * plugins.
         *
         * @param plugins configs.plugins 转换产物（name 非空校验前置）
         * @return this builder
         * @since 0.1.1
         */
        public Builder plugins(List<Object> plugins) {
            this.plugins = plugins;
            return this;
        }

        /**
         * mcps.
         *
         * @param mcps configs.mcps 转换产物（name 非空校验前置）
         * @return this builder
         * @since 0.1.1
         */
        public Builder mcps(List<Object> mcps) {
            this.mcps = mcps;
            return this;
        }

        /**
         * skillDir.
         *
         * @param skillDir configs.skills.skill_dir 解析产物
         * @return this builder
         * @since 0.1.1
         */
        public Builder skillDir(String skillDir) {
            this.skillDir = skillDir;
            return this;
        }

        /**
         * skillInfos.
         *
         * @param skillInfos configs.skills.skill_info 解析产物
         * @return this builder
         * @since 0.1.1
         */
        public Builder skillInfos(List<Map<String, Object>> skillInfos) {
            this.skillInfos = skillInfos;
            return this;
        }

        /**
         * build.
         *
         * @return 控制器运行时配置（列表字段做防御性拷贝）
         * @since 0.1.1
         */
        public ControllerAgentRuntimeConfig build() {
            return new ControllerAgentRuntimeConfig(this);
        }
    }
}
