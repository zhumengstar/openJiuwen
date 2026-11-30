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

import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;

/**
 * 单个实例装配产物（不可变值对象，设计文档 §4.1.4）.
 *
 * <p>承载单实例装配的全部产物：实例名、handler、InitResult、合并后配置。
 * 与现有 {@link EdpaExtHandler.InitResult} 是"每实例一份"的关系。</p>
 *
 * @since 2026-01-01
 */
public final class InstanceAssemblyResult {
    private final String instanceName;
    private final EdpaExtHandler handler;
    private final EdpaExtHandler.InitResult initResult;
    private final InstanceConfigMerger.MergedConfig mergedConfig;

    /**
     * 构造实例装配结果。
     *
     * @param instanceName 实例名
     * @param handler 该实例的 EdpaExtHandler
     * @param initResult 该实例的 InitResult
     * @param mergedConfig 该实例的合并后配置
     */
    public InstanceAssemblyResult(String instanceName, EdpaExtHandler handler,
            EdpaExtHandler.InitResult initResult, InstanceConfigMerger.MergedConfig mergedConfig) {
        this.instanceName = instanceName;
        this.handler = handler;
        this.initResult = initResult;
        this.mergedConfig = mergedConfig;
    }

    /**
     * Gets the instanceName.
     *
     * @return the result
     */
    public String getInstanceName() {
        return instanceName;
    }

    /**
     * Gets the handler.
     *
     * @return the result
     */
    public EdpaExtHandler getHandler() {
        return handler;
    }

    /**
     * Gets the initResult.
     *
     * @return the result
     */
    public EdpaExtHandler.InitResult getInitResult() {
        return initResult;
    }

    /**
     * Gets the mergedConfig.
     *
     * @return the result
     */
    public InstanceConfigMerger.MergedConfig getMergedConfig() {
        return mergedConfig;
    }
}
