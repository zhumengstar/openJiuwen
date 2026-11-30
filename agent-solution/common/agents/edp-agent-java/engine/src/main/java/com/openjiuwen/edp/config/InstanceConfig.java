/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.config;

/**
 * 单实例声明式配置 POJO，对应 {@code deep-agent.instances.<实例名>.*}.
 *
 * <p>5 个冻结字段（设计文档 §6.5）：</p>
 * <ul>
 *     <li>{@code scenario} —— 业务场景路径，完全覆盖全局</li>
 *     <li>{@code workspace} —— 工作空间路径，完全覆盖（未声明时由装配器推导 {@code workspaces/<实例名>}）</li>
 *     <li>{@code maxIterations} —— 最大迭代轮数，四级优先之一（设计文档 §5.2）</li>
 *     <li>{@code backend} —— 模型后端连接配置，字段级合并全局</li>
 *     <li>{@code model} —— 模型参数配置，字段级合并全局</li>
 * </ul>
 *
 * <p>不设 baseChatModel 等其他字段——超出冻结 schema 的字段由 Binder 忽略（默认行为）。</p>
 *
 * <p><b>不可变约定</b>：配置绑定完成后（Spring 容器初始化完毕），此对象应视为不可变。
 * Setter 方法仅为 Spring Boot {@code @ConfigurationProperties} POJO 绑定机制保留，
 * 业务代码不应在运行时调用 setter 修改字段值。</p>
 *
 * @since 2026-01-01
 */
public class InstanceConfig {
    /** 业务场景路径（完全覆盖继承） */
    private String scenario;

    /** 工作空间路径（完全覆盖继承） */
    private String workspace;

    /** 最大迭代轮数（四级优先第 1 级，0 表示未声明） */
    private int maxIterations;

    /** 模型后端连接配置（字段级合并） */
    private EdpaSpringBootConfig.BackendConfig backend;

    /** 模型参数配置（字段级合并） */
    private EdpaSpringBootConfig.ModelConfig model;

    /**
     * Gets the scenario.
     *
     * @return the result
     */
    public String getScenario() {
        return scenario;
    }

    /**
     * Sets the scenario.
     *
     * @param scenario the scenario value
     */
    public void setScenario(String scenario) {
        this.scenario = scenario;
    }

    /**
     * 实例是否声明了 scenario.
     *
     * @return true if scenario is declared
     */
    public boolean hasScenario() {
        return scenario != null && !scenario.isEmpty();
    }

    /**
     * Gets the workspace.
     *
     * @return the result
     */
    public String getWorkspace() {
        return workspace;
    }

    /**
     * Sets the workspace.
     *
     * @param workspace the workspace value
     */
    public void setWorkspace(String workspace) {
        this.workspace = workspace;
    }

    /**
     * 实例是否声明了 workspace.
     *
     * @return true if workspace is declared
     */
    public boolean hasWorkspace() {
        return workspace != null && !workspace.isEmpty();
    }

    /**
     * Gets the maxIterations.
     *
     * @return the result
     */
    public int getMaxIterations() {
        return maxIterations;
    }

    /**
     * Sets the maxIterations.
     *
     * @param maxIterations the maxIterations value
     */
    public void setMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
    }

    /**
     * 实例是否声明了 maxIterations.
     *
     * @return true if maxIterations is declared (> 0)
     */
    public boolean hasMaxIterations() {
        return maxIterations > 0;
    }

    /**
     * Gets the backend.
     *
     * @return the result
     */
    public EdpaSpringBootConfig.BackendConfig getBackend() {
        return backend;
    }

    /**
     * Sets the backend.
     *
     * @param backend the backend value
     */
    public void setBackend(EdpaSpringBootConfig.BackendConfig backend) {
        this.backend = backend;
    }

    /**
     * 实例是否声明了 backend.
     *
     * @return true if backend is declared
     */
    public boolean hasBackend() {
        return backend != null;
    }

    /**
     * Gets the model.
     *
     * @return the result
     */
    public EdpaSpringBootConfig.ModelConfig getModel() {
        return model;
    }

    /**
     * Sets the model.
     *
     * @param model the model value
     */
    public void setModel(EdpaSpringBootConfig.ModelConfig model) {
        this.model = model;
    }

    /**
     * 实例是否声明了 model.
     *
     * @return true if model is declared
     */
    public boolean hasModel() {
        return model != null;
    }
}
