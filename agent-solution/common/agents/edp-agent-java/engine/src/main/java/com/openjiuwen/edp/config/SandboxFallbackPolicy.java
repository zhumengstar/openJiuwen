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
 * 沙箱降级策略枚举。
 *
 * <p>统一管控启动期与运行期全部沙箱降级路径：启动期沙箱容器拉取失败处置、
 * rail 层沙箱执行失败处置。策略在启动期经
 * {@link SandboxFallbackPolicyResolver#resolve(SandboxFallbackProperties, SandboxConfig)}
 * 解析一次后固化为不可变对象，进程生命周期内不变化。</p>
 *
 * @since 2026-09-17
 */
public enum SandboxFallbackPolicy {
    /**
     * 沙箱不可用时拒绝执行，返回明确的沙箱不可用错误（缺省策略）。
     */
    FAIL,

    /**
     * 沙箱不可用时放行本地执行（须部署方显式声明）。
     */
    LOCAL_EXECUTE
}
