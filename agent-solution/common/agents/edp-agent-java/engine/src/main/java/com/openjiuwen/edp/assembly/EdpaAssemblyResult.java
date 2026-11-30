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

package com.openjiuwen.edp.assembly;

import com.openjiuwen.edp.handler.EdpaExtHandler;

import java.util.Collections;
import java.util.List;

/**
 * EDPA 引擎装配结果的**单一事实源**（设计文档 §4.1.6）.
 *
 * <p>承载单/多模式的装配产物，向 {@code hostedAgentDefinitions}/{@code edpaExtHandler}/DFX Bean
 * 提供统一数据源，替代跨 @Bean 实例字段缓存 {@code cachedInitResult}。</p>
 *
 * <p>多实例：{@link #multi(List)} 工厂，{@link #instances} 非空；
 * 单实例：{@link #single(EdpaExtHandler.InitResult)} 工厂，{@link #singleInitResult} 非空。</p>
 *
 * @since 2026-01-01
 */
public final class EdpaAssemblyResult {
    /** 多实例模式标记（单实例 false） */
    private final boolean multiInstance;

    /** 多实例非空：按声明顺序的逐实例装配结果 */
    private final List<InstanceAssemblyResult> instances;

    /** 单实例非 null：唯一 performInit 结果 */
    private final EdpaExtHandler.InitResult singleInitResult;

    private EdpaAssemblyResult(boolean multiInstance, List<InstanceAssemblyResult> instances,
            EdpaExtHandler.InitResult singleInitResult) {
        this.multiInstance = multiInstance;
        this.instances = instances;
        this.singleInitResult = singleInitResult;
    }

    /**
     * 多实例装配结果工厂。
     *
     * @param instances 按声明顺序的逐实例装配结果列表
     * @return 多实例装配结果
     */
    public static EdpaAssemblyResult multi(List<InstanceAssemblyResult> instances) {
        if (instances == null || instances.isEmpty()) {
            throw new IllegalArgumentException(
                    "EDPA_INSTANCE_ASSEMBLY_FAILED: 多实例装配结果列表不能为空");
        }
        return new EdpaAssemblyResult(true, Collections.unmodifiableList(instances), null);
    }

    /**
     * 单实例装配结果工厂。
     *
     * @param initResult 唯一 performInit 结果
     * @return 单实例装配结果
     */
    public static EdpaAssemblyResult single(EdpaExtHandler.InitResult initResult) {
        if (initResult == null) {
            throw new IllegalArgumentException(
                    "EDPA_INSTANCE_ASSEMBLY_FAILED: 单实例装配结果不能为 null");
        }
        return new EdpaAssemblyResult(false, null, initResult);
    }

    /**
     * 默认实例 InitResult：多实例 = 首个声明实例；单实例 = 唯一结果.
     *
     * <p>DFX Bean（edpInitResult/edpAgentCard/edpDeepAgentConfig）的统一数据源。</p>
     *
     * @return 默认实例的 InitResult
     */
    public EdpaExtHandler.InitResult getDefaultInitResult() {
        return multiInstance ? instances.get(0).getInitResult() : singleInitResult;
    }

    /**
     * 是否多实例模式。
     *
     * @return 多实例 true，单实例 false
     */
    public boolean isMultiInstance() {
        return multiInstance;
    }

    /**
     * 获取多实例装配结果列表。
     *
     * @return 不可变列表，单实例返回 null
     */
    public List<InstanceAssemblyResult> getInstances() {
        return instances;
    }
}
