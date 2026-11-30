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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 沙箱降级策略配置属性类。
 *
 * <p>映射 application.yml 中 {@code sandbox.fallback.*} 配置段，
 * 是统一降级策略的唯一声明点；仅在策略解析单点被读取，解析后下游只消费
 * {@link SandboxFallbackPolicy} 枚举，不再读取任何配置键。</p>
 *
 * @since 2026-09-17
 */
@ConfigurationProperties(prefix = "sandbox.fallback")
public class SandboxFallbackProperties {
    /**
     * 降级策略声明：fail / local-execute；null 视为未声明，走旧键映射或缺省 fail。
     */
    private String mode;

    /**
     * Gets the mode.
     *
     * @return the mode value, or null when not declared
     */
    public String getMode() {
        return mode;
    }

    /**
     * Sets the mode.
     *
     * @param mode the mode value
     */
    public void setMode(String mode) {
        this.mode = mode;
    }
}
