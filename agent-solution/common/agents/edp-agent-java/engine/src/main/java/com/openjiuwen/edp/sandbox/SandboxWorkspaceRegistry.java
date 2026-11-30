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

package com.openjiuwen.edp.sandbox;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 沙箱工作区注册表（单例，进程内生命周期）。
 *
 * <p>承载三块状态：实例部署器注册表（instance → deployer）、沙箱归属映射
 * （sandbox_id → instance，供 after_recreate 反查与 after_delete 清理）、
 * 归属 ThreadLocal（rail / SandboxInitHook 入口设置、finally 清除，供生命周期
 * 回调在 after_create / after_recreate 事件中归属实例）。</p>
 *
 * @since 2026-09-17
 */
public class SandboxWorkspaceRegistry {
    /**
     * 单实例形态的默认实例名（rail / SandboxInitHook / 装配链路共用）。
     */
    public static final String DEFAULT_INSTANCE_NAME = "default";

    private final Map<String, SandboxWorkspaceDeployer> deployers = new ConcurrentHashMap<>();

    private final Map<String, String> sandboxToInstance = new ConcurrentHashMap<>();

    private final ThreadLocal<String> attribution = new ThreadLocal<>();

    /**
     * 注册实例的部署器（同实例重复注册以最后一次为准）。
     *
     * @param instanceName 实例名（单实例形态为默认实例名）
     * @param deployer 该实例的工作区部署器
     */
    public void register(String instanceName, SandboxWorkspaceDeployer deployer) {
        deployers.put(instanceName, deployer);
    }

    /**
     * 设置当前线程的沙箱归属实例（rail / SandboxInitHook 入口调用）。
     *
     * @param instanceName 实例名
     */
    public void setAttribution(String instanceName) {
        attribution.set(instanceName);
    }

    /**
     * 获取当前线程的沙箱归属实例。
     *
     * @return 实例名，或 null when 当前线程未设置归属
     */
    public String currentAttribution() {
        return attribution.get();
    }

    /**
     * 清除当前线程的沙箱归属（finally 块调用，防止线程复用串号）。
     */
    public void clearAttribution() {
        attribution.remove();
    }

    /**
     * 按 sandbox_id 反查归属实例（after_recreate 归属判定的兜底路径）。
     *
     * @param sandboxId 沙箱实例 id
     * @return 实例名；映射不存在或入参为 null 时为 empty
     */
    public Optional<String> resolveInstanceBySandboxId(String sandboxId) {
        return sandboxId == null ? Optional.empty() : Optional.ofNullable(sandboxToInstance.get(sandboxId));
    }

    /**
     * 部署成功后登记 sandbox↔instance 映射（供反查与 after_delete 清理）。
     *
     * @param sandboxId 沙箱实例 id
     * @param instanceName 实例名
     */
    public void recordSandbox(String sandboxId, String instanceName) {
        sandboxToInstance.put(sandboxId, instanceName);
    }

    /**
     * 清理沙箱映射（after_delete 事件调用）。
     *
     * @param sandboxId 沙箱实例 id
     */
    public void evictSandbox(String sandboxId) {
        if (sandboxId != null) {
            sandboxToInstance.remove(sandboxId);
        }
    }

    /**
     * 查询实例的部署器。
     *
     * @param instanceName 实例名
     * @return 部署器；实例未注册或入参为 null 时为 empty
     */
    public Optional<SandboxWorkspaceDeployer> deployer(String instanceName) {
        return instanceName == null ? Optional.empty() : Optional.ofNullable(deployers.get(instanceName));
    }

    /**
     * 查询实例工作区是否处于未恢复状态（rail 前置检查）。
     *
     * @param instanceName 实例名
     * @return 部署器存在且标记不健康时 true；未注册实例视为健康（无资产场景不拦截）
     */
    public boolean isUnhealthy(String instanceName) {
        SandboxWorkspaceDeployer deployer = deployers.get(instanceName);
        return deployer != null && !deployer.isHealthy();
    }

    /**
     * 唯一注册实例判定（生命周期回调归属判定的末级兜底：单实例形态取默认归属）。
     *
     * @return 仅注册一个实例时返回该实例名，否则 empty
     */
    public Optional<String> soleInstance() {
        if (deployers.size() != 1) {
            return Optional.empty();
        }
        return Optional.of(deployers.keySet().iterator().next());
    }
}
