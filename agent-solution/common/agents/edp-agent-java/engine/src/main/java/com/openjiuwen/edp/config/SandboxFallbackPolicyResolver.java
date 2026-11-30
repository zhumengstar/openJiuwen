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
 * 沙箱降级策略解析单点。
 *
 * <p>唯一策略解析点：新键（{@code sandbox.fallback.mode}）优先，其次旧键
 * （{@code deep-agent.sandbox.fallback-on-failure}）兼容映射（true≈LOCAL_EXECUTE，
 * false≈FAIL），两键均未声明时缺省 FAIL。旧键兼容映射只允许存在于本类，
 * 解析后下游只消费 {@link SandboxFallbackPolicy} 枚举。</p>
 *
 * @since 2026-09-17
 */
public final class SandboxFallbackPolicyResolver {
    /**
     * 新策略配置键（用于非法取值时的错误信息）。
     */
    private static final String MODE_CONFIG_KEY = "sandbox.fallback.mode";

    /**
     * 合法取值集合（用于非法取值时的错误信息）。
     */
    private static final String VALID_VALUES = "[fail, local-execute]";

    /**
     * 工具类，禁止实例化。
     */
    private SandboxFallbackPolicyResolver() {
    }

    /**
     * 解析统一降级策略：新键优先，其次旧键映射，均未声明为 FAIL。
     *
     * @param props 新策略配置（{@code sandbox.fallback.mode} 载体）
     * @param legacy 旧沙箱配置（{@code deep-agent.sandbox.fallback-on-failure} 载体）
     * @return 解析后的不可变策略
     * @throws IllegalStateException mode 取值非法时抛出，错误信息含配置键、非法值与合法取值集合
     */
    public static SandboxFallbackPolicy resolve(SandboxFallbackProperties props, SandboxConfig legacy) {
        String mode = props == null ? null : props.getMode();
        if (mode != null && !mode.isBlank()) {
            if ("fail".equals(mode)) {
                return SandboxFallbackPolicy.FAIL;
            }
            if ("local-execute".equals(mode)) {
                return SandboxFallbackPolicy.LOCAL_EXECUTE;
            }
            throw new IllegalStateException(
                    "Invalid value '" + mode + "' for config key '" + MODE_CONFIG_KEY + "', valid values are "
                            + VALID_VALUES);
        }
        boolean legacyFallback = legacy != null && legacy.isFallbackOnFailure();
        return legacyFallback ? SandboxFallbackPolicy.LOCAL_EXECUTE : SandboxFallbackPolicy.FAIL;
    }
}
