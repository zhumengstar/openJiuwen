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

/**
 * 沙箱实例派生规则（多实例隔离，FR-09）。
 *
 * <p>多实例形态下隔离键与部署路径强制实例化派生（不可关闭）：
 * 隔离键 {@code {prefix}-{instanceName}}（保留 {@code {session_id}} 模板占位符）、
 * 部署路径 {@code {path}/{instanceName}}。部署路径差异化使 core
 * {@code SHARED_SANDBOX_IDS} 共享缓存 key（不含 isolationKey）自然分离，
 * 两实例不会解析出同一沙箱实例。单实例形态（null / default）保持原值。</p>
 *
 * @since 2026-09-17
 */
public final class SandboxInstanceSupport {
    /**
     * 工具类，禁止实例化。
     */
    private SandboxInstanceSupport() {
    }

    /**
     * 判定是否单实例默认形态。
     *
     * @param instanceName 实例名
     * @return null 或默认实例名时 true
     */
    public static boolean isDefaultInstance(String instanceName) {
        return instanceName == null || SandboxWorkspaceRegistry.DEFAULT_INSTANCE_NAME.equals(instanceName);
    }

    /**
     * 派生隔离键 customId。
     *
     * @param prefix 配置的 sandbox-id-prefix（可含 {session_id} 占位符）
     * @param instanceName 实例名
     * @return 默认形态返回原 prefix；具名实例返回 {@code {prefix}-{instanceName}}
     */
    public static String deriveCustomId(String prefix, String instanceName) {
        if (isDefaultInstance(instanceName) || prefix == null || prefix.isBlank()) {
            return prefix;
        }
        return prefix + "-" + instanceName;
    }

    /**
     * 派生沙箱内部署路径。
     *
     * @param basePath 配置的 skill-deploy-path
     * @param instanceName 实例名
     * @return 默认形态返回原路径；具名实例返回 {@code {basePath}/{instanceName}}
     */
    public static String deriveSkillDeployPath(String basePath, String instanceName) {
        if (isDefaultInstance(instanceName) || basePath == null || basePath.isBlank()) {
            return basePath;
        }
        if (basePath.endsWith("/")) {
            return basePath + instanceName;
        }
        return basePath + "/" + instanceName;
    }
}
